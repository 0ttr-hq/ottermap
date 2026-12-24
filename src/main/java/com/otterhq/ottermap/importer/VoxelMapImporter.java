package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Importer for VoxelMap cache archives located under {@code .minecraft/voxelmap/cache/}.
 * <p>
 * VoxelMap cache layout: {@code voxelmap/cache/<server>/<dimension>/rx,rz.zip}.
 * Each ZIP contains a {@code data} entry with 17 bytes per column (512x512 blocks per region = 262144 columns).
 * Per column: 4 layers of 4 bytes each (height, blockstateID big-endian, light) + 1 byte biomeID.
 * We import layer 1 (highest partially light-blocking block) for surface map rendering.
 */
public final class VoxelMapImporter implements MapImporter {
    private static final int REGION_CHUNKS = 32;
    private static final int REGION_BLOCKS = REGION_CHUNKS * ChunkData.SIZE; // 512
    private static final int BYTES_PER_COLUMN = 17; // 4 layers * 4 bytes + 1 biome
    private static final int BYTES_PER_LAYER = 4;
    private static final int EXPECTED_DATA_SIZE = REGION_BLOCKS * REGION_BLOCKS * BYTES_PER_COLUMN;

    @Override
    public String getId() {
        return "voxelmap";
    }

    @Override
    public String getDisplayName() {
        return "VoxelMap";
    }

    @Override
    public Optional<Path> detectDataDirectory(Path minecraftDir) {
        Path candidate = minecraftDir.resolve("voxelmap").resolve("cache");
        return Files.isDirectory(candidate) ? Optional.of(candidate) : Optional.empty();
    }

    @Override
    public CompletableFuture<ImportResult> importAsync(
            Path sourceDir,
            MapStorage storage,
            String serverId,
            String dimension,
            ProgressCallback progress
    ) {
        return CompletableFuture.supplyAsync(() -> {
            long startMs = System.currentTimeMillis();

            List<DimensionSource> sources = discoverSources(sourceDir, serverId, dimension);
            if (sources.isEmpty()) {
                return new ImportResult(getId(), 0, 0, 0, 0,
                        System.currentTimeMillis() - startMs,
                        "No VoxelMap cache archives found.");
            }

            int totalFiles = 0;
            int imported = 0;
            int skipped = 0;
            int errors = 0;

            for (DimensionSource src : sources) {
                List<Path> zipFiles = new ArrayList<>();
                try (Stream<Path> walk = Files.walk(src.path)) {
                    walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".zip"))
                            .forEach(zipFiles::add);
                } catch (IOException ex) {
                    errors++;
                    continue;
                }

                totalFiles += zipFiles.size();
                for (int i = 0; i < zipFiles.size(); i++) {
                    Path file = zipFiles.get(i);
                    if (progress != null) {
                        progress.onProgress(totalFiles - zipFiles.size() + i + 1, totalFiles,
                                "Reading " + src.serverId + "/" + src.dimension + "/" + file.getFileName());
                    }
                    int[] regionCoords = MapImporter.parseRegionCoords(file.getFileName().toString());
                    if (regionCoords == null) {
                        continue;
                    }

                    try {
                        long timestamp = Files.getLastModifiedTime(file).toMillis();
                        List<ChunkData> extracted = extractCacheArchive(file, regionCoords[0], regionCoords[1], timestamp);
                        if (!extracted.isEmpty()) {
                            MergeEngine.MergeResult res = MergeEngine.mergeChunks(storage, src.serverId, src.dimension, extracted);
                            imported += res.added() + res.updated();
                            skipped += res.skippedOlder();
                            errors += res.failed();
                        }
                    } catch (IOException ex) {
                        errors++;
                    }
                }
            }

            String summary = "Scanned " + totalFiles + " VoxelMap cache archive(s) across "
                    + sources.size() + " dimension(s); imported "
                    + imported + " chunk(s), skipped " + skipped + " older.";
            return new ImportResult(getId(), totalFiles, imported, skipped, errors,
                    System.currentTimeMillis() - startMs, summary);
        });
    }

    /**
     * Discovers server/dimension pairs from the VoxelMap cache tree.
     * Layout: {@code voxelmap/cache/<server>/<dimension>/rx,rz.zip}
     */
    private static List<DimensionSource> discoverSources(Path sourceDir, String fallbackServerId, String fallbackDimension) {
        List<DimensionSource> sources = new ArrayList<>();

        if (containsZips(sourceDir)) {
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
            return sources;
        }

        // Check if sourceDir is a single server dir (children contain ZIPs).
        if (childrenContainZips(sourceDir)) {
            discoverDimensionDirs(sources, sourceDir, fallbackServerId);
            return sources;
        }

        // Two-level: <server>/<dimension>/
        try (DirectoryStream<Path> serverDirs = Files.newDirectoryStream(sourceDir, Files::isDirectory)) {
            for (Path serverDir : serverDirs) {
                String detectedServer = MapStorage.sanitizeId(serverDir.getFileName().toString());
                if (detectedServer.isBlank()) continue;

                if (containsZips(serverDir)) {
                    sources.add(new DimensionSource(serverDir, detectedServer, MapStorage.normalizeDimensionId(fallbackDimension)));
                    continue;
                }

                discoverDimensionDirs(sources, serverDir, detectedServer);
            }
        } catch (IOException ignored) {
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
        }

        return sources;
    }

    private static void discoverDimensionDirs(List<DimensionSource> sources, Path serverDir, String serverId) {
        try (DirectoryStream<Path> dimDirs = Files.newDirectoryStream(serverDir, Files::isDirectory)) {
            for (Path dimDir : dimDirs) {
                String dimName = MapStorage.normalizeDimensionId(dimDir.getFileName().toString());
                if (containsZips(dimDir)) {
                    sources.add(new DimensionSource(dimDir, serverId, dimName));
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable directories.
        }
    }

    private static boolean childrenContainZips(Path dir) {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path child : children) {
                if (containsZips(child)) return true;
            }
        } catch (IOException e) {
            // ignore
        }
        return false;
    }

    private static boolean containsZips(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.zip")) {
            return stream.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Extracts chunk data from a VoxelMap cache ZIP archive.
     * The ZIP contains a {@code data} entry with raw binary column data.
     */
    private static List<ChunkData> extractCacheArchive(Path zipPath, int regionX, int regionZ, long timestamp)
            throws IOException {
        List<ChunkData> chunks = new ArrayList<>();
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            ZipEntry dataEntry = zip.getEntry("data");
            if (dataEntry == null) {
                // Try all entries — some VoxelMap versions use different names.
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.isDirectory() && entry.getSize() >= EXPECTED_DATA_SIZE) {
                        dataEntry = entry;
                        break;
                    }
                }
            }
            if (dataEntry == null) {
                return chunks;
            }

            byte[] rawData;
            try (InputStream is = zip.getInputStream(dataEntry)) {
                rawData = is.readAllBytes();
            }

            if (rawData.length < EXPECTED_DATA_SIZE) {
                return chunks; // Truncated or incompatible format.
            }

            chunks.addAll(decodeBinaryRegion(rawData, regionX, regionZ, timestamp));
        }
        return chunks;
    }

    /**
     * Decodes VoxelMap binary column data into chunks.
     * <p>
     * Data is laid out as 512 columns in X, then 512 in Z (x varies fastest).
     * Each column is 17 bytes: layer1(4) + layer2(4) + layer3(4) + layer4(4) + biomeID(1).
     * Layer format: height(1) + blockstateID(2, big-endian) + light(1).
     * We use layer 1 (highest light-blocking block) for the surface map.
     */
    private static List<ChunkData> decodeBinaryRegion(byte[] data, int regionX, int regionZ, long timestamp) {
        List<ChunkData> chunks = new ArrayList<>();
        int baseChunkX = regionX * REGION_CHUNKS;
        int baseChunkZ = regionZ * REGION_CHUNKS;
        ByteBuffer buf = ByteBuffer.wrap(data);

        // Pre-build chunk builders for the 32x32 chunks in this region.
        ChunkData.Builder[][] builders = new ChunkData.Builder[REGION_CHUNKS][REGION_CHUNKS];
        boolean[][] hasData = new boolean[REGION_CHUNKS][REGION_CHUNKS];

        for (int cz = 0; cz < REGION_CHUNKS; cz++) {
            for (int cx = 0; cx < REGION_CHUNKS; cx++) {
                builders[cz][cx] = ChunkData.builder(baseChunkX + cx, baseChunkZ + cz)
                        .timestamp(timestamp)
                        .fillBiome(ChunkData.DEFAULT_BIOME);
            }
        }

        // VoxelMap stores data column by column: x varies fastest, z varies slowest.
        for (int bz = 0; bz < REGION_BLOCKS; bz++) {
            for (int bx = 0; bx < REGION_BLOCKS; bx++) {
                int offset = (bz * REGION_BLOCKS + bx) * BYTES_PER_COLUMN;
                if (offset + BYTES_PER_COLUMN > data.length) break;

                // Layer 1: highest partially light-blocking block.
                int height = data[offset] & 0xFF;
                // blockstateID big-endian (2 bytes) — runtime-specific, can't map to block name.
                int light = data[offset + 3] & 0xFF;
                int skyLight = (light >> 4) & 0x0F;
                int blockLight = light & 0x0F;
                int effectiveLight = Math.max(skyLight, blockLight);

                // Biome ID at offset +16.
                // int biomeId = data[offset + 16] & 0xFF; // numeric, can't map to biome name

                if (height == 0) continue; // Unloaded column.

                int cx = bx / ChunkData.SIZE;
                int cz = bz / ChunkData.SIZE;
                int lx = bx % ChunkData.SIZE;
                int lz = bz % ChunkData.SIZE;

                if (cx < REGION_CHUNKS && cz < REGION_CHUNKS) {
                    builders[cz][cx].setColumn(lx, lz, "minecraft:stone", height, effectiveLight);
                    hasData[cz][cx] = true;
                }
            }
        }

        for (int cz = 0; cz < REGION_CHUNKS; cz++) {
            for (int cx = 0; cx < REGION_CHUNKS; cx++) {
                if (hasData[cz][cx]) {
                    chunks.add(builders[cz][cx].build());
                }
            }
        }

        return chunks;
    }

    private record DimensionSource(Path path, String serverId, String dimension) {
    }
}

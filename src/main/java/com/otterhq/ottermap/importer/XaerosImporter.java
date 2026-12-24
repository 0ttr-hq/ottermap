package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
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
import javax.imageio.ImageIO;

/**
 * Importer for Xaero's World Map / Minimap archives located under {@code .minecraft/XaeroWorldMap/}.
 * <p>
 * Xaero's directory layout: {@code XaeroWorldMap/<server>/<dimension>/region_rx_rz.zip}.
 * When importing from the top-level directory, all server/dimension combinations are discovered
 * and imported into their corresponding OtterMap storage slots. When a specific subdirectory is
 * passed (e.g. a single dimension folder), it falls back to the caller-supplied serverId and dimension.
 */
public final class XaerosImporter implements MapImporter {
    private static final int REGION_CHUNKS = 32;

    @Override
    public String getId() {
        return "xaeros";
    }

    @Override
    public String getDisplayName() {
        return "Xaero's World Map";
    }

    @Override
    public Optional<Path> detectDataDirectory(Path minecraftDir) {
        Path candidate = minecraftDir.resolve("XaeroWorldMap");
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

            // Discover server/dimension subdirectories if the top-level XaeroWorldMap dir is given.
            List<DimensionSource> sources = discoverSources(sourceDir, serverId, dimension);
            if (sources.isEmpty()) {
                return new ImportResult(getId(), 0, 0, 0, 0,
                        System.currentTimeMillis() - startMs,
                        "No Xaero's region archives found.");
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
                                "Scanning " + src.serverId + "/" + src.dimension + "/" + file.getFileName());
                    }
                    int[] regionCoords = MapImporter.parseRegionCoords(file.getFileName().toString());
                    if (regionCoords == null) {
                        continue;
                    }

                    try {
                        long timestamp = Files.getLastModifiedTime(file).toMillis();
                        List<ChunkData> extracted = extractRegionArchive(file, regionCoords[0], regionCoords[1], timestamp);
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

            String summary = "Scanned " + totalFiles + " Xaero's region archive(s) across "
                    + sources.size() + " dimension(s); imported "
                    + imported + " chunk(s), skipped " + skipped + " older.";
            return new ImportResult(getId(), totalFiles, imported, skipped, errors,
                    System.currentTimeMillis() - startMs, summary);
        });
    }

    /**
     * Discovers server/dimension pairs from the Xaero's directory tree.
     * Layout: {@code XaeroWorldMap/<server-name>/<dimension>/...}
     * Falls back to caller-supplied serverId/dimension when the directory doesn't match the expected layout.
     */
    private static List<DimensionSource> discoverSources(Path sourceDir, String fallbackServerId, String fallbackDimension) {
        List<DimensionSource> sources = new ArrayList<>();

        // Check if sourceDir itself contains ZIP files (single dimension folder).
        if (containsZips(sourceDir)) {
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
            return sources;
        }

        // Try two-level structure: <server>/<dimension>/
        try (DirectoryStream<Path> serverDirs = Files.newDirectoryStream(sourceDir, Files::isDirectory)) {
            for (Path serverDir : serverDirs) {
                String detectedServer = MapStorage.sanitizeId(serverDir.getFileName().toString());
                if (detectedServer.isBlank()) continue;

                // Check if this directory directly contains ZIPs (single server, dimension is the dir name).
                if (containsZips(serverDir)) {
                    sources.add(new DimensionSource(serverDir, detectedServer, MapStorage.normalizeDimensionId(fallbackDimension)));
                    continue;
                }

                try (DirectoryStream<Path> dimDirs = Files.newDirectoryStream(serverDir, Files::isDirectory)) {
                    for (Path dimDir : dimDirs) {
                        String dimName = MapStorage.normalizeDimensionId(dimDir.getFileName().toString());
                        if (containsZips(dimDir) || hasSubdirWithZips(dimDir)) {
                            sources.add(new DimensionSource(dimDir, detectedServer, dimName));
                        }
                    }
                } catch (IOException ignored) {
                    // Skip unreadable server directories.
                }
            }
        } catch (IOException ignored) {
            // Fall back to flat scan.
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
        }

        return sources;
    }

    private static boolean containsZips(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.zip")) {
            return stream.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasSubdirWithZips(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path sub : stream) {
                if (containsZips(sub)) return true;
            }
        } catch (IOException e) {
            // ignore
        }
        return false;
    }

    private static List<ChunkData> extractRegionArchive(Path zipPath, int regionX, int regionZ, long timestamp)
            throws IOException {
        List<ChunkData> chunks = new ArrayList<>();
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().toLowerCase();
                if (name.endsWith(".png")) {
                    try (InputStream is = zip.getInputStream(entry)) {
                        BufferedImage image = ImageIO.read(is);
                        if (image != null) {
                            chunks.addAll(convertTileImage(image, regionX, regionZ, timestamp));
                        }
                    }
                }
            }
        }
        // Note: Binary Xaero's region entries (.xaero / palette blobs) vary across format versions
        // and are skipped safely until full version-specific decoders are enabled.
        return chunks;
    }

    private static List<ChunkData> convertTileImage(BufferedImage image, int regionX, int regionZ, long timestamp) {
        List<ChunkData> result = new ArrayList<>();
        int width = image.getWidth();
        int height = image.getHeight();
        int baseChunkX = regionX * REGION_CHUNKS;
        int baseChunkZ = regionZ * REGION_CHUNKS;

        int chunksX = Math.min(REGION_CHUNKS, width / ChunkData.SIZE);
        int chunksZ = Math.min(REGION_CHUNKS, height / ChunkData.SIZE);

        for (int cz = 0; cz < chunksZ; cz++) {
            for (int cx = 0; cx < chunksX; cx++) {
                ChunkData.Builder builder = ChunkData.builder(baseChunkX + cx, baseChunkZ + cz)
                        .timestamp(timestamp)
                        .fillBiome(ChunkData.DEFAULT_BIOME);
                boolean hasOpaque = false;
                int ox = cx * ChunkData.SIZE;
                int oz = cz * ChunkData.SIZE;
                for (int lz = 0; lz < ChunkData.SIZE; lz++) {
                    for (int lx = 0; lx < ChunkData.SIZE; lx++) {
                        int argb = image.getRGB(ox + lx, oz + lz);
                        if ((argb >>> 24) > 16) {
                            builder.setColumn(lx, lz, "minecraft:stone", 64, 15, argb | 0xFF000000);
                            hasOpaque = true;
                        }
                    }
                }
                if (hasOpaque) {
                    result.add(builder.build());
                }
            }
        }
        return result;
    }

    private record DimensionSource(Path path, String serverId, String dimension) {
    }
}

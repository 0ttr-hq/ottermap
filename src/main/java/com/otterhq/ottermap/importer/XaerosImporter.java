package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.awt.image.BufferedImage;
import java.io.DataInputStream;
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
 * Each region zip may contain PNG tile images and/or a {@code region.xaero} binary file.
 * The binary format stores per-column height, light, biome, and optional color data.
 * When importing from the top-level directory, all server/dimension combinations are discovered
 * and imported into their corresponding OtterMap storage slots. When a specific subdirectory is
 * passed (e.g. a single dimension folder), it falls back to the caller-supplied serverId and dimension.
 */
public final class XaerosImporter implements MapImporter {
    private static final int REGION_CHUNKS = 32;
    // Xaero .xaero format: 8x8 ChunksChunks, each 4x4 tiles of 16x16 pixels.
    private static final int CHUNKS_CHUNKS_PER_REGION = 8;
    private static final int TILES_PER_CHUNKS_CHUNK = 4;
    private static final int PIXELS_PER_TILE = 16;
    private static final int XAERO_PRELUDE = 0x00FF;
    private static final int XAERO_VERSION_1 = 1;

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
     * Layout: {@code XaeroWorldMap/<server-name>/<dimension>/region_rx_rz.zip}
     * Falls back to caller-supplied serverId/dimension when the directory doesn't match the expected layout.
     * <p>
     * Handles three entry points:
     * <ul>
     *   <li>Top-level: {@code XaeroWorldMap/} — iterates server dirs, then dimension dirs within each.</li>
     *   <li>Single server: {@code XaeroWorldMap/MyServer/} — children are dimension dirs (overworld/ etc.).</li>
     *   <li>Single dimension: {@code XaeroWorldMap/MyServer/overworld/} — directly contains ZIPs.</li>
     * </ul>
     */
    private static List<DimensionSource> discoverSources(Path sourceDir, String fallbackServerId, String fallbackDimension) {
        List<DimensionSource> sources = new ArrayList<>();

        // Check if sourceDir itself contains ZIP files (single dimension folder).
        if (containsZips(sourceDir)) {
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
            return sources;
        }

        // Check if sourceDir is a single server dir: its immediate children contain ZIPs (dimension dirs).
        if (childrenContainZips(sourceDir)) {
            discoverDimensionDirs(sources, sourceDir, fallbackServerId);
            return sources;
        }

        // Try two-level structure: <server>/<dimension>/
        try (DirectoryStream<Path> serverDirs = Files.newDirectoryStream(sourceDir, Files::isDirectory)) {
            for (Path serverDir : serverDirs) {
                String detectedServer = MapStorage.sanitizeId(serverDir.getFileName().toString());
                if (detectedServer.isBlank()) continue;

                // Server dir with ZIPs directly (no dimension subdirs) — use fallback dimension.
                if (containsZips(serverDir)) {
                    sources.add(new DimensionSource(serverDir, detectedServer, MapStorage.normalizeDimensionId(fallbackDimension)));
                    continue;
                }

                discoverDimensionDirs(sources, serverDir, detectedServer);
            }
        } catch (IOException ignored) {
            // Fall back to flat scan.
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
        }

        return sources;
    }

    /**
     * Iterates dimension subdirs within a server directory.
     */
    private static void discoverDimensionDirs(List<DimensionSource> sources, Path serverDir, String serverId) {
        try (DirectoryStream<Path> dimDirs = Files.newDirectoryStream(serverDir, Files::isDirectory)) {
            for (Path dimDir : dimDirs) {
                String dimName = MapStorage.normalizeDimensionId(dimDir.getFileName().toString());
                if (containsZips(dimDir) || hasSubdirWithZips(dimDir)) {
                    sources.add(new DimensionSource(dimDir, serverId, dimName));
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable server directories.
        }
    }

    /**
     * Returns true if any immediate child directory of {@code dir} contains ZIP files,
     * indicating that {@code dir} is a server directory and its children are dimension directories.
     */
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

    /**
     * Extracts chunk data from a Xaero's region ZIP archive.
     * Tries PNG tile images first, then falls back to the binary {@code region.xaero} format.
     */
    private static List<ChunkData> extractRegionArchive(Path zipPath, int regionX, int regionZ, long timestamp)
            throws IOException {
        List<ChunkData> chunks = new ArrayList<>();
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            // Try PNG images first (older Xaero's format or exported tiles).
            Enumeration<? extends ZipEntry> entries = zip.entries();
            boolean hasPngs = false;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().toLowerCase();
                if (name.endsWith(".png")) {
                    hasPngs = true;
                    try (InputStream is = zip.getInputStream(entry)) {
                        BufferedImage image = ImageIO.read(is);
                        if (image != null) {
                            chunks.addAll(convertTileImage(image, regionX, regionZ, timestamp));
                        }
                    }
                }
            }

            // Try binary region.xaero format.
            ZipEntry xaeroEntry = zip.getEntry("region.xaero");
            if (xaeroEntry != null) {
                try (InputStream is = zip.getInputStream(xaeroEntry)) {
                    List<ChunkData> binaryChunks = decodeXaeroBinary(is, regionX, regionZ, timestamp);
                    if (!binaryChunks.isEmpty()) {
                        // Prefer binary data over PNG if both exist (binary has height/block info).
                        if (hasPngs) {
                            chunks.clear();
                        }
                        chunks.addAll(binaryChunks);
                    }
                } catch (IOException ex) {
                    // Binary decode failed; keep any PNG-extracted chunks.
                }
            }
        }
        return chunks;
    }

    /**
     * Decodes the Xaero binary {@code region.xaero} format.
     * <p>
     * Format: prelude (0x00FF), version (int), then per-chunk: byte coords (x<<4|z),
     * then 4x4 tiles, each tile is either absent (int -1) or 16x16 pixels.
     * Per pixel: int pixelParams, optional blockState/overlays/customColor/biome.
     */
    private static List<ChunkData> decodeXaeroBinary(InputStream rawIs, int regionX, int regionZ, long timestamp)
            throws IOException {
        List<ChunkData> chunks = new ArrayList<>();
        DataInputStream in = new DataInputStream(rawIs);

        int prelude = in.readUnsignedShort();
        if (prelude != XAERO_PRELUDE) {
            return chunks; // Not a recognized format.
        }

        int version = in.readInt();
        if (version < XAERO_VERSION_1) {
            return chunks; // Unsupported version.
        }

        int baseChunkX = regionX * REGION_CHUNKS;
        int baseChunkZ = regionZ * REGION_CHUNKS;

        // Read ChunksChunks until EOF.
        while (true) {
            int coordByte;
            try {
                coordByte = in.readUnsignedByte();
            } catch (IOException eof) {
                break; // End of stream.
            }
            if (coordByte == -1) {
                break;
            }

            int ccX = (coordByte >> 4) & 0x0F;
            int ccZ = coordByte & 0x0F;

            // Each ChunksChunk covers 4x4 tiles = 4 chunks (each tile = 16 pixels = 1 chunk).
            for (int tileZ = 0; tileZ < TILES_PER_CHUNKS_CHUNK; tileZ++) {
                for (int tileX = 0; tileX < TILES_PER_CHUNKS_CHUNK; tileX++) {
                    int marker = in.readInt();
                    if (marker == -1) {
                        continue; // Absent tile.
                    }
                    // The marker is actually the first pixelParams — push it back by processing inline.
                    int chunkX = baseChunkX + ccX * TILES_PER_CHUNKS_CHUNK + tileX;
                    int chunkZ = baseChunkZ + ccZ * TILES_PER_CHUNKS_CHUNK + tileZ;

                    ChunkData.Builder builder = ChunkData.builder(chunkX, chunkZ)
                            .timestamp(timestamp)
                            .fillBiome(ChunkData.DEFAULT_BIOME);

                    boolean hasData = false;
                    // First pixel uses `marker` as its pixelParams.
                    hasData |= decodePixel(in, builder, 0, 0, marker);

                    // Remaining 255 pixels.
                    for (int pi = 1; pi < PIXELS_PER_TILE * PIXELS_PER_TILE; pi++) {
                        int px = pi % PIXELS_PER_TILE;
                        int pz = pi / PIXELS_PER_TILE;
                        int pixelParams = in.readInt();
                        hasData |= decodePixel(in, builder, px, pz, pixelParams);
                    }

                    if (hasData) {
                        chunks.add(builder.build());
                    }
                }
            }
        }

        return chunks;
    }

    /**
     * Decodes a single Xaero pixel from pixelParams and reads any trailing fields.
     * Returns true if the pixel has meaningful data (nonzero height).
     */
    private static boolean decodePixel(DataInputStream in, ChunkData.Builder builder, int x, int z, int pixelParams)
            throws IOException {
        boolean notGrass = (pixelParams & 0x01) != 0;
        boolean hasOverlays = (pixelParams & 0x02) != 0;
        int colorType = (pixelParams >> 2) & 0x03;
        int light = (pixelParams >> 8) & 0x0F;
        int height = (pixelParams >> 12) & 0xFF;
        boolean hasBiome = (pixelParams & (1 << 20)) != 0;

        // Read optional blockState (present when notGrass).
        if (notGrass) {
            in.readInt(); // blockState ID — runtime-specific, can't map to block name.
        }

        // Read overlays.
        if (hasOverlays) {
            int numOverlays = in.readUnsignedByte();
            for (int i = 0; i < numOverlays; i++) {
                int overlayParams = in.readInt();
                boolean notWater = (overlayParams & 0x01) != 0;
                int overlayColorType = (overlayParams >> 8) & 0x0F;
                boolean opacityGt1 = (overlayParams & 0x10) != 0;
                if (!notWater) {
                    in.readInt(); // overlayBlockState
                }
                if (overlayColorType == 2) {
                    in.readInt(); // customColour
                }
                if (opacityGt1) {
                    in.readInt(); // opacity
                }
            }
        }

        // Read custom color.
        int customColor = 0;
        if (colorType == 3) {
            customColor = in.readInt();
        }

        // Read biome.
        if (hasBiome) {
            in.readUnsignedByte(); // biome ID — numeric, can't map to biome name without registry.
        }

        if (height == 0) {
            return false; // Empty/unloaded column.
        }

        // Use grass for most blocks (the common surface block), stone for notGrass.
        String blockId = notGrass ? "minecraft:stone" : "minecraft:grass_block";
        if (customColor != 0) {
            builder.setColumn(x, z, blockId, height, light, customColor | 0xFF000000);
        } else {
            builder.setColumn(x, z, blockId, height, light);
        }

        return true;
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

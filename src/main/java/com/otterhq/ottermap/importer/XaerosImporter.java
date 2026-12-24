package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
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
 * Scans ZIP region files ({@code <rx>_<rz>.zip}), derives timestamps from file modification times,
 * and converts recognized color/biome tile entries into {@link ChunkData} snapshots.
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
            List<Path> zipFiles = new ArrayList<>();
            if (Files.isDirectory(sourceDir)) {
                try (Stream<Path> walk = Files.walk(sourceDir)) {
                    walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".zip"))
                            .forEach(zipFiles::add);
                } catch (IOException ex) {
                    return new ImportResult(getId(), 0, 0, 0, 1,
                            System.currentTimeMillis() - startMs,
                            "Failed scanning Xaero's directory: " + ex.getMessage());
                }
            }

            int total = zipFiles.size();
            int imported = 0;
            int skipped = 0;
            int errors = 0;

            for (int i = 0; i < total; i++) {
                Path file = zipFiles.get(i);
                if (progress != null) {
                    progress.onProgress(i + 1, total, "Scanning " + file.getFileName());
                }
                int[] regionCoords = MapImporter.parseRegionCoords(file.getFileName().toString());
                if (regionCoords == null) {
                    continue;
                }

                try {
                    long timestamp = Files.getLastModifiedTime(file).toMillis();
                    List<ChunkData> extracted = extractRegionArchive(file, regionCoords[0], regionCoords[1], timestamp);
                    if (!extracted.isEmpty()) {
                        MergeEngine.MergeResult res = MergeEngine.mergeChunks(storage, serverId, dimension, extracted);
                        imported += res.added() + res.updated();
                        skipped += res.skippedOlder();
                        errors += res.failed();
                    }
                } catch (IOException ex) {
                    errors++;
                }
            }

            String summary = "Scanned " + total + " Xaero's region archive(s); imported "
                    + imported + " chunk(s), skipped " + skipped + " older.";
            return new ImportResult(getId(), total, imported, skipped, errors,
                    System.currentTimeMillis() - startMs, summary);
        });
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
}

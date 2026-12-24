package com.otterhq.ottermap.importer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import javax.imageio.ImageIO;

/**
 * Importer for JourneyMap PNG region tiles and JSON metadata under {@code .minecraft/journeymap/data/}.
 */
public final class JourneyMapImporter implements MapImporter {
    private static final int REGION_CHUNKS = 32;

    @Override
    public String getId() {
        return "journeymap";
    }

    @Override
    public String getDisplayName() {
        return "JourneyMap";
    }

    @Override
    public Optional<Path> detectDataDirectory(Path minecraftDir) {
        Path candidate = minecraftDir.resolve("journeymap").resolve("data");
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
            List<Path> pngFiles = new ArrayList<>();
            if (Files.isDirectory(sourceDir)) {
                try (Stream<Path> walk = Files.walk(sourceDir)) {
                    walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".png"))
                            .forEach(pngFiles::add);
                } catch (IOException ex) {
                    return new ImportResult(getId(), 0, 0, 0, 1,
                            System.currentTimeMillis() - startMs,
                            "Failed scanning JourneyMap directory: " + ex.getMessage());
                }
            }

            int total = pngFiles.size();
            int imported = 0;
            int skipped = 0;
            int errors = 0;

            for (int i = 0; i < total; i++) {
                Path tileFile = pngFiles.get(i);
                if (progress != null) {
                    progress.onProgress(i + 1, total, "Reading " + tileFile.getFileName());
                }
                int[] regionCoords = MapImporter.parseRegionCoords(tileFile.getFileName().toString());
                if (regionCoords == null) {
                    continue;
                }

                try {
                    long timestamp = Files.getLastModifiedTime(tileFile).toMillis();
                    String biomeHint = readBiomeMetadata(tileFile);
                    BufferedImage image = ImageIO.read(tileFile.toFile());
                    if (image == null) {
                        continue;
                    }
                    List<ChunkData> chunks = convertPngRegion(image, regionCoords[0], regionCoords[1], timestamp, biomeHint);
                    MergeEngine.MergeResult res = MergeEngine.mergeChunks(storage, serverId, dimension, chunks);
                    imported += res.added() + res.updated();
                    skipped += res.skippedOlder();
                    errors += res.failed();
                } catch (IOException ex) {
                    errors++;
                }
            }

            String summary = "Scanned " + total + " JourneyMap tile(s); imported "
                    + imported + " chunk(s), skipped " + skipped + " older.";
            return new ImportResult(getId(), total, imported, skipped, errors,
                    System.currentTimeMillis() - startMs, summary);
        });
    }

    private static String readBiomeMetadata(Path pngFile) {
        String name = pngFile.getFileName().toString();
        Path metaFile = pngFile.resolveSibling(name.substring(0, name.length() - 4) + ".json");
        if (!Files.exists(metaFile)) {
            return ChunkData.DEFAULT_BIOME;
        }
        try (Reader reader = Files.newBufferedReader(metaFile, StandardCharsets.UTF_8)) {
            JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
            if (obj.has("biome") && obj.get("biome").isJsonPrimitive()) {
                return obj.get("biome").getAsString();
            }
        } catch (Exception ignored) {
            // Fall back to default biome when metadata differs.
        }
        return ChunkData.DEFAULT_BIOME;
    }

    private static List<ChunkData> convertPngRegion(
            BufferedImage image,
            int regionX,
            int regionZ,
            long timestamp,
            String biomeId
    ) {
        List<ChunkData> chunks = new ArrayList<>();
        int chunksX = Math.min(REGION_CHUNKS, image.getWidth() / ChunkData.SIZE);
        int chunksZ = Math.min(REGION_CHUNKS, image.getHeight() / ChunkData.SIZE);
        int baseChunkX = regionX * REGION_CHUNKS;
        int baseChunkZ = regionZ * REGION_CHUNKS;

        for (int cz = 0; cz < chunksZ; cz++) {
            for (int cx = 0; cx < chunksX; cx++) {
                ChunkData.Builder builder = ChunkData.builder(baseChunkX + cx, baseChunkZ + cz)
                        .timestamp(timestamp)
                        .fillBiome(biomeId);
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
                    chunks.add(builder.build());
                }
            }
        }
        return chunks;
    }
}

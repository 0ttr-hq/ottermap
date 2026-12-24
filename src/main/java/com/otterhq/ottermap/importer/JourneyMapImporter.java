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
import java.nio.file.DirectoryStream;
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
 * <p>
 * JourneyMap layout: {@code journeymap/data/<server>/DIM0/day/<rx>,<rz>.png}.
 * When importing from the top-level data directory, all server/dimension combinations are discovered
 * automatically. When a subdirectory is passed directly, it falls back to caller-supplied serverId/dimension.
 */
public final class JourneyMapImporter implements MapImporter {
    private static final int REGION_CHUNKS = 32;
    // Known JourneyMap dimension directory prefixes/names.
    private static final String[] DIM_PREFIXES = {"DIM", "the_nether", "the_end", "overworld"};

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

            List<DimensionSource> sources = discoverSources(sourceDir, serverId, dimension);
            if (sources.isEmpty()) {
                return new ImportResult(getId(), 0, 0, 0, 0,
                        System.currentTimeMillis() - startMs,
                        "No JourneyMap region tiles found.");
            }

            int totalFiles = 0;
            int imported = 0;
            int skipped = 0;
            int errors = 0;

            for (DimensionSource src : sources) {
                List<Path> pngFiles = new ArrayList<>();
                try (Stream<Path> walk = Files.walk(src.path)) {
                    walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".png"))
                            .forEach(pngFiles::add);
                } catch (IOException ex) {
                    errors++;
                    continue;
                }

                totalFiles += pngFiles.size();
                for (int i = 0; i < pngFiles.size(); i++) {
                    Path tileFile = pngFiles.get(i);
                    if (progress != null) {
                        progress.onProgress(totalFiles - pngFiles.size() + i + 1, totalFiles,
                                "Reading " + src.serverId + "/" + src.dimension + "/" + tileFile.getFileName());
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
                        MergeEngine.MergeResult res = MergeEngine.mergeChunks(storage, src.serverId, src.dimension, chunks);
                        imported += res.added() + res.updated();
                        skipped += res.skippedOlder();
                        errors += res.failed();
                    } catch (IOException ex) {
                        errors++;
                    }
                }
            }

            String summary = "Scanned " + totalFiles + " JourneyMap tile(s) across "
                    + sources.size() + " dimension(s); imported "
                    + imported + " chunk(s), skipped " + skipped + " older.";
            return new ImportResult(getId(), totalFiles, imported, skipped, errors,
                    System.currentTimeMillis() - startMs, summary);
        });
    }

    /**
     * Discovers server/dimension pairs from JourneyMap's data directory.
     * Layout: {@code journeymap/data/<server>/DIM0/day/...}
     * DIM0 = overworld, DIM-1 = nether, DIM1 = end. Also handles custom dimension names.
     */
    private static List<DimensionSource> discoverSources(Path sourceDir, String fallbackServerId, String fallbackDimension) {
        List<DimensionSource> sources = new ArrayList<>();

        // If sourceDir itself contains PNGs, treat as single flat source.
        if (containsPngs(sourceDir)) {
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
            return sources;
        }

        // Try JourneyMap's standard layout: <server>/<DIMn>/<layer>/
        try (DirectoryStream<Path> serverDirs = Files.newDirectoryStream(sourceDir, Files::isDirectory)) {
            for (Path serverDir : serverDirs) {
                String detectedServer = MapStorage.sanitizeId(serverDir.getFileName().toString());
                if (detectedServer.isBlank()) continue;

                // Check if this is a dimension dir directly (user passed server dir).
                if (isDimensionDir(serverDir)) {
                    String dim = jmDimensionName(serverDir.getFileName().toString());
                    addLayerSources(sources, serverDir, fallbackServerId, dim);
                    continue;
                }

                try (DirectoryStream<Path> dimDirs = Files.newDirectoryStream(serverDir, Files::isDirectory)) {
                    for (Path dimDir : dimDirs) {
                        String dim = jmDimensionName(dimDir.getFileName().toString());
                        addLayerSources(sources, dimDir, detectedServer, dim);
                    }
                } catch (IOException ignored) {
                    // Skip unreadable server directories.
                }
            }
        } catch (IOException ignored) {
            sources.add(new DimensionSource(sourceDir, fallbackServerId, MapStorage.normalizeDimensionId(fallbackDimension)));
        }

        return sources;
    }

    /**
     * JourneyMap stores tiles inside layer subdirs (day, night, topo, etc.).
     * Add a source for each layer dir that contains PNGs, or for the dim dir itself if flat.
     */
    private static void addLayerSources(List<DimensionSource> sources, Path dimDir, String serverId, String dimension) {
        if (containsPngs(dimDir)) {
            sources.add(new DimensionSource(dimDir, serverId, dimension));
            return;
        }
        try (DirectoryStream<Path> layerDirs = Files.newDirectoryStream(dimDir, Files::isDirectory)) {
            for (Path layerDir : layerDirs) {
                if (containsPngs(layerDir) || hasSubdirWithPngs(layerDir)) {
                    sources.add(new DimensionSource(layerDir, serverId, dimension));
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable directories.
        }
    }

    private static boolean isDimensionDir(Path dir) {
        String name = dir.getFileName().toString();
        for (String prefix : DIM_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String jmDimensionName(String dirName) {
        return switch (dirName) {
            case "DIM0" -> "overworld";
            case "DIM-1" -> "the_nether";
            case "DIM1" -> "the_end";
            default -> MapStorage.normalizeDimensionId(dirName);
        };
    }

    private static boolean containsPngs(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.png")) {
            return stream.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasSubdirWithPngs(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path sub : stream) {
                if (containsPngs(sub)) return true;
            }
        } catch (IOException e) {
            // ignore
        }
        return false;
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

    private record DimensionSource(Path path, String serverId, String dimension) {
    }
}

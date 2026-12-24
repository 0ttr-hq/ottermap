package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Importer for CivModern map data stored in SQLite databases.
 * <p>
 * CivModern layout: {@code .minecraft/civmodern/<server>/map.sqlite} or
 * {@code .minecraft/config/civmodern/<server>/map.sqlite}.
 * <p>
 * The database contains a {@code regions} table with Zstd-compressed binary data:
 * <ul>
 *   <li>{@code map}: 512×512×4 bytes of ARGB pixel colors</li>
 *   <li>{@code y_levels}: 512×512×2 bytes of short heights</li>
 *   <li>{@code chunk_timestamps}: 32×32×8 bytes of per-chunk timestamps</li>
 * </ul>
 * The {@code blocks} and {@code biomes} tables map integer IDs to string names.
 */
public final class CivModernImporter implements MapImporter {
    private static final int REGION_CHUNKS = 32;
    private static final int REGION_BLOCKS = REGION_CHUNKS * ChunkData.SIZE; // 512
    private static final int MAP_DATA_SIZE = REGION_BLOCKS * REGION_BLOCKS * 4;
    private static final int Y_LEVELS_SIZE = REGION_BLOCKS * REGION_BLOCKS * 2;
    private static final int TIMESTAMPS_SIZE = REGION_CHUNKS * REGION_CHUNKS * 8;

    @Override
    public String getId() {
        return "civmodern";
    }

    @Override
    public String getDisplayName() {
        return "CivModern";
    }

    @Override
    public Optional<Path> detectDataDirectory(Path minecraftDir) {
        List<Path> candidates = List.of(
                minecraftDir.resolve("civmodern"),
                minecraftDir.resolve("config").resolve("civmodern")
        );
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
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

            // Find map.sqlite files in the source directory tree.
            List<DatabaseSource> databases = discoverDatabases(sourceDir, serverId);
            if (databases.isEmpty()) {
                return new ImportResult(getId(), 0, 0, 0, 0,
                        System.currentTimeMillis() - startMs,
                        "No CivModern map.sqlite databases found.");
            }

            int totalRegions = 0;
            int imported = 0;
            int skipped = 0;
            int errors = 0;

            for (DatabaseSource db : databases) {
                try {
                    ImportCounts counts = importDatabase(db.path, storage, db.serverId, dimension, progress, totalRegions);
                    totalRegions += counts.total;
                    imported += counts.imported;
                    skipped += counts.skipped;
                    errors += counts.errors;
                } catch (Exception ex) {
                    errors++;
                }
            }

            String summary = "Scanned " + totalRegions + " CivModern region(s) across "
                    + databases.size() + " database(s); imported "
                    + imported + " chunk(s), skipped " + skipped + " older.";
            return new ImportResult(getId(), totalRegions, imported, skipped, errors,
                    System.currentTimeMillis() - startMs, summary);
        });
    }

    /**
     * Discovers CivModern map.sqlite databases in the source directory.
     * Layout: {@code civmodern/<server>/map.sqlite}
     */
    private static List<DatabaseSource> discoverDatabases(Path sourceDir, String fallbackServerId) {
        List<DatabaseSource> databases = new ArrayList<>();

        // Check if sourceDir itself contains map.sqlite.
        Path directDb = sourceDir.resolve("map.sqlite");
        if (Files.isRegularFile(directDb)) {
            databases.add(new DatabaseSource(directDb, fallbackServerId));
            return databases;
        }

        // Look for server subdirectories with map.sqlite.
        try (var serverDirs = Files.newDirectoryStream(sourceDir, Files::isDirectory)) {
            for (Path serverDir : serverDirs) {
                Path db = serverDir.resolve("map.sqlite");
                if (Files.isRegularFile(db)) {
                    String detectedServer = MapStorage.sanitizeId(serverDir.getFileName().toString());
                    if (!detectedServer.isBlank()) {
                        databases.add(new DatabaseSource(db, detectedServer));
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall back to direct database check.
        }

        return databases;
    }

    /**
     * Imports all regions from a single CivModern SQLite database.
     */
    private static ImportCounts importDatabase(
            Path dbPath,
            MapStorage storage,
            String serverId,
            String dimension,
            ProgressCallback progress,
            int previousTotal
    ) throws SQLException {
        int total = 0;
        int imported = 0;
        int skipped = 0;
        int errors = 0;

        String jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
            // Discover all region coordinates.
            Set<RegionKey> regionKeys = new HashSet<>();
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT DISTINCT x, z FROM regions")) {
                while (rs.next()) {
                    regionKeys.add(new RegionKey(rs.getInt("x"), rs.getInt("z")));
                }
            }

            total = regionKeys.size();

            // Read block ID to name mapping if available.
            Map<Integer, String> blockNames = new HashMap<>();
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT name, id FROM blocks")) {
                while (rs.next()) {
                    blockNames.put(rs.getInt("id"), rs.getString("name"));
                }
            } catch (SQLException ignored) {
                // blocks table may not exist in older versions.
            }

            int processed = 0;
            try (PreparedStatement mapStmt = conn.prepareStatement(
                         "SELECT data FROM regions WHERE x = ? AND z = ? AND type = 'map'");
                 PreparedStatement yStmt = conn.prepareStatement(
                         "SELECT data FROM regions WHERE x = ? AND z = ? AND type = 'y_levels'");
                 PreparedStatement tsStmt = conn.prepareStatement(
                         "SELECT data FROM regions WHERE x = ? AND z = ? AND type = 'chunk_timestamps'")) {

                for (RegionKey rk : regionKeys) {
                    processed++;
                    if (progress != null) {
                        progress.onProgress(previousTotal + processed, previousTotal + total,
                                "CivModern " + serverId + " region (" + rk.x + ", " + rk.z + ")");
                    }

                    try {
                        byte[] mapCompressed = getRegionBlob(mapStmt, rk.x, rk.z);
                        byte[] yCompressed = getRegionBlob(yStmt, rk.x, rk.z);
                        byte[] tsCompressed = getRegionBlob(tsStmt, rk.x, rk.z);

                        if (mapCompressed == null) {
                            continue; // No map data for this region.
                        }

                        int[] mapData = decompressIntArray(mapCompressed, MAP_DATA_SIZE);
                        short[] yLevels = yCompressed != null ? decompressShortArray(yCompressed, Y_LEVELS_SIZE) : null;
                        long[] timestamps = tsCompressed != null ? decompressLongArray(tsCompressed, TIMESTAMPS_SIZE) : null;

                        if (mapData == null) {
                            errors++;
                            continue;
                        }

                        List<ChunkData> chunks = convertRegion(rk.x, rk.z, mapData, yLevels, timestamps);
                        if (!chunks.isEmpty()) {
                            MergeEngine.MergeResult res = MergeEngine.mergeChunks(storage, serverId, dimension, chunks);
                            imported += res.added() + res.updated();
                            skipped += res.skippedOlder();
                            errors += res.failed();
                        }
                    } catch (Exception ex) {
                        errors++;
                    }
                }
            }
        }

        return new ImportCounts(total, imported, skipped, errors);
    }

    private static byte[] getRegionBlob(PreparedStatement stmt, int x, int z) throws SQLException {
        stmt.setInt(1, x);
        stmt.setInt(2, z);
        try (ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                return rs.getBytes("data");
            }
        }
        return null;
    }

    /**
     * Decompresses Zstd data into an int array. Falls back gracefully if Zstd is unavailable.
     */
    private static int[] decompressIntArray(byte[] compressed, int expectedSize) {
        byte[] raw = decompressZstd(compressed, expectedSize);
        if (raw == null || raw.length < expectedSize) return null;
        IntBuffer buf = ByteBuffer.wrap(raw, 0, expectedSize).order(ByteOrder.BIG_ENDIAN).asIntBuffer();
        int[] result = new int[buf.remaining()];
        buf.get(result);
        return result;
    }

    private static short[] decompressShortArray(byte[] compressed, int expectedSize) {
        byte[] raw = decompressZstd(compressed, expectedSize);
        if (raw == null || raw.length < expectedSize) return null;
        ShortBuffer buf = ByteBuffer.wrap(raw, 0, expectedSize).order(ByteOrder.BIG_ENDIAN).asShortBuffer();
        short[] result = new short[buf.remaining()];
        buf.get(result);
        return result;
    }

    private static long[] decompressLongArray(byte[] compressed, int expectedSize) {
        byte[] raw = decompressZstd(compressed, expectedSize);
        if (raw == null || raw.length < expectedSize) return null;
        var buf = ByteBuffer.wrap(raw, 0, expectedSize).order(ByteOrder.BIG_ENDIAN).asLongBuffer();
        long[] result = new long[buf.remaining()];
        buf.get(result);
        return result;
    }

    /**
     * Decompresses Zstd-compressed data. Uses Zstd-JNI if available.
     */
    private static byte[] decompressZstd(byte[] compressed, int expectedSize) {
        try {
            // Try Zstd-JNI decompression.
            return com.github.luben.zstd.Zstd.decompress(compressed, expectedSize);
        } catch (NoClassDefFoundError | UnsatisfiedLinkError ex) {
            // Zstd-JNI not available — cannot decompress.
            return null;
        } catch (Exception ex) {
            // Decompression error.
            return null;
        }
    }

    /**
     * Converts CivModern region data (map colors + optional heights + optional timestamps) into chunks.
     */
    private static List<ChunkData> convertRegion(int regionX, int regionZ, int[] mapData, short[] yLevels, long[] timestamps) {
        List<ChunkData> chunks = new ArrayList<>();
        int baseChunkX = regionX * REGION_CHUNKS;
        int baseChunkZ = regionZ * REGION_CHUNKS;

        for (int cz = 0; cz < REGION_CHUNKS; cz++) {
            for (int cx = 0; cx < REGION_CHUNKS; cx++) {
                long timestamp = System.currentTimeMillis();
                if (timestamps != null) {
                    int tsIdx = cz * REGION_CHUNKS + cx;
                    if (tsIdx < timestamps.length && timestamps[tsIdx] > 0) {
                        timestamp = timestamps[tsIdx];
                    }
                }

                ChunkData.Builder builder = ChunkData.builder(baseChunkX + cx, baseChunkZ + cz)
                        .timestamp(timestamp)
                        .fillBiome(ChunkData.DEFAULT_BIOME);

                boolean hasOpaque = false;
                for (int lz = 0; lz < ChunkData.SIZE; lz++) {
                    for (int lx = 0; lx < ChunkData.SIZE; lx++) {
                        int bx = cx * ChunkData.SIZE + lx;
                        int bz = cz * ChunkData.SIZE + lz;
                        int idx = bz * REGION_BLOCKS + bx;

                        if (idx >= mapData.length) continue;
                        int argb = mapData[idx];
                        if ((argb >>> 24) < 16) continue; // Transparent/empty.

                        int height = 64;
                        if (yLevels != null) {
                            int yIdx = bz * REGION_BLOCKS + bx;
                            if (yIdx < yLevels.length) {
                                height = yLevels[yIdx];
                            }
                        }

                        builder.setColumn(lx, lz, "minecraft:stone", height, 15, argb | 0xFF000000);
                        hasOpaque = true;
                    }
                }

                if (hasOpaque) {
                    chunks.add(builder.build());
                }
            }
        }
        return chunks;
    }

    private record DatabaseSource(Path path, String serverId) {
    }

    private record RegionKey(int x, int z) {
    }

    private record ImportCounts(int total, int imported, int skipped, int errors) {
    }
}

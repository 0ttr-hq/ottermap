package com.otterhq.ottermap.storage;

import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.sharing.ExportImport;
import com.otterhq.ottermap.waypoint.Waypoint;
import com.otterhq.ottermap.waypoint.WaypointManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageTest {

    @TempDir
    Path tempDir;

    @Test
    void chunkDataRoundTripsAndVerifiesCrc32() throws IOException {
        ChunkData original = sampleChunk(3, -5, 1000L, "minecraft:grass_block", 72, 12, 0xFF55AA33);
        byte[] raw = original.toBytes();
        ChunkData decoded = ChunkData.fromBytes(raw);

        assertEquals(original.getChunkX(), decoded.getChunkX());
        assertEquals(original.getChunkZ(), decoded.getChunkZ());
        assertEquals(original.getTimestamp(), decoded.getTimestamp());
        assertEquals("minecraft:grass_block", decoded.getBlockId(4, 9));
        assertEquals(72, decoded.getHeight(4, 9));
        assertEquals(12, decoded.getBlockLight(4, 9));
        assertEquals(0xFF55AA33, decoded.getColor(4, 9));
        assertEquals("minecraft:forest", decoded.getBiomeId(8, 8));
        assertTrue(original.contentEquals(decoded));

        byte[] compressed = original.toCompressedBytes();
        assertTrue(original.contentEquals(ChunkData.fromCompressedBytes(compressed)));

        // Corrupt a single payload byte and verify CRC32 failure.
        raw[10] ^= 0x01;
        assertThrows(IOException.class, () -> ChunkData.fromBytes(raw));
    }

    @Test
    void regionFileReadsWritesOverwritesAndCompacts() throws IOException {
        Path regionPath = tempDir.resolve(RegionFile.fileName(0, 0));
        try (RegionFile region = new RegionFile(regionPath, 0, 0)) {
            ChunkData v1 = sampleChunk(1, 2, 100L, "minecraft:stone", 64, 0, 0);
            assertTrue(region.writeChunk(v1).isEmpty());
            assertEquals(1, region.getChunkCount());

            ChunkData v2 = sampleChunk(1, 2, 200L, "minecraft:sand", 66, 4, 0xFFDBCFA3);
            Optional<ChunkData> prev = region.writeChunk(v2);
            assertTrue(prev.isPresent());
            assertEquals("minecraft:stone", prev.get().getBlockId(0, 0));
            assertEquals(200L, region.getTimestamp(1, 2));

            assertEquals(1, region.getManifest().size());
            region.compact();

            Optional<ChunkData> reloaded = region.readChunk(1, 2);
            assertTrue(reloaded.isPresent());
            assertEquals("minecraft:sand", reloaded.get().getBlockId(0, 0));
            assertEquals(200L, reloaded.get().getTimestamp());
        }
    }

    @Test
    void mergeEngineUsesMostRecentCaptureWins() throws IOException {
        HistoryManager history = new HistoryManager(true, 10, 30);
        try (MapStorage storage = new MapStorage(tempDir.resolve("map"), history)) {
            ChunkData initial = sampleChunk(0, 0, 1000L, "minecraft:stone", 64, 0, 0);
            ChunkData older = sampleChunk(0, 0, 500L, "minecraft:dirt", 60, 0, 0);
            ChunkData newer = sampleChunk(0, 0, 2000L, "minecraft:grass_block", 70, 5, 0);
            ChunkData fresh = sampleChunk(1, 0, 1500L, "minecraft:water", 62, 0, 0);

            assertEquals(MergeEngine.MergeOutcome.ADDED, MergeEngine.mergeChunk(storage, "srv", "overworld", initial));
            assertEquals(MergeEngine.MergeOutcome.SKIPPED_OLDER, MergeEngine.mergeChunk(storage, "srv", "overworld", older));
            assertEquals(MergeEngine.MergeOutcome.UPDATED, MergeEngine.mergeChunk(storage, "srv", "overworld", newer));

            MergeEngine.MergeResult batch = MergeEngine.mergeChunks(storage, "srv", "overworld", List.of(older, fresh));
            assertEquals(1, batch.added());
            assertEquals(1, batch.skippedOlder());

            ChunkData stored = storage.getChunk("srv", "overworld", 0, 0).orElseThrow();
            assertEquals(2000L, stored.getTimestamp());
            assertEquals("minecraft:grass_block", stored.getBlockId(0, 0));

            Map<Long, Long> local = Map.of(
                    MapStorage.packChunkPos(0, 0), 2000L,
                    MapStorage.packChunkPos(1, 0), 1500L
            );
            Map<Long, Long> remote = Map.of(
                    MapStorage.packChunkPos(0, 0), 1000L,
                    MapStorage.packChunkPos(1, 0), 1500L
            );
            List<Long> toSend = MergeEngine.computeChunksToSend(local, remote);
            assertEquals(List.of(MapStorage.packChunkPos(0, 0)), toSend);
        }
    }

    @Test
    void historyTracksReconstructsAndPrunesByCountAndAge() throws IOException {
        HistoryManager history = new HistoryManager(true, 3, 30);
        Path dimDir = tempDir.resolve("hist-dim");
        long now = System.currentTimeMillis();
        long expiredTs = now - TimeUnit.DAYS.toMillis(45);

        ChunkData v0 = sampleChunk(2, 2, expiredTs, "minecraft:bedrock", 5, 0, 0);
        ChunkData v1 = sampleChunk(2, 2, now - 4000L, "minecraft:stone", 60, 0, 0);
        ChunkData v2 = sampleChunk(2, 2, now - 3000L, "minecraft:cobblestone", 62, 3, 0);
        ChunkData v3 = sampleChunk(2, 2, now - 2000L, "minecraft:oak_planks", 64, 8, 0);
        ChunkData v4 = sampleChunk(2, 2, now - 1000L, "minecraft:brick_stairs", 66, 12, 0);

        history.recordPreviousVersion(dimDir, v0, v1);
        history.recordPreviousVersion(dimDir, v1, v2);
        history.recordPreviousVersion(dimDir, v2, v3);
        history.recordPreviousVersion(dimDir, v3, v4);

        List<ChunkData> chain = history.getHistory(dimDir, v4);
        assertEquals(3, chain.size());
        assertEquals("minecraft:oak_planks", chain.get(0).getBlockId(0, 0));
        assertEquals("minecraft:cobblestone", chain.get(1).getBlockId(0, 0));
        assertEquals("minecraft:stone", chain.get(2).getBlockId(0, 0));
    }

    @Test
    void mapStorageHandlesConcurrentWritesSafely() throws Exception {
        HistoryManager history = new HistoryManager(false, 10, 30);
        try (MapStorage storage = new MapStorage(tempDir.resolve("concurrent"), history)) {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                final int threadId = t;
                tasks.add(() -> {
                    for (int i = 0; i < 20; i++) {
                        int cx = threadId * 20 + i;
                        storage.saveChunk("mc.example.com", "minecraft:overworld",
                                sampleChunk(cx, 0, 1000L + i, "minecraft:stone", 64 + (i % 8), i % 15, 0));
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get(10, TimeUnit.SECONDS);
            }
            pool.shutdownNow();

            assertEquals(80, storage.getDimensionManifest("mc.example.com", "overworld").size());
        }
    }

    @Test
    void exportImportSupportsFullAndPartialRegionExports() throws IOException {
        HistoryManager history = new HistoryManager(false, 10, 30);
        try (MapStorage src = new MapStorage(tempDir.resolve("src"), history);
             MapStorage dst = new MapStorage(tempDir.resolve("dst"), history)) {
            src.saveChunk("s", "overworld", sampleChunk(0, 0, 1000L, "minecraft:grass_block", 64, 0, 0));
            src.saveChunk("s", "overworld", sampleChunk(40, 40, 1000L, "minecraft:sand", 65, 0, 0));

            Path fullExport = tempDir.resolve("full.ottermap-export");
            assertEquals(2, ExportImport.exportDimension(src, "s", "overworld", fullExport));
            assertEquals("overworld", ExportImport.readExportDimension(fullExport));

            Path partialExport = tempDir.resolve("partial.ottermap-export");
            assertEquals(1, ExportImport.exportRegions(src, "s", "overworld", 0, 0, 0, 0, partialExport));

            MergeEngine.MergeResult partialRes = ExportImport.importFile(dst, "s", null, partialExport);
            assertEquals(1, partialRes.added());
            assertTrue(dst.getChunk("s", "overworld", 0, 0).isPresent());
            assertFalse(dst.getChunk("s", "overworld", 40, 40).isPresent());

            MergeEngine.MergeResult fullRes = ExportImport.importFile(dst, "s", null, fullExport);
            assertEquals(1, fullRes.added());
            assertEquals(1, fullRes.skippedOlder());
        }
    }

    @Test
    void configAndWaypointsPersistAndValidate() throws IOException {
        Path cfgPath = tempDir.resolve("ottermap.json");
        OtterMapConfig cfg = OtterMapConfig.load(cfgPath);
        assertEquals(128, cfg.minimap.size);
        assertEquals("circle", cfg.minimap.shape);
        assertEquals("top-right", cfg.minimap.position);
        assertEquals(64, cfg.radar.range);
        assertEquals(1000L, cfg.capture.interval);

        cfg.minimap.size = 9999;
        cfg.radar.range = 512;
        cfg.minimap.shape = "triangle";
        cfg.save(cfgPath);

        OtterMapConfig reloaded = OtterMapConfig.load(cfgPath);
        assertEquals(320, reloaded.minimap.size);
        assertEquals(256, reloaded.radar.range);
        assertEquals("circle", reloaded.minimap.shape);

        WaypointManager wpm = new WaypointManager(tempDir.resolve("wp-root"));
        wpm.addWaypoint("srv", Waypoint.create("Base", 120, 64, -340, "overworld"));
        assertEquals(1, wpm.listWaypoints("srv", "overworld").size());
        assertTrue(wpm.removeWaypoint("srv", "overworld", "Base"));
        assertTrue(wpm.listWaypoints("srv", "overworld").isEmpty());
    }

    private static ChunkData sampleChunk(
            int chunkX,
            int chunkZ,
            long timestamp,
            String blockId,
            int height,
            int light,
            int color
    ) {
        ChunkData.Builder builder = ChunkData.builder(chunkX, chunkZ).timestamp(timestamp);
        for (int z = 0; z < ChunkData.SIZE; z++) {
            for (int x = 0; x < ChunkData.SIZE; x++) {
                builder.setColumn(x, z, blockId, height, light, color);
            }
        }
        builder.fillBiome("minecraft:plains");
        builder.setBiome(2, 2, "minecraft:forest");
        return builder.build();
    }
}

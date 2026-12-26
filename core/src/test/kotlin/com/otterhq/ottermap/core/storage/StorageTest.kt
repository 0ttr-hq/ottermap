package com.otterhq.ottermap.core.storage

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StorageTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun chunkSnapshotRoundTripsAndVerifiesCrc32() {
        val original = sampleChunk(3, -5, 1000L, "minecraft:grass_block", 72, 12, Argb(0xFF55AA33.toInt()))
        val raw = original.toBytes()
        val decoded = ChunkSnapshot.fromBytes(raw)

        assertEquals(original.chunkX, decoded.chunkX)
        assertEquals(original.chunkZ, decoded.chunkZ)
        assertEquals(original.timestamp, decoded.timestamp)
        assertEquals("minecraft:grass_block", decoded.blockId(4, 9))
        assertEquals(72, decoded.height(4, 9))
        assertEquals(12, decoded.blockLight(4, 9))
        assertEquals(Argb(0xFF55AA33.toInt()), decoded.color(4, 9))
        assertEquals("minecraft:forest", decoded.biomeId(8, 8))
        assertTrue(original.contentEquals(decoded))
        assertTrue(original.contentEquals(ChunkSnapshot.fromCompressedBytes(original.toCompressedBytes())))

        raw[10] = (raw[10].toInt() xor 0x01).toByte()
        assertThrows(IOException::class.java) { ChunkSnapshot.fromBytes(raw) }
    }

    @Test
    fun regionFileReadsWritesOverwritesAndCompacts() {
        val regionCoord = RegionCoord(0, 0)
        val regionPath = tempDir.resolve(regionCoord.regionFileName)
        RegionFile(regionPath, regionCoord).use { region ->
            val v1 = sampleChunk(1, 2, 100L, "minecraft:stone", 64, 0, Argb.TRANSPARENT)
            assertNull(region.writeChunk(v1))
            assertEquals(1, region.chunkCount)

            val v2 = sampleChunk(1, 2, 200L, "minecraft:sand", 66, 4, Argb(0xFFDBCFA3.toInt()))
            val prev = region.writeChunk(v2)
            assertNotNull(prev)
            assertEquals("minecraft:stone", prev?.blockId(0, 0))
            assertEquals(200L, region.timestamp(1, 2))
            assertEquals(1, region.manifest().size)

            region.compact()
            val reloaded = region.readChunk(1, 2)
            assertEquals("minecraft:sand", reloaded?.blockId(0, 0))
            assertEquals(200L, reloaded?.timestamp)
        }
    }

    @Test
    fun mergeEngineUsesMostRecentCaptureWins() {
        val history = HistoryManager(enabled = true, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("map"), history).use { storage ->
            val initial = sampleChunk(0, 0, 1000L, "minecraft:stone", 64, 0, Argb.TRANSPARENT)
            val older = sampleChunk(0, 0, 500L, "minecraft:dirt", 60, 0, Argb.TRANSPARENT)
            val newer = sampleChunk(0, 0, 2000L, "minecraft:grass_block", 70, 5, Argb.TRANSPARENT)
            val fresh = sampleChunk(1, 0, 1500L, "minecraft:water", 62, 0, Argb.TRANSPARENT)

            assertEquals(MergeOutcome.ADDED, MergeEngine.mergeChunk(storage, "srv", DimensionId.OVERWORLD, initial))
            assertEquals(MergeOutcome.SKIPPED_OLDER, MergeEngine.mergeChunk(storage, "srv", DimensionId.OVERWORLD, older))
            assertEquals(MergeOutcome.UPDATED, MergeEngine.mergeChunk(storage, "srv", DimensionId.OVERWORLD, newer))

            val batch = MergeEngine.mergeChunks(storage, "srv", DimensionId.OVERWORLD, listOf(older, fresh))
            assertEquals(1, batch.added)
            assertEquals(1, batch.skippedOlder)

            val stored = storage.getChunk("srv", DimensionId.OVERWORLD, ChunkCoord(0, 0))
            assertEquals(2000L, stored?.timestamp)
            assertEquals("minecraft:grass_block", stored?.blockId(0, 0))

            val local = mapOf(ChunkCoord(0, 0) to 2000L, ChunkCoord(1, 0) to 1500L)
            val remote = mapOf(ChunkCoord(0, 0) to 1000L, ChunkCoord(1, 0) to 1500L)
            assertEquals(listOf(ChunkCoord(0, 0)), MergeEngine.computeChunksToSend(local, remote))
            assertEquals(emptyList<ChunkCoord>(), MergeEngine.computeMissingOrNewer(local, remote))
        }
    }

    @Test
    fun historyTracksReconstructsAndPrunesByCountAndAge() {
        val history = HistoryManager(enabled = true, maxEntriesPerChunk = 3, maxAgeDays = 30)
        val dimDir = tempDir.resolve("hist-dim")
        val now = System.currentTimeMillis()
        val expiredTs = now - TimeUnit.DAYS.toMillis(45)

        val v0 = sampleChunk(2, 2, expiredTs, "minecraft:bedrock", 5, 0, Argb.TRANSPARENT)
        val v1 = sampleChunk(2, 2, now - 4000L, "minecraft:stone", 60, 0, Argb.TRANSPARENT)
        val v2 = sampleChunk(2, 2, now - 3000L, "minecraft:cobblestone", 62, 3, Argb.TRANSPARENT)
        val v3 = sampleChunk(2, 2, now - 2000L, "minecraft:oak_planks", 64, 8, Argb.TRANSPARENT)
        val v4 = sampleChunk(2, 2, now - 1000L, "minecraft:brick_stairs", 66, 12, Argb.TRANSPARENT)

        history.recordPreviousVersion(dimDir, v0, v1)
        history.recordPreviousVersion(dimDir, v1, v2)
        history.recordPreviousVersion(dimDir, v2, v3)
        history.recordPreviousVersion(dimDir, v3, v4)

        val chain = history.getHistory(dimDir, v4)
        assertEquals(3, chain.size)
        assertEquals("minecraft:oak_planks", chain[0].blockId(0, 0))
        assertEquals("minecraft:cobblestone", chain[1].blockId(0, 0))
        assertEquals("minecraft:stone", chain[2].blockId(0, 0))
        assertEquals(3, history.getHistoryTimestamps(dimDir, ChunkCoord(2, 2)).size)
    }

    @Test
    fun mapStorageHandlesConcurrentWritesSafely() {
        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("concurrent"), history).use { storage ->
            val pool = Executors.newFixedThreadPool(4)
            try {
                val tasks = (0 until 4).map { threadId ->
                    Callable {
                        for (i in 0 until 20) {
                            val cx = threadId * 20 + i
                            storage.saveChunk(
                                "mc.example.com",
                                DimensionId.normalize("minecraft:overworld"),
                                sampleChunk(cx, 0, 1000L + i, "minecraft:stone", 64 + (i % 8), i % 15, Argb.TRANSPARENT)
                            )
                        }
                    }
                }
                pool.invokeAll(tasks).forEach { it.get(10, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(80, storage.getDimensionManifest("mc.example.com", DimensionId.OVERWORLD).size)
        }
    }

    @Test
    fun coordinatesPackAndUnpackNegativeValues() {
        val c = ChunkCoord(-17, -33)
        assertEquals(-17, c.x)
        assertEquals(-33, c.z)
        assertEquals(RegionCoord(-1, -2), c.region)
        assertEquals(15, c.localX)
        assertEquals(31, c.localZ)
        assertEquals(c, c.region.chunkAt(15, 31))
        assertEquals("r.-1.-2.stitchmap", c.region.regionFileName)
        assertEquals("h.-1.-2.stitchmap-hist", c.region.historyFileName)
        assertEquals(RegionCoord(-1, -2), MapStorage.parseRegionFileName("r.-1.-2.stitchmap"))
        assertNull(MapStorage.parseRegionFileName("r.-1.-2.ottermap"))
    }

    companion object {
        fun sampleChunk(
            chunkX: Int,
            chunkZ: Int,
            timestamp: Long,
            blockId: String,
            height: Int,
            light: Int,
            color: Argb
        ): ChunkSnapshot = ChunkSnapshot.build(ChunkCoord(chunkX, chunkZ)) {
            this.timestamp = timestamp
            for (z in 0 until ChunkSnapshot.SIZE) {
                for (x in 0 until ChunkSnapshot.SIZE) {
                    setColumn(x, z, blockId, height, light, color)
                }
            }
            fillBiome("minecraft:plains")
            setBiome(2, 2, "minecraft:forest")
        }
    }
}

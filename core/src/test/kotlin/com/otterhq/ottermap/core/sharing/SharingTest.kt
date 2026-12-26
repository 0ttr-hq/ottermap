package com.otterhq.ottermap.core.sharing

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.storage.HistoryManager
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.StorageTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SharingTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun exportImportSupportsFullAndPartialRegionExports() {
        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("src"), history).use { src ->
            MapStorage(tempDir.resolve("dst"), history).use { dst ->
                src.saveChunk("s", DimensionId.OVERWORLD, StorageTest.sampleChunk(0, 0, 1000L, "minecraft:grass_block", 64, 0, Argb.TRANSPARENT))
                src.saveChunk("s", DimensionId.OVERWORLD, StorageTest.sampleChunk(40, 40, 1000L, "minecraft:sand", 65, 0, Argb.TRANSPARENT))

                val fullExport = tempDir.resolve("full.stitchmap-export")
                assertEquals(".stitchmap-export", ExportImport.EXTENSION)
                assertEquals(2, ExportImport.exportDimension(src, "s", DimensionId.OVERWORLD, fullExport))
                assertEquals(DimensionId.OVERWORLD, ExportImport.readExportDimension(fullExport))

                val partialExport = tempDir.resolve("partial.stitchmap-export")
                assertEquals(1, ExportImport.exportRegions(src, "s", DimensionId.OVERWORLD, 0, 0, 0, 0, partialExport))

                val partialRes = ExportImport.importFile(dst, "s", null, partialExport)
                assertEquals(1, partialRes.added)
                assertTrue(dst.getChunk("s", DimensionId.OVERWORLD, ChunkCoord(0, 0)) != null)
                assertFalse(dst.getChunk("s", DimensionId.OVERWORLD, ChunkCoord(40, 40)) != null)

                val fullRes = ExportImport.importFile(dst, "s", null, fullExport)
                assertEquals(1, fullRes.added)
                assertEquals(1, fullRes.skippedOlder)
            }
        }
    }

    @Test
    fun shareCodecFragmenterAndWireRoundTripWork() {
        val manifest = mapOf(
            ChunkCoord(0, 0) to 100L,
            ChunkCoord(-12, 34) to 99999L
        )
        val encodedManifest = ShareCodec.encodeManifest(manifest)
        val frames = Fragmenter.split(encodedManifest, frameSize = 8)
        val assembler = Fragmenter.ManifestAssembler(frames.size)
        frames.forEachIndexed { idx, data -> assembler.addFrame(idx, data) }
        assertTrue(assembler.isComplete)
        assertEquals(manifest, ShareCodec.decodeManifest(assembler.combine()))

        val chunk = StorageTest.sampleChunk(2, 3, 500L, "minecraft:stone", 64, 5, Argb.TRANSPARENT)
        val batchBytes = ShareCodec.encodeBatch(listOf(chunk.toCompressedBytes()))
        val decoded = ShareCodec.decodeBatch(batchBytes)
        assertEquals(1, decoded.size)
        assertTrue(chunk.contentEquals(decoded.single()))

        val wire = ShareMessage.ChunkBatch("Bob", DimensionId.THE_NETHER, 2, batchBytes).toWire()
        val roundTrip = ShareMessage.fromWire(wire) as ShareMessage.ChunkBatch
        assertEquals("Bob", roundTrip.peerName)
        assertEquals(DimensionId.THE_NETHER, roundTrip.dimension)
        assertEquals(2, roundTrip.sequence)
        assertArrayEquals(batchBytes, roundTrip.data)
    }
}

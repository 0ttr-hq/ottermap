package com.otterhq.ottermap.core.importer

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.storage.HistoryManager
import com.otterhq.ottermap.core.storage.MapStorage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class ImportersTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun parsesCommonRegionFileNames() {
        assertEquals(RegionCoord(1, -2), MapImporter.parseRegionCoords("1_-2.zip"))
        assertEquals(RegionCoord(-3, 4), MapImporter.parseRegionCoords("-3,4.png"))
        assertEquals(RegionCoord(0, 5), MapImporter.parseRegionCoords("r.0.5.stitchmap"))
    }

    @Test
    fun journeyMapImporterUsesDayLayerAndBiomeMetadata() {
        val jmRoot = tempDir.resolve("journeymap/data/mp/myserver/DIM0/day").createDirectories()
        val nightDir = tempDir.resolve("journeymap/data/mp/myserver/DIM0/night").createDirectories()
        writeSamplePng(jmRoot.resolve("0,0.png"), 0xFF3388CC.toInt())
        jmRoot.resolve("0,0.json").writeText("""{"biome":"minecraft:ocean"}""")
        writeSamplePng(nightDir.resolve("1,0.png"), 0xFF000000.toInt())

        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("store-jm"), history).use { storage ->
            val result = JourneyMapImporter.importAsync(
                tempDir.resolve("journeymap/data"),
                storage,
                "fallback",
                DimensionId.OVERWORLD
            ).get() as ImportResult.Success
            assertEquals(1, result.filesScanned)
            assertEquals(1, result.chunksImported)
            val chunk = storage.getChunk("myserver", DimensionId.OVERWORLD, ChunkCoord(0, 0))
            assertNotNull(chunk)
            assertEquals("minecraft:ocean", chunk?.biomeId(0, 0))
        }
    }

    @Test
    fun xaerosImporterDecodesBinaryRegionFormat() {
        val dir = tempDir.resolve("XaeroWorldMap/srv/overworld").createDirectories()
        val zipPath = dir.resolve("0_0.zip")
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeShort(0x00FF) // prelude
            out.writeInt(1) // version
            out.writeByte(0x00) // ChunksChunk (0, 0)
            for (tile in 0 until 16) {
                if (tile == 0) {
                    for (p in 0 until 256) {
                        val height = 70
                        val light = 12
                        val pixelParams = (height shl 12) or (light shl 8)
                        out.writeInt(pixelParams)
                    }
                } else {
                    out.writeInt(-1)
                }
            }
        }
        ZipOutputStream(zipPath.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("region.xaero"))
            zip.write(baos.toByteArray())
            zip.closeEntry()
        }

        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("store-xaero"), history).use { storage ->
            val result = XaerosImporter.importAsync(
                tempDir.resolve("XaeroWorldMap"),
                storage,
                "fallback",
                DimensionId.OVERWORLD
            ).get() as ImportResult.Success
            assertEquals(1, result.chunksImported)
            val chunk = storage.getChunk("srv", DimensionId.OVERWORLD, ChunkCoord(0, 0))
            assertEquals(70, chunk?.height(0, 0))
            assertEquals(12, chunk?.blockLight(0, 0))
        }
    }

    @Test
    fun civModernReturnsUnsupportedWithoutNativeLibraries() {
        val dbDir = tempDir.resolve("civmodern/server1").createDirectories()
        dbDir.resolve("map.sqlite").writeBytes(byteArrayOf(0))

        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("store-civ"), history).use { storage ->
            val result = CivModernImporter.importAsync(
                tempDir.resolve("civmodern"),
                storage,
                "fallback",
                DimensionId.OVERWORLD
            ).get()
            assertTrue(result is ImportResult.Unsupported)
            assertTrue(result.summary.contains("slim Stitchmap jars"))
        }
    }

    private fun writeSamplePng(path: Path, argb: Int) {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 16) for (x in 0 until 16) img.setRGB(x, y, argb)
        ImageIO.write(img, "png", path.toFile())
    }
}

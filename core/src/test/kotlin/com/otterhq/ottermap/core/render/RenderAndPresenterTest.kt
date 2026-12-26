package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import com.otterhq.ottermap.core.platform.RenderBridge
import com.otterhq.ottermap.core.radar.ContactKind
import com.otterhq.ottermap.core.radar.RadarContact
import com.otterhq.ottermap.core.storage.HistoryManager
import com.otterhq.ottermap.core.storage.MapStorage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class RenderAndPresenterTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun tileRendererProducesNonZeroVarianceAndSlopeShading() {
        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("map"), history).use { storage ->
            val chunk = ChunkSnapshot.build(ChunkCoord(0, 0)) {
                for (z in 0 until ChunkSnapshot.SIZE) {
                    for (x in 0 until ChunkSnapshot.SIZE) {
                        val block = if ((x + z) % 2 == 0) "minecraft:grass_block" else "minecraft:water"
                        setColumn(x, z, block, 64 + z, 12)
                    }
                }
            }
            storage.saveChunk("srv", DimensionId.OVERWORLD, chunk)

            val renderer = TileRenderer(storage)
            try {
                val pixels = renderer.renderTilePixels(TileKey("srv", DimensionId.OVERWORLD, 0, 0, surfaceMode = true))
                assertEquals(TileRenderer.TILE_PIXELS * TileRenderer.TILE_PIXELS, pixels.size)
                val distinct = pixels.take(TileRenderer.TILE_PIXELS).toSet()
                assertTrue(distinct.size > 1)
                assertNotEquals(pixels[0], pixels[TileRenderer.TILE_PIXELS + 1])
            } finally {
                renderer.shutdown()
            }
        }
    }

    @Test
    fun tileCacheRendersUploadsAndInvalidates() {
        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        val uploadedHandles = ArrayList<TextureHandle>()
        val bridge = object : RenderBridge {
            override fun uploadTexture(handle: TextureHandle, width: Int, height: Int, argbPixels: IntArray) {
                uploadedHandles.add(handle)
            }

            override fun destroyTexture(handle: TextureHandle) {}
        }

        MapStorage(tempDir.resolve("cache-map"), history).use { storage ->
            storage.saveChunk(
                "srv",
                DimensionId.OVERWORLD,
                ChunkSnapshot.build(ChunkCoord(0, 0)) {
                    for (z in 0 until 16) for (x in 0 until 16) setColumn(x, z, "minecraft:stone", 64, 8, Argb(0xFF7D7D7D.toInt()))
                }
            )
            val cache = TileCache(TileRenderer(storage)) { OtterMapConfig() }
            try {
                cache.getTilePixels("srv", DimensionId.OVERWORLD, 0, 0, surfaceMode = true)
                val deadline = System.currentTimeMillis() + 5000L
                while (cache.getTilePixels("srv", DimensionId.OVERWORLD, 0, 0, surfaceMode = true) == null &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(20)
                }
                assertNotNull(cache.getTilePixels("srv", DimensionId.OVERWORLD, 0, 0, surfaceMode = true))
                cache.processPendingGpuOps(bridge, 4)
                assertEquals(1, uploadedHandles.size)
                assertNotNull(cache.getTileTexture("srv", DimensionId.OVERWORLD, 0, 0, surfaceMode = true))
            } finally {
                cache.shutdown()
            }
        }
    }

    @Test
    fun minimapAndFullscreenPresentersEmitDrawCommandsAndZoomTowardCursor() {
        val history = HistoryManager(enabled = false, maxEntriesPerChunk = 10, maxAgeDays = 30)
        MapStorage(tempDir.resolve("presenter"), history).use { storage ->
            val cache = TileCache(TileRenderer(storage)) { OtterMapConfig() }
            try {
                val minimap = MinimapPresenter()
                val cfg = OtterMapConfig()
                val pixels = minimap.buildMinimapPixels(
                    cache, "srv", DimensionId.OVERWORLD, 0.0, 0.0, 1.0, 64, circular = true, surfaceMode = true
                )
                assertEquals(64 * 64, pixels.size)
                assertEquals(0, pixels[0]) // Outside circle corner is transparent.

                val cmds = minimap.buildDrawCommands(
                    config = cfg,
                    textureHandle = TextureHandle(1L),
                    screenWidth = 854,
                    screenHeight = 480,
                    playerX = 10.0,
                    playerY = 64,
                    playerZ = -5.0,
                    playerYaw = 90f,
                    waypoints = listOf(Waypoint.create("Home", 12, 64, -4, DimensionId.OVERWORLD)),
                    contacts = listOf(RadarContact(1, ContactKind.PLAYER, "Alex", 14.0, 64.0, -3.0, 20f, 20f, 10))
                )
                assertTrue(cmds.any { it is DrawCmd.DrawTexture })
                assertTrue(cmds.any { it is DrawCmd.DrawPlayerArrow })
                assertTrue(cmds.any { it is DrawCmd.DrawText && it.text == "Alex" })

                val fs = FullscreenMapPresenter()
                fs.centerOn(100.0, -200.0, DimensionId.OVERWORLD)
                fs.zoomAt(mouseX = 400.0, mouseY = 240.0, width = 800, height = 480, scrollAmount = 1.0)
                assertTrue(fs.zoom > 1.0)
                assertTrue(fs.jumpToCoordinates("12, 64, -34"))
                assertEquals(12.0, fs.centerX)
                assertEquals(-34.0, fs.centerZ)
            } finally {
                cache.shutdown()
            }
        }
    }
}

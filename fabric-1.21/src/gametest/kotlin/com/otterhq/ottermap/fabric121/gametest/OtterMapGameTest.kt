package com.otterhq.ottermap.fabric121.gametest

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import com.otterhq.ottermap.core.render.TileKey
import com.otterhq.ottermap.core.render.TileRenderer
import com.otterhq.ottermap.fabric121.OtterMapClient
import com.otterhq.ottermap.fabric121.render.FullscreenMapScreen
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions
import net.fabricmc.loader.api.FabricLoader

class OtterMapGameTest : FabricClientGameTest {
    override fun runTest(context: ClientGameTestContext) {
        val loader = FabricLoader.getInstance()
        check(loader.isModLoaded("stitchmap")) { "stitchmap mod must be loaded" }
        check(loader.isModLoaded("fabric-language-kotlin")) { "fabric-language-kotlin must be loaded" }

        context.worldBuilder().create().use { world ->
            listOf(
                "time set 6000",
                "weather clear",
                "fill -6 -60 -6 6 -60 6 water",
                "fill 8 -60 -6 14 -60 6 red_concrete",
                "fill -14 -60 -6 -8 -60 6 yellow_concrete",
                "tp @a 0.5 -59 0.5 0 15"
            ).forEach(world.server::runCommand)

            context.waitFor({ _ -> OtterMapClient.backend.stats().capturedChunks > 0L }, 600)
            context.waitTicks(40)

            val (tileX, tileZ, dim) = context.computeOnClient<Triple<Int, Int, DimensionId>, RuntimeException> { mc ->
                val player = checkNotNull(mc.player) { "Player must exist in world" }
                val level = checkNotNull(mc.level) { "Level must exist in world" }
                Triple(
                    Math.floorDiv(player.chunkPosition().x, TileRenderer.TILE_CHUNKS),
                    Math.floorDiv(player.chunkPosition().z, TileRenderer.TILE_CHUNKS),
                    DimensionId.normalize(level.dimension().location().toString())
                )
            }

            val pixels = OtterMapClient.backend.tileRenderer.renderTilePixels(
                TileKey(OtterMapClient.activeServerId, dim, tileX, tileZ, true)
            )
            val distinctColors = pixels.asSequence().filter { (it ushr 24) > 0 }.toSet()
            check(distinctColors.size > 1) { "Rendered tile must contain non-zero color variance (got ${distinctColors.size})" }

            context.takeScreenshot(TestScreenshotOptions.of("stitchmap-1.21-minimap").disableCounterPrefix())

            context.runOnClient<RuntimeException> { mc -> mc.setScreen(FullscreenMapScreen()) }
            context.waitTicks(10)
            context.takeScreenshot(TestScreenshotOptions.of("stitchmap-1.21-fullscreen").disableCounterPrefix())
            context.runOnClient<RuntimeException> { mc -> mc.setScreen(null) }

            val serverId = OtterMapClient.activeServerId
            val wp = Waypoint.create("LegacyBase", 12, 64, -24, dim)
            OtterMapClient.backend.waypointManager.addWaypoint(serverId, wp)
            OtterMapClient.backend.waypointManager.clearServerCache(serverId)
            val reloaded = OtterMapClient.backend.waypointManager.getWaypoint(serverId, dim, "LegacyBase")
            check(reloaded != null && reloaded.x == 12 && reloaded.z == -24) {
                "Waypoint must persist across cache clear"
            }
            OtterMapClient.backend.waypointManager.removeWaypoint(serverId, dim, "LegacyBase")
        }
    }
}

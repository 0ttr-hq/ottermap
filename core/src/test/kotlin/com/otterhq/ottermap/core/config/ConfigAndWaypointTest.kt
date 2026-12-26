package com.otterhq.ottermap.core.config

import com.otterhq.ottermap.core.command.CommandModel
import com.otterhq.ottermap.core.command.RegionBox
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import com.otterhq.ottermap.core.render.StitchmapPalette
import com.otterhq.ottermap.core.waypoint.WaypointManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ConfigAndWaypointTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun configPersistsValidatesAndCycles() {
        val cfgPath = tempDir.resolve("stitchmap.json")
        val store = ConfigStore(cfgPath)
        val loaded = store.load()
        assertEquals(128, loaded.minimap.size)
        assertEquals("circle", loaded.minimap.shape)
        assertEquals("top-right", loaded.minimap.position)
        assertEquals(64, loaded.radar.range)
        assertEquals(1000L, loaded.capture.interval)

        val updated = store.updateAndSave { cfg ->
            cfg.copy(
                minimap = cfg.minimap.copy(size = 9999, shape = "triangle", zoom = 3.2),
                radar = cfg.radar.copy(range = 512)
            )
        }
        assertEquals(320, updated.minimap.size)
        assertEquals(256, updated.radar.range)
        assertEquals("circle", updated.minimap.shape)
        assertEquals(4.0, updated.minimap.zoom)

        val reloaded = ConfigStore(cfgPath).load()
        assertEquals(320, reloaded.minimap.size)
        assertEquals("square", reloaded.cycleShape().minimap.shape)
        assertEquals("top-left", reloaded.cyclePosition().minimap.position)
        assertEquals(2.0, reloaded.zoomOut().minimap.zoom)
    }

    @Test
    fun waypointsPersistAndRemoveAcrossDimensions() {
        val root = tempDir.resolve("wp-root")
        val wpm = WaypointManager(root)
        wpm.addWaypoint("srv", Waypoint.create("Base", 120, 64, -340, DimensionId.OVERWORLD))
        wpm.addWaypoint("srv", Waypoint.create("Hub", 15, 120, -42, DimensionId.THE_NETHER))

        val reloaded = WaypointManager(root)
        assertEquals(1, reloaded.listWaypoints("srv", DimensionId.OVERWORLD).size)
        val hub = reloaded.getWaypoint("srv", DimensionId.THE_NETHER, "Hub")
        assertNotNull(hub)
        assertTrue(hub!!.color in StitchmapPalette.WAYPOINTS)
        assertTrue(reloaded.removeWaypoint("srv", DimensionId.OVERWORLD, "Base"))
        assertTrue(reloaded.listWaypoints("srv", DimensionId.OVERWORLD).isEmpty())
    }

    @Test
    fun commandModelParsesRegionBoundsAndUsesStitchmapBranding() {
        assertEquals(RegionBox(1, -2, 1, -2), CommandModel.parseRegionBounds("1,-2"))
        assertEquals(RegionBox(-1, -1, 2, 3), CommandModel.parseRegionBounds("-1,-1:2,3"))
        assertNull(CommandModel.parseRegionBounds("bad"))
        assertNull(CommandModel.parseRegionBounds("1,2:3"))

        val help = CommandModel.helpLines()
        assertTrue(help.first().contains("Stitchmap Commands"))
        assertTrue(help.any { it.contains("/stitchmap config") })
        assertTrue(help.any { it.contains(".stitchmap-export") })
        assertTrue(help.none { it.contains("ottermap", ignoreCase = true) })

        val exportPath = CommandModel.resolveExportPath(tempDir, "srv", DimensionId.OVERWORLD, null, 42L)
        assertEquals(tempDir.resolve("stitchmap").resolve("exports"), exportPath.parent)
        assertTrue(exportPath.fileName.toString().endsWith(".stitchmap-export"))
    }
}

package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure Kotlin state and command generator for the interactive fullscreen map screen.
 */
class FullscreenMapPresenter(
    initialDimension: DimensionId = DimensionId.OVERWORLD
) {
    var activeDimension: DimensionId = initialDimension
    var centerX: Double = 0.0
    var centerZ: Double = 0.0
    var zoom: Double = 1.0
        private set
    var dragging: Boolean = false
    private var initializedPos = false

    fun initializePositionIfUnset(playerX: Double, playerZ: Double, dimension: DimensionId) {
        if (!initializedPos) {
            centerX = playerX
            centerZ = playerZ
            activeDimension = dimension
            initializedPos = true
        }
    }

    fun centerOn(playerX: Double, playerZ: Double, dimension: DimensionId) {
        centerX = playerX
        centerZ = playerZ
        activeDimension = dimension
        initializedPos = true
    }

    fun panByScreenDelta(deltaX: Double, deltaY: Double) {
        centerX -= deltaX / zoom
        centerZ -= deltaY / zoom
    }

    fun zoomAt(mouseX: Double, mouseY: Double, width: Int, height: Int, scrollAmount: Double) {
        if (scrollAmount == 0.0) return
        val (screenCenterX, screenCenterY) = viewportCenter(width, height)
        val beforeX = centerX + (mouseX - screenCenterX) / zoom
        val beforeZ = centerZ + (mouseY - screenCenterY) / zoom
        val factor = if (scrollAmount > 0) 1.25 else 0.8
        zoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        centerX = beforeX - (mouseX - screenCenterX) / zoom
        centerZ = beforeZ - (mouseY - screenCenterY) / zoom
    }

    fun isInsideViewport(mouseY: Double, height: Int): Boolean =
        mouseY > TOP_BAR_HEIGHT && mouseY < height - BOTTOM_BAR_HEIGHT

    fun jumpToCoordinates(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        val parts = trimmed.replace(',', ' ').trim().split(WHITESPACE)
        if (parts.size < 2) return false
        val targetX = parts[0].toDoubleOrNull() ?: return false
        val targetZ = parts[if (parts.size == 2) 1 else 2].toDoubleOrNull() ?: return false
        centerX = targetX
        centerZ = targetZ
        initializedPos = true
        return true
    }

    fun buildDrawCommands(
        tileCache: TileCache,
        serverId: String,
        surfaceMode: Boolean,
        width: Int,
        height: Int,
        mouseX: Int,
        mouseY: Int,
        waypoints: List<Waypoint>,
        playerX: Double?,
        playerZ: Double?,
        playerYaw: Float,
        playerDimension: DimensionId?,
        rightHintWidth: Int
    ): List<DrawCmd> = buildList {
        val viewTop = TOP_BAR_HEIGHT
        val viewBottom = height - BOTTOM_BAR_HEIGHT
        val viewHeight = (viewBottom - viewTop).coerceAtLeast(1)
        val (screenCenterX, screenCenterY) = viewportCenter(width, height)
        val tilePixels = TileRenderer.TILE_PIXELS

        add(DrawCmd.FillRect(0, viewTop, width, viewBottom, MAP_BG))
        add(DrawCmd.PushClip(0, viewTop, width, viewBottom))

        val halfWorldW = (width / 2.0) / zoom
        val halfWorldH = (viewHeight / 2.0) / zoom
        val minTileX = Math.floorDiv(floor(centerX - halfWorldW).toInt(), tilePixels)
        val maxTileX = Math.floorDiv(ceil(centerX + halfWorldW).toInt(), tilePixels)
        val minTileZ = Math.floorDiv(floor(centerZ - halfWorldH).toInt(), tilePixels)
        val maxTileZ = Math.floorDiv(ceil(centerZ + halfWorldH).toInt(), tilePixels)

        add(DrawCmd.PushTransform(screenCenterX, screenCenterY, 1.0f))
        add(DrawCmd.PushTransform(0.0, 0.0, zoom.toFloat()))
        add(DrawCmd.PushTransform(-centerX, -centerZ, 1.0f))

        for (tz in minTileZ..maxTileZ) {
            for (tx in minTileX..maxTileX) {
                val worldX = tx * tilePixels
                val worldZ = tz * tilePixels
                val handle = tileCache.getTileTexture(serverId, activeDimension, tx, tz, surfaceMode)
                if (handle != null) {
                    add(DrawCmd.DrawTexture(handle, worldX, worldZ, tilePixels, tilePixels))
                } else {
                    add(DrawCmd.DrawBorder(worldX, worldZ, tilePixels, tilePixels, TILE_PLACEHOLDER))
                }
            }
        }

        add(DrawCmd.PopTransform)
        add(DrawCmd.PopTransform)
        add(DrawCmd.PopTransform)

        for (wp in waypoints) {
            if (!wp.visible) continue
            val sx = (screenCenterX + (wp.x + 0.5 - centerX) * zoom).roundToInt()
            val sy = (screenCenterY + (wp.z + 0.5 - centerZ) * zoom).roundToInt()
            if (sx < -32 || sx > width + 32 || sy < viewTop - 16 || sy > viewBottom + 16) continue
            MinimapPresenter.addDiamond(this, sx, sy, Argb(wp.color).opaque(), OUTLINE_COLOR)
            add(DrawCmd.DrawText(wp.name, sx + 5, sy - 4, STATUS_COLOR))
        }

        if (playerX != null && playerZ != null && playerDimension == activeDimension) {
            val sx = (screenCenterX + (playerX - centerX) * zoom).roundToInt()
            val sy = (screenCenterY + (playerZ - centerZ) * zoom).roundToInt()
            add(DrawCmd.DrawPlayerArrow(sx, sy, playerYaw, large = true))
        }

        add(DrawCmd.PopClip)

        add(DrawCmd.FillRect(0, 0, width, TOP_BAR_HEIGHT, BAR_BG))
        add(DrawCmd.FillRect(0, TOP_BAR_HEIGHT - 1, width, TOP_BAR_HEIGHT, BAR_BORDER))
        addRunningStitch(this, 0, width, TOP_BAR_HEIGHT - 1)
        add(DrawCmd.FillRect(0, viewBottom, width, height, BAR_BG))
        add(DrawCmd.FillRect(0, viewBottom, width, viewBottom + 1, BAR_BORDER))
        addRunningStitch(this, 0, width, viewBottom)

        val cursorWorldX = floor(centerX + (mouseX - screenCenterX) / zoom).toInt()
        val cursorWorldZ = floor(centerZ + (mouseY - screenCenterY) / zoom).toInt()
        val leftInfo = String.format(
            Locale.ROOT,
            "Cursor: %d, %d | %s | %.2fx",
            cursorWorldX, cursorWorldZ, activeDimension.value, zoom
        )
        add(DrawCmd.DrawText(leftInfo, 8, viewBottom + 6, STATUS_COLOR))
        if (width >= rightHintWidth + 280) {
            add(DrawCmd.DrawText(RIGHT_HINT, width - rightHintWidth - 8, viewBottom + 6, HINT_COLOR))
        }
    }

    private fun addRunningStitch(out: MutableList<DrawCmd>, startX: Int, endX: Int, y: Int) {
        var x = startX
        while (x < endX) {
            val dashEnd = minOf(x + 3, endX)
            out.add(DrawCmd.FillRect(x, y, dashEnd, y + 1, THREAD_COLOR))
            x += 5
        }
    }

    private fun viewportCenter(width: Int, height: Int): Pair<Double, Double> {
        val viewHeight = (height - BOTTOM_BAR_HEIGHT - TOP_BAR_HEIGHT).coerceAtLeast(1)
        return (width / 2.0) to (TOP_BAR_HEIGHT + viewHeight / 2.0)
    }

    companion object {
        const val TOP_BAR_HEIGHT = 28
        const val BOTTOM_BAR_HEIGHT = 20
        const val MIN_ZOOM = 0.125
        const val MAX_ZOOM = 8.0
        const val RIGHT_HINT = "Drag to pan • Scroll to zoom • M/ESC close"
        private val WHITESPACE = Regex("\\s+")
        private val MAP_BG = Argb(StitchmapPalette.UNEXPLORED).opaque()
        private val TILE_PLACEHOLDER = Argb(StitchmapPalette.GRID)
        private val BAR_BG = Argb(StitchmapPalette.FRAME)
        private val BAR_BORDER = Argb(StitchmapPalette.PANEL)
        private val THREAD_COLOR = Argb(StitchmapPalette.THREAD)
        private val OUTLINE_COLOR = Argb(StitchmapPalette.OUTLINE)
        private val STATUS_COLOR = Argb(StitchmapPalette.TEXT)
        private val HINT_COLOR = Argb(StitchmapPalette.TEXT_DIM)
    }
}

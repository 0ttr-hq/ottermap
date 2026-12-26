package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import com.otterhq.ottermap.core.radar.ContactKind
import com.otterhq.ottermap.core.radar.RadarContact
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure Kotlin presenter generating minimap pixel buffers and platform-independent [DrawCmd] lists.
 */
class MinimapPresenter {
    private var lastPlayerX = Double.NaN
    private var lastPlayerZ = Double.NaN
    private var lastZoom = -1.0
    private var lastShape = ""
    private var lastDim: DimensionId? = null
    private var lastServer = ""
    private var lastSurfaceMode = true
    private var lastSize = -1
    private var lastCacheVersion = -1L
    private var lastRebuildMs = 0L

    fun shouldRebuild(
        serverId: String,
        dimension: DimensionId,
        playerX: Double,
        playerZ: Double,
        zoom: Double,
        size: Int,
        circular: Boolean,
        surfaceMode: Boolean,
        cacheVersion: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val shape = if (circular) "circle" else "square"
        if (cacheVersion != lastCacheVersion ||
            serverId != lastServer ||
            dimension != lastDim ||
            shape != lastShape ||
            zoom.compareTo(lastZoom) != 0 ||
            surfaceMode != lastSurfaceMode ||
            size != lastSize ||
            lastPlayerX.isNaN()
        ) {
            return true
        }
        if (nowMs - lastRebuildMs < MAX_REBUILD_INTERVAL_MS) return false
        val dx = playerX - lastPlayerX
        val dz = playerZ - lastPlayerZ
        return dx * dx + dz * dz >= 0.25
    }

    fun buildMinimapPixels(
        tileCache: TileCache,
        serverId: String,
        dimension: DimensionId,
        playerX: Double,
        playerZ: Double,
        zoom: Double,
        size: Int,
        circular: Boolean,
        surfaceMode: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): IntArray {
        val pixels = IntArray(size * size)
        val center = (size - 1) / 2.0
        val radius = size / 2.0
        val tilePixels = TileRenderer.TILE_PIXELS

        for (py in 0 until size) {
            val dy = py - center
            val worldZ = floor(playerZ + dy / zoom).toInt()
            val tileZ = Math.floorDiv(worldZ, tilePixels)
            val localTileZ = Math.floorMod(worldZ, tilePixels)

            for (px in 0 until size) {
                val dx = px - center
                val outIdx = py * size + px
                if (circular) {
                    val dist = hypot(dx, dy)
                    if (dist > radius) {
                        pixels[outIdx] = 0
                        continue
                    }
                    if (dist >= radius - 1.0) {
                        pixels[outIdx] = FRAME_COLOR.value
                        continue
                    }
                    if (dist >= radius - 2.0) {
                        val arcPx = floor((atan2(dy, dx) + PI) * (radius - 1.5)).toInt()
                        pixels[outIdx] = if (Math.floorMod(arcPx, 5) < 3) THREAD_COLOR.value else PANEL_COLOR.value
                        continue
                    }
                    if (dist >= radius - 3.0) {
                        pixels[outIdx] = FRAME_COLOR.value
                        continue
                    }
                } else {
                    if (px == 0 || py == 0 || px == size - 1 || py == size - 1) {
                        pixels[outIdx] = FRAME_COLOR.value
                        continue
                    }
                    if (px == 1 || py == 1 || px == size - 2 || py == size - 2) {
                        val span = (size - 3).coerceAtLeast(1)
                        val perimeterPos = when {
                            py == 1 -> px - 1
                            px == size - 2 -> span + (py - 1)
                            py == size - 2 -> 2 * span + ((size - 2) - px)
                            else -> 3 * span + ((size - 2) - py)
                        }
                        pixels[outIdx] = if (perimeterPos % 5 < 3) THREAD_COLOR.value else PANEL_COLOR.value
                        continue
                    }
                    if (px == 2 || py == 2 || px == size - 3 || py == size - 3) {
                        pixels[outIdx] = FRAME_COLOR.value
                        continue
                    }
                }

                val worldX = floor(playerX + dx / zoom).toInt()
                val tileX = Math.floorDiv(worldX, tilePixels)
                val localTileX = Math.floorMod(worldX, tilePixels)

                val tilePixelsArr = tileCache.getTilePixels(serverId, dimension, tileX, tileZ, surfaceMode)
                var argb = tilePixelsArr?.get(localTileZ * tilePixels + localTileX) ?: 0
                if ((argb and 0xFF00_0000.toInt()) == 0) {
                    val gridLine = Math.floorMod(worldX, 16) == 0 || Math.floorMod(worldZ, 16) == 0
                    argb = if (gridLine) GRID_COLOR.value else UNEXPLORED_COLOR.value
                }
                pixels[outIdx] = argb
            }
        }

        lastPlayerX = playerX
        lastPlayerZ = playerZ
        lastZoom = zoom
        lastShape = if (circular) "circle" else "square"
        lastDim = dimension
        lastServer = serverId
        lastSurfaceMode = surfaceMode
        lastSize = size
        lastCacheVersion = tileCache.version
        lastRebuildMs = nowMs
        return pixels
    }

    fun buildDrawCommands(
        config: OtterMapConfig,
        textureHandle: TextureHandle,
        screenWidth: Int,
        screenHeight: Int,
        playerX: Double,
        playerY: Int,
        playerZ: Double,
        playerYaw: Float,
        waypoints: List<Waypoint>,
        contacts: List<RadarContact>
    ): List<DrawCmd> = buildList {
        val size = config.minimap.size
        val circular = config.minimap.shape.equals("circle", ignoreCase = true)
        val zoom = config.minimap.zoom
        val surfaceMode = config.rendering.surfaceMode
        val (mapX, mapY) = computeOrigin(screenWidth, screenHeight, size, config.minimap.position)
        val centerX = mapX + size / 2
        val centerY = mapY + size / 2
        val centerXd = mapX + size / 2.0
        val centerYd = mapY + size / 2.0
        val maxOffset = size / 2.0 - 4.0

        add(DrawCmd.DrawTexture(textureHandle, mapX, mapY, size, size))

        for (wp in waypoints) {
            if (!wp.visible) continue
            var dx = (wp.x + 0.5 - playerX) * zoom
            var dy = (wp.z + 0.5 - playerZ) * zoom
            if (circular) {
                val dist = hypot(dx, dy)
                if (dist > maxOffset) {
                    val scale = maxOffset / dist
                    dx *= scale
                    dy *= scale
                }
            } else {
                dx = dx.coerceIn(-maxOffset, maxOffset)
                dy = dy.coerceIn(-maxOffset, maxOffset)
            }
            val sx = (centerXd + dx).roundToInt()
            val sy = (centerYd + dy).roundToInt()
            addDiamond(this, sx, sy, Argb(wp.color).opaque(), OUTLINE_COLOR)
        }

        if (config.radar.enabled && contacts.isNotEmpty()) {
            addRadarCommands(this, contacts, config.radar, playerX, playerZ, zoom, centerXd, centerYd, maxOffset, circular)
        }

        add(DrawCmd.DrawPlayerArrow(centerX, centerY, playerYaw, large = false))

        add(DrawCmd.FillRect(centerX - 4, mapY - 4, centerX + 5, mapY + 5, FRAME_COLOR))
        add(DrawCmd.FillRect(centerX - 3, mapY - 3, centerX + 4, mapY + 4, PANEL_COLOR))
        add(DrawCmd.DrawText("N", centerX, mapY - 3, THREAD_COLOR, centered = true))

        val playerBlockX = floor(playerX).toInt()
        val playerBlockZ = floor(playerZ).toInt()
        val coordsText = String.format(Locale.ROOT, "%d, %d, %d", playerBlockX, playerY, playerBlockZ)
        val infoText = String.format(Locale.ROOT, "%.1fx • %s", zoom, if (surfaceMode) "Surface" else "Cave")
        val bottomAnchored = config.minimap.position.startsWith("bottom")
        val textY1 = if (bottomAnchored) mapY - 22 else mapY + size + 4
        add(DrawCmd.DrawText(coordsText, centerX, textY1, COORDS_COLOR, centered = true))
        add(DrawCmd.DrawText(infoText, centerX, textY1 + 10, INFO_COLOR, centered = true))
    }

    fun invalidate() {
        lastPlayerX = Double.NaN
    }

    private fun addRadarCommands(
        out: MutableList<DrawCmd>,
        contacts: List<RadarContact>,
        radarConfig: OtterMapConfig.RadarConfig,
        playerX: Double,
        playerZ: Double,
        zoom: Double,
        centerX: Double,
        centerY: Double,
        rimRadius: Double,
        circular: Boolean
    ) {
        for (contact in contacts) {
            val rawDx = (contact.x - playerX) * zoom
            val rawDy = (contact.z - playerZ) * zoom
            val outside: Boolean
            var drawDx = rawDx
            var drawDy = rawDy

            if (circular) {
                val dist = hypot(rawDx, rawDy)
                outside = dist > rimRadius
                if (outside && dist > 0.0) {
                    val scale = rimRadius / dist
                    drawDx = rawDx * scale
                    drawDy = rawDy * scale
                }
            } else {
                val maxAbs = maxOf(abs(rawDx), abs(rawDy))
                outside = maxAbs > rimRadius
                if (outside && maxAbs > 0.0) {
                    val scale = rimRadius / maxAbs
                    drawDx = rawDx * scale
                    drawDy = rawDy * scale
                }
            }

            val sx = (centerX + drawDx).roundToInt()
            val sy = (centerY + drawDy).roundToInt()
            val color = contact.kind.color

            if (outside) {
                val ring = if (contact.isArmoredPlayer && radarConfig.highlightArmoredPlayers) ARMOR_RING else OUTLINE_COLOR
                out.add(DrawCmd.FillRect(sx - 2, sy - 2, sx + 2, sy + 2, ring))
                out.add(DrawCmd.FillRect(sx - 1, sy - 1, sx + 1, sy + 1, color))
                continue
            }

            when (contact.kind) {
                ContactKind.PLAYER -> {
                    val ring = if (contact.isArmoredPlayer && radarConfig.highlightArmoredPlayers) ARMOR_RING else OUTLINE_COLOR
                    out.add(DrawCmd.FillRect(sx - 2, sy - 2, sx + 2, sy + 2, ring))
                    out.add(DrawCmd.FillRect(sx - 1, sy - 1, sx + 1, sy + 1, color))
                    if (radarConfig.showHealthBars && contact.maxHealth > 0.0f) {
                        addHealthBar(out, sx, sy + 3, contact.health, contact.maxHealth)
                    }
                    if (contact.label.isNotEmpty()) {
                        out.add(DrawCmd.DrawText(contact.label, sx + 4, sy - 3, COORDS_COLOR, scale = 0.7f))
                    }
                }
                ContactKind.HOSTILE -> {
                    out.add(DrawCmd.FillRect(sx - 2, sy - 2, sx + 2, sy + 2, OUTLINE_COLOR))
                    out.add(DrawCmd.FillRect(sx - 1, sy - 1, sx + 1, sy + 1, color))
                    if (radarConfig.showHealthBars && contact.maxHealth > 0.0f && contact.health < contact.maxHealth) {
                        addHealthBar(out, sx, sy + 3, contact.health, contact.maxHealth)
                    }
                }
                ContactKind.ITEM, ContactKind.PASSIVE, ContactKind.MISC -> {
                    out.add(DrawCmd.FillRect(sx - 2, sy - 2, sx + 2, sy + 2, OUTLINE_COLOR))
                    out.add(DrawCmd.FillRect(sx - 1, sy - 1, sx + 1, sy + 1, color))
                }
            }
        }
    }

    private fun addHealthBar(out: MutableList<DrawCmd>, centerX: Int, y: Int, health: Float, maxHealth: Float) {
        val barW = 10
        val x1 = centerX - barW / 2
        val ratio = (health / maxHealth).coerceIn(0.0f, 1.0f)
        val fillW = (barW * ratio).roundToInt()
        val barColor = when {
            ratio > 0.5f -> HEALTH_HIGH
            ratio > 0.25f -> HEALTH_MID
            else -> HEALTH_LOW
        }
        out.add(DrawCmd.FillRect(x1 - 1, y - 1, x1 + barW + 1, y + 2, HEALTH_BG))
        if (fillW > 0) {
            out.add(DrawCmd.FillRect(x1, y, x1 + fillW, y + 1, barColor))
        }
    }

    companion object {
        private const val MARGIN = 8
        private const val MAX_REBUILD_INTERVAL_MS = 50L
        private val UNEXPLORED_COLOR = Argb(StitchmapPalette.UNEXPLORED)
        private val GRID_COLOR = Argb(StitchmapPalette.GRID)
        private val FRAME_COLOR = Argb(StitchmapPalette.FRAME)
        private val PANEL_COLOR = Argb(StitchmapPalette.PANEL)
        private val THREAD_COLOR = Argb(StitchmapPalette.THREAD)
        private val OUTLINE_COLOR = Argb(StitchmapPalette.OUTLINE)
        private val COORDS_COLOR = Argb(StitchmapPalette.TEXT)
        private val INFO_COLOR = Argb(StitchmapPalette.TEXT_DIM)
        private val ARMOR_RING = Argb(StitchmapPalette.RADAR_ARMORED)
        private val HEALTH_BG = Argb(StitchmapPalette.OUTLINE)
        private val HEALTH_HIGH = Argb(StitchmapPalette.RADAR_PASSIVE)
        private val HEALTH_MID = Argb(StitchmapPalette.RADAR_ITEM)
        private val HEALTH_LOW = Argb(StitchmapPalette.RADAR_HOSTILE)

        internal fun addDiamond(
            out: MutableList<DrawCmd>,
            cx: Int,
            cy: Int,
            fillColor: Argb,
            outlineColor: Argb
        ) {
            for (dy in -3..3) {
                val half = 3 - abs(dy)
                out.add(DrawCmd.FillRect(cx - half, cy + dy, cx + half + 1, cy + dy + 1, outlineColor))
            }
            for (dy in -2..2) {
                val half = 2 - abs(dy)
                out.add(DrawCmd.FillRect(cx - half, cy + dy, cx + half + 1, cy + dy + 1, fillColor))
            }
        }

        fun computeOrigin(screenWidth: Int, screenHeight: Int, size: Int, position: String): Pair<Int, Int> =
            when (position) {
                "top-left" -> MARGIN to (MARGIN + 4)
                "bottom-left" -> MARGIN to (screenHeight - size - MARGIN - 4)
                "bottom-right" -> (screenWidth - size - MARGIN) to (screenHeight - size - MARGIN - 4)
                else -> (screenWidth - size - MARGIN) to (MARGIN + 4)
            }
    }
}

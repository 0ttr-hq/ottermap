package com.otterhq.ottermap.core.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.abs

@Serializable
data class OtterMapConfig(
    val minimap: MinimapConfig = MinimapConfig(),
    val radar: RadarConfig = RadarConfig(),
    val capture: CaptureConfig = CaptureConfig(),
    val storage: StorageConfig = StorageConfig(),
    val sharing: SharingConfig = SharingConfig(),
    val rendering: RenderingConfig = RenderingConfig()
) {
    @Serializable
    data class MinimapConfig(
        val enabled: Boolean = true,
        val size: Int = 128,
        val shape: String = "circle",
        val position: String = "top-right",
        val zoom: Double = 1.0
    )

    @Serializable
    data class RadarConfig(
        val enabled: Boolean = true,
        val range: Int = 64,
        val showPlayers: Boolean = true,
        val showHostile: Boolean = true,
        val showPassive: Boolean = false,
        val showItems: Boolean = false,
        val showMisc: Boolean = false,
        val showHealthBars: Boolean = true,
        val highlightArmoredPlayers: Boolean = true
    )

    @Serializable
    data class CaptureConfig(
        val interval: Long = 1000L,
        val backgroundThread: Boolean = true
    )

    @Serializable
    data class StorageConfig(
        val historyEnabled: Boolean = true,
        val maxHistoryPerChunk: Int = 10,
        val maxHistoryAgeDays: Int = 30
    )

    @Serializable
    data class SharingConfig(
        val autoAccept: Boolean = false,
        val maxTransferRate: Long = 1_048_576L
    )

    @Serializable
    data class RenderingConfig(
        val tileCacheSize: Int = 512,
        val surfaceMode: Boolean = true
    )

    fun validated(): OtterMapConfig {
        val normShape = minimap.shape.lowercase(Locale.ROOT).let { if (it in SHAPES) it else "circle" }
        val normPos = minimap.position.lowercase(Locale.ROOT).let { if (it in POSITIONS) it else "top-right" }
        return copy(
            minimap = minimap.copy(
                size = minimap.size.coerceIn(64, 320),
                shape = normShape,
                position = normPos,
                zoom = nearestZoom(minimap.zoom)
            ),
            radar = radar.copy(range = radar.range.coerceIn(16, 256)),
            capture = capture.copy(interval = capture.interval.coerceIn(100L, 60_000L)),
            storage = storage.copy(
                maxHistoryPerChunk = storage.maxHistoryPerChunk.coerceIn(0, 100),
                maxHistoryAgeDays = storage.maxHistoryAgeDays.coerceIn(1, 3650)
            ),
            sharing = sharing.copy(
                maxTransferRate = sharing.maxTransferRate.coerceIn(8192L, 64L * 1024L * 1024L)
            ),
            rendering = rendering.copy(tileCacheSize = rendering.tileCacheSize.coerceIn(16, 2048))
        )
    }

    fun zoomIn(): OtterMapConfig {
        val idx = zoomIndex(minimap.zoom)
        val next = if (idx < ZOOM_LEVELS.lastIndex) ZOOM_LEVELS[idx + 1] else ZOOM_LEVELS[idx]
        return copy(minimap = minimap.copy(zoom = next))
    }

    fun zoomOut(): OtterMapConfig {
        val idx = zoomIndex(minimap.zoom)
        val next = if (idx > 0) ZOOM_LEVELS[idx - 1] else ZOOM_LEVELS[idx]
        return copy(minimap = minimap.copy(zoom = next))
    }

    fun cycleShape(): OtterMapConfig {
        val idx = SHAPES.indexOf(minimap.shape).coerceAtLeast(0)
        return copy(minimap = minimap.copy(shape = SHAPES[(idx + 1) % SHAPES.size]))
    }

    fun cyclePosition(): OtterMapConfig {
        val idx = POSITIONS.indexOf(minimap.position).coerceAtLeast(0)
        return copy(minimap = minimap.copy(position = POSITIONS[(idx + 1) % POSITIONS.size]))
    }

    fun cycleSize(): OtterMapConfig {
        val next = MINIMAP_SIZES.firstOrNull { it > minimap.size } ?: MINIMAP_SIZES.first()
        return copy(minimap = minimap.copy(size = next))
    }

    fun cycleRadarRange(): OtterMapConfig {
        val next = RADAR_RANGES.firstOrNull { it > radar.range } ?: RADAR_RANGES.first()
        return copy(radar = radar.copy(range = next))
    }

    fun toJson(): String = JSON.encodeToString(serializer(), validated())

    companion object {
        val ZOOM_LEVELS = doubleArrayOf(0.5, 1.0, 2.0, 4.0)
        val SHAPES = listOf("circle", "square")
        val POSITIONS = listOf("top-right", "top-left", "bottom-right", "bottom-left")
        val MINIMAP_SIZES = intArrayOf(96, 128, 160, 192, 224)
        val RADAR_RANGES = intArrayOf(32, 64, 96, 128, 192, 256)

        private val JSON = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun fromJson(json: String): OtterMapConfig =
            JSON.decodeFromString(serializer(), json).validated()

        private fun zoomIndex(value: Double): Int {
            var best = 0
            var bestDiff = Double.MAX_VALUE
            for (i in ZOOM_LEVELS.indices) {
                val diff = abs(ZOOM_LEVELS[i] - value)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = i
                }
            }
            return best
        }

        private fun nearestZoom(value: Double): Double =
            if (value.isNaN() || value.isInfinite()) 1.0 else ZOOM_LEVELS[zoomIndex(value)]
    }
}

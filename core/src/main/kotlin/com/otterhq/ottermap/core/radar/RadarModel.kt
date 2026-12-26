package com.otterhq.ottermap.core.radar

import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.render.StitchmapPalette
import kotlin.math.abs

enum class ContactKind(val color: Argb) {
    PLAYER(Argb(StitchmapPalette.RADAR_PLAYER)),
    HOSTILE(Argb(StitchmapPalette.RADAR_HOSTILE)),
    PASSIVE(Argb(StitchmapPalette.RADAR_PASSIVE)),
    ITEM(Argb(StitchmapPalette.RADAR_ITEM)),
    MISC(Argb(StitchmapPalette.RADAR_MISC))
}

data class RawEntitySample(
    val entityId: Int,
    val kind: ContactKind,
    val label: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val health: Float,
    val maxHealth: Float,
    val armorPoints: Int
)

data class RadarContact(
    val entityId: Int,
    val kind: ContactKind,
    val label: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val health: Float,
    val maxHealth: Float,
    val armorPoints: Int
) {
    val isArmoredPlayer: Boolean get() = kind == ContactKind.PLAYER && armorPoints > 0
}

/**
 * Pure Kotlin entity radar filtering and frame-to-frame smoothing model.
 */
class RadarModel {
    private val smoothed = HashMap<Int, DoubleArray>()

    fun update(
        samples: Iterable<RawEntitySample>,
        selfX: Double,
        selfZ: Double,
        config: OtterMapConfig.RadarConfig
    ): List<RadarContact> {
        val maxRange = config.range.coerceIn(16, 256)
        val maxRangeSq = maxRange.toDouble() * maxRange.toDouble()
        val seen = HashSet<Int>()
        val contacts = ArrayList<RadarContact>()

        for (sample in samples) {
            if (!isEnabled(sample.kind, config)) continue
            val dx = sample.x - selfX
            val dz = sample.z - selfZ
            if (dx * dx + dz * dz > maxRangeSq) continue

            seen.add(sample.entityId)
            val pos = smoothed[sample.entityId]
            val finalPos = if (pos == null) {
                doubleArrayOf(sample.x, sample.y, sample.z).also { smoothed[sample.entityId] = it }
            } else {
                if (abs(sample.x - pos[0]) > SNAP_DISTANCE || abs(sample.z - pos[2]) > SNAP_DISTANCE) {
                    pos[0] = sample.x
                    pos[1] = sample.y
                    pos[2] = sample.z
                } else {
                    pos[0] += (sample.x - pos[0]) * SMOOTHING
                    pos[1] += (sample.y - pos[1]) * SMOOTHING
                    pos[2] += (sample.z - pos[2]) * SMOOTHING
                }
                pos
            }

            contacts.add(
                RadarContact(
                    entityId = sample.entityId,
                    kind = sample.kind,
                    label = if (sample.kind == ContactKind.PLAYER) sample.label else "",
                    x = finalPos[0],
                    y = finalPos[1],
                    z = finalPos[2],
                    health = sample.health,
                    maxHealth = sample.maxHealth,
                    armorPoints = sample.armorPoints
                )
            )
        }

        smoothed.keys.retainAll(seen)
        return contacts
    }

    fun clear() {
        smoothed.clear()
    }

    private fun isEnabled(kind: ContactKind, config: OtterMapConfig.RadarConfig): Boolean = when (kind) {
        ContactKind.PLAYER -> config.showPlayers
        ContactKind.HOSTILE -> config.showHostile
        ContactKind.PASSIVE -> config.showPassive
        ContactKind.ITEM -> config.showItems
        ContactKind.MISC -> config.showMisc
    }

    companion object {
        private const val SMOOTHING = 0.45
        private const val SNAP_DISTANCE = 8.0
    }
}

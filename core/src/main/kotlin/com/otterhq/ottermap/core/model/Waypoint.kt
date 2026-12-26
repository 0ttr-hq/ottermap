package com.otterhq.ottermap.core.model

import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
data class Waypoint(
    val name: String,
    val x: Int,
    val y: Int,
    val z: Int,
    val dimension: String = DimensionId.OVERWORLD.value,
    val color: Int = defaultColorFor(name),
    val visible: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
) {
    init {
        require(name.isNotBlank()) { "Waypoint name must not be blank" }
    }

    fun normalized(): Waypoint = copy(
        name = name.trim(),
        dimension = DimensionId.normalize(dimension).value
    )

    companion object {
        private val PALETTE = intArrayOf(
            0xFF38BDF8.toInt(),
            0xFF4ADE80.toInt(),
            0xFFFACC15.toInt(),
            0xFFFB7185.toInt(),
            0xFFA78BFA.toInt(),
            0xFFFB923C.toInt(),
            0xFF2DD4BF.toInt(),
            0xFFE879F9.toInt()
        )

        fun create(name: String, x: Int, y: Int, z: Int, dimension: DimensionId): Waypoint =
            Waypoint(
                name = name.trim(),
                x = x,
                y = y,
                z = z,
                dimension = dimension.value,
                color = defaultColorFor(name.trim()),
                visible = true,
                createdAt = System.currentTimeMillis()
            )

        fun defaultColorFor(name: String): Int {
            val hash = name.hashCode()
            val nonNeg = if (hash == Int.MIN_VALUE) 0 else abs(hash)
            return PALETTE[nonNeg % PALETTE.size]
        }
    }
}

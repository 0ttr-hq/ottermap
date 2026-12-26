package com.otterhq.ottermap.core.model

@JvmInline
value class ChunkCoord(val packed: Long) {
    constructor(x: Int, z: Int) : this((x.toLong() shl 32) or (z.toLong() and 0xFFFF_FFFFL))

    val x: Int get() = (packed ushr 32).toInt()
    val z: Int get() = packed.toInt()

    val region: RegionCoord get() = RegionCoord(x shr 5, z shr 5)
    val localX: Int get() = x and 31
    val localZ: Int get() = z and 31
    val localIndex: Int get() = (localZ shl 5) or localX

    override fun toString(): String = "ChunkCoord($x, $z)"
}

@JvmInline
value class RegionCoord(val packed: Long) {
    constructor(x: Int, z: Int) : this((x.toLong() shl 32) or (z.toLong() and 0xFFFF_FFFFL))

    val x: Int get() = (packed ushr 32).toInt()
    val z: Int get() = packed.toInt()

    val regionFileName: String get() = "r.$x.$z.stitchmap"
    val historyFileName: String get() = "h.$x.$z.stitchmap-hist"

    fun chunkAt(localX: Int, localZ: Int): ChunkCoord {
        require(localX in 0..31 && localZ in 0..31) {
            "Local chunk coords out of bounds: ($localX, $localZ)"
        }
        return ChunkCoord((x shl 5) + localX, (z shl 5) + localZ)
    }

    override fun toString(): String = "RegionCoord($x, $z)"
}

@JvmInline
value class Argb(val value: Int) {
    val alpha: Int get() = (value ushr 24) and 0xFF
    val red: Int get() = (value ushr 16) and 0xFF
    val green: Int get() = (value ushr 8) and 0xFF
    val blue: Int get() = value and 0xFF
    val rgb: Int get() = value and 0x00FF_FFFF
    val isTransparent: Boolean get() = alpha == 0

    fun opaque(): Argb = Argb(value or 0xFF00_0000.toInt())

    fun toAbgr(): Int = (alpha shl 24) or (blue shl 16) or (green shl 8) or red

    companion object {
        val TRANSPARENT = Argb(0)
        val BLACK = Argb(0xFF00_0000.toInt())
        val WHITE = Argb(0xFFFF_FFFF.toInt())

        fun of(alpha: Int, red: Int, green: Int, blue: Int): Argb = Argb(
            ((alpha and 0xFF) shl 24) or
                ((red and 0xFF) shl 16) or
                ((green and 0xFF) shl 8) or
                (blue and 0xFF)
        )

        fun rgb(rgb: Int): Argb = Argb(0xFF00_0000.toInt() or (rgb and 0x00FF_FFFF))
    }
}

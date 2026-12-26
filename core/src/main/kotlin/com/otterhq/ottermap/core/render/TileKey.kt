package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.model.DimensionId

data class TileKey(
    val serverId: String,
    val dimension: DimensionId,
    val tileX: Int,
    val tileZ: Int,
    val surfaceMode: Boolean
)

@JvmInline
value class TextureHandle(val id: Long) {
    override fun toString(): String = "TextureHandle($id)"

    companion object {
        val NONE = TextureHandle(0L)
    }
}

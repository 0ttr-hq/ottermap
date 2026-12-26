package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.model.Argb

sealed interface DrawCmd {
    data class FillRect(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val color: Argb
    ) : DrawCmd

    data class DrawBorder(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val color: Argb
    ) : DrawCmd

    data class DrawTexture(
        val handle: TextureHandle,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int
    ) : DrawCmd

    data class DrawText(
        val text: String,
        val x: Int,
        val y: Int,
        val color: Argb,
        val centered: Boolean = false,
        val shadow: Boolean = true,
        val scale: Float = 1.0f
    ) : DrawCmd

    data class DrawPlayerArrow(
        val centerX: Int,
        val centerY: Int,
        val yawDegrees: Float,
        val large: Boolean = false
    ) : DrawCmd

    data class PushClip(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int
    ) : DrawCmd

    data object PopClip : DrawCmd

    data class PushTransform(
        val translateX: Double,
        val translateY: Double,
        val scale: Float = 1.0f
    ) : DrawCmd

    data object PopTransform : DrawCmd
}

package com.otterhq.ottermap.fabric26.render

import com.otterhq.ottermap.core.render.DrawCmd
import com.otterhq.ottermap.core.render.StitchmapPalette
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor

object GuiRenderBridge {
    private const val DEG_TO_RAD = (Math.PI / 180.0).toFloat()

    fun execute(
        graphics: GuiGraphicsExtractor,
        font: Font,
        textureStore: TextureStore,
        commands: List<DrawCmd>
    ) {
        val pose = graphics.pose()
        for (cmd in commands) {
            when (cmd) {
                is DrawCmd.FillRect -> graphics.fill(cmd.x1, cmd.y1, cmd.x2, cmd.y2, cmd.color.value)
                is DrawCmd.DrawBorder -> graphics.outline(cmd.x, cmd.y, cmd.width, cmd.height, cmd.color.value)
                is DrawCmd.DrawTexture -> {
                    val res = textureStore.get(cmd.handle) ?: continue
                    graphics.blit(
                        res.textureView(),
                        res.sampler(),
                        cmd.x,
                        cmd.y,
                        cmd.x + cmd.width,
                        cmd.y + cmd.height,
                        0.0f,
                        1.0f,
                        0.0f,
                        1.0f
                    )
                }
                is DrawCmd.DrawText -> {
                    if (cmd.scale != 1.0f) {
                        pose.pushMatrix()
                        pose.translate(cmd.x.toFloat(), cmd.y.toFloat())
                        pose.scale(cmd.scale, cmd.scale)
                        if (cmd.centered) {
                            graphics.centeredText(font, cmd.text, 0, 0, cmd.color.value)
                        } else {
                            graphics.text(font, cmd.text, 0, 0, cmd.color.value, cmd.shadow)
                        }
                        pose.popMatrix()
                    } else if (cmd.centered) {
                        graphics.centeredText(font, cmd.text, cmd.x, cmd.y, cmd.color.value)
                    } else {
                        graphics.text(font, cmd.text, cmd.x, cmd.y, cmd.color.value, cmd.shadow)
                    }
                }
                is DrawCmd.DrawPlayerArrow -> {
                    pose.pushMatrix()
                    pose.translate(cmd.centerX.toFloat(), cmd.centerY.toFloat())
                    pose.rotate((cmd.yawDegrees - 180.0f) * DEG_TO_RAD)
                    if (cmd.large) {
                        graphics.fill(-1, -5, 1, -2, StitchmapPalette.OUTLINE)
                        graphics.fill(-3, -2, 3, 3, StitchmapPalette.OUTLINE)
                        graphics.fill(0, -4, 1, -2, StitchmapPalette.TEXT)
                        graphics.fill(-2, -1, 2, 2, StitchmapPalette.THREAD)
                    } else {
                        graphics.fill(-1, -4, 1, -2, StitchmapPalette.OUTLINE)
                        graphics.fill(-2, -2, 2, 1, StitchmapPalette.OUTLINE)
                        graphics.fill(-3, 1, 3, 3, StitchmapPalette.OUTLINE)
                        graphics.fill(0, -3, 1, -2, StitchmapPalette.TEXT)
                        graphics.fill(-1, -2, 1, 0, StitchmapPalette.TEXT)
                        graphics.fill(-2, 0, 2, 2, StitchmapPalette.THREAD)
                    }
                    pose.popMatrix()
                }
                is DrawCmd.PushClip -> graphics.enableScissor(cmd.x1, cmd.y1, cmd.x2, cmd.y2)
                is DrawCmd.PopClip -> graphics.disableScissor()
                is DrawCmd.PushTransform -> {
                    pose.pushMatrix()
                    pose.translate(cmd.translateX.toFloat(), cmd.translateY.toFloat())
                    if (cmd.scale != 1.0f) pose.scale(cmd.scale, cmd.scale)
                }
                is DrawCmd.PopTransform -> pose.popMatrix()
            }
        }
    }
}

package com.otterhq.ottermap.fabric121.render

import com.mojang.math.Axis
import com.otterhq.ottermap.core.render.DrawCmd
import com.otterhq.ottermap.core.render.StitchmapPalette
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.renderer.RenderType

object GuiRenderBridge {
    fun execute(
        graphics: GuiGraphics,
        font: Font,
        textureStore: TextureStore,
        commands: List<DrawCmd>
    ) {
        val pose = graphics.pose()
        for (cmd in commands) {
            when (cmd) {
                is DrawCmd.FillRect -> graphics.fill(cmd.x1, cmd.y1, cmd.x2, cmd.y2, cmd.color.value)
                is DrawCmd.DrawBorder -> graphics.renderOutline(cmd.x, cmd.y, cmd.width, cmd.height, cmd.color.value)
                is DrawCmd.DrawTexture -> {
                    val id = textureStore.get(cmd.handle) ?: continue
                    graphics.blit(
                        RenderType::guiTextured,
                        id,
                        cmd.x,
                        cmd.y,
                        0.0f,
                        0.0f,
                        cmd.width,
                        cmd.height,
                        cmd.width,
                        cmd.height
                    )
                }
                is DrawCmd.DrawText -> {
                    if (cmd.scale != 1.0f) {
                        pose.pushPose()
                        pose.translate(cmd.x.toFloat(), cmd.y.toFloat(), 15.0f)
                        pose.scale(cmd.scale, cmd.scale, 1.0f)
                        if (cmd.centered) {
                            graphics.drawCenteredString(font, cmd.text, 0, 0, cmd.color.value)
                        } else {
                            graphics.drawString(font, cmd.text, 0, 0, cmd.color.value, cmd.shadow)
                        }
                        pose.popPose()
                    } else if (cmd.centered) {
                        graphics.drawCenteredString(font, cmd.text, cmd.x, cmd.y, cmd.color.value)
                    } else {
                        graphics.drawString(font, cmd.text, cmd.x, cmd.y, cmd.color.value, cmd.shadow)
                    }
                }
                is DrawCmd.DrawPlayerArrow -> {
                    pose.pushPose()
                    pose.translate(cmd.centerX.toFloat(), cmd.centerY.toFloat(), if (cmd.large) 20.0f else 10.0f)
                    pose.mulPose(Axis.ZP.rotationDegrees(cmd.yawDegrees - 180.0f))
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
                    pose.popPose()
                }
                is DrawCmd.PushClip -> graphics.enableScissor(cmd.x1, cmd.y1, cmd.x2, cmd.y2)
                is DrawCmd.PopClip -> graphics.disableScissor()
                is DrawCmd.PushTransform -> {
                    pose.pushPose()
                    pose.translate(cmd.translateX, cmd.translateY, 0.0)
                    if (cmd.scale != 1.0f) pose.scale(cmd.scale, cmd.scale, 1.0f)
                }
                is DrawCmd.PopTransform -> pose.popPose()
            }
        }
    }
}

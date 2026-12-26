package com.otterhq.ottermap.fabric121.input

import com.mojang.blaze3d.platform.InputConstants
import com.otterhq.ottermap.fabric121.OtterMapClient
import com.otterhq.ottermap.fabric121.render.FullscreenMapScreen
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.network.chat.Component
import org.lwjgl.glfw.GLFW

object KeyBindings {
    private const val CATEGORY = "category.stitchmap.general"

    lateinit var openMap: KeyMapping
        private set
    lateinit var toggleMinimap: KeyMapping
        private set
    lateinit var zoomIn: KeyMapping
        private set
    lateinit var zoomOut: KeyMapping
        private set
    lateinit var toggleRadar: KeyMapping
        private set

    fun register() {
        openMap = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.stitchmap.open_map", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M, CATEGORY)
        )
        toggleMinimap = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.stitchmap.toggle_minimap", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_N, CATEGORY)
        )
        zoomIn = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.stitchmap.zoom_in", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_Z, CATEGORY)
        )
        zoomOut = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.stitchmap.zoom_out", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_X, CATEGORY)
        )
        toggleRadar = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.stitchmap.toggle_radar", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_R, CATEGORY)
        )

        ClientTickEvents.END_CLIENT_TICK.register { client ->
            val backend = OtterMapClient.backend
            while (openMap.consumeClick()) {
                if (client.screen is FullscreenMapScreen) {
                    client.setScreen(null)
                } else if (client.screen == null && client.player != null) {
                    client.setScreen(FullscreenMapScreen())
                }
            }
            while (toggleMinimap.consumeClick()) {
                val updated = backend.configStore.updateAndSave { cfg ->
                    cfg.copy(minimap = cfg.minimap.copy(enabled = !cfg.minimap.enabled))
                }
                client.player?.displayClientMessage(
                    Component.literal("§b[Stitchmap] §7Minimap ${if (updated.minimap.enabled) "§aON" else "§cOFF"}"),
                    true
                )
            }
            while (zoomIn.consumeClick()) {
                val updated = backend.configStore.updateAndSave { it.zoomIn() }
                client.player?.displayClientMessage(
                    Component.literal("§b[Stitchmap] §7Zoom: §f${updated.minimap.zoom}x"),
                    true
                )
            }
            while (zoomOut.consumeClick()) {
                val updated = backend.configStore.updateAndSave { it.zoomOut() }
                client.player?.displayClientMessage(
                    Component.literal("§b[Stitchmap] §7Zoom: §f${updated.minimap.zoom}x"),
                    true
                )
            }
            while (toggleRadar.consumeClick()) {
                val updated = backend.configStore.updateAndSave { cfg ->
                    cfg.copy(radar = cfg.radar.copy(enabled = !cfg.radar.enabled))
                }
                client.player?.displayClientMessage(
                    Component.literal("§b[Stitchmap] §7Radar ${if (updated.radar.enabled) "§aON" else "§cOFF"}"),
                    true
                )
            }
        }
    }
}

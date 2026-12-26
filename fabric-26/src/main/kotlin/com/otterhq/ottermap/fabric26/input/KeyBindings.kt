package com.otterhq.ottermap.fabric26.input

import com.mojang.blaze3d.platform.InputConstants
import com.otterhq.ottermap.fabric26.OtterMapClient
import com.otterhq.ottermap.fabric26.render.FullscreenMapScreen
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier

object KeyBindings {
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

    fun all(): List<KeyMapping> = listOf(openMap, toggleMinimap, zoomIn, zoomOut, toggleRadar)

    fun register() {
        val category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("stitchmap", "general"))
        openMap = KeyMappingHelper.registerKeyMapping(KeyMapping("key.stitchmap.open_map", InputConstants.KEY_M, category))
        toggleMinimap = KeyMappingHelper.registerKeyMapping(KeyMapping("key.stitchmap.toggle_minimap", InputConstants.KEY_N, category))
        zoomIn = KeyMappingHelper.registerKeyMapping(KeyMapping("key.stitchmap.zoom_in", InputConstants.KEY_Z, category))
        zoomOut = KeyMappingHelper.registerKeyMapping(KeyMapping("key.stitchmap.zoom_out", InputConstants.KEY_X, category))
        toggleRadar = KeyMappingHelper.registerKeyMapping(KeyMapping("key.stitchmap.toggle_radar", InputConstants.KEY_R, category))

        ClientTickEvents.END_CLIENT_TICK.register { client ->
            val backend = OtterMapClient.backend
            while (openMap.consumeClick()) {
                if (client.gui.screen() is FullscreenMapScreen) {
                    client.gui.setScreen(null)
                } else if (client.gui.screen() == null && client.player != null) {
                    client.gui.setScreen(FullscreenMapScreen())
                }
            }
            while (toggleMinimap.consumeClick()) {
                val updated = backend.configStore.updateAndSave { cfg ->
                    cfg.copy(minimap = cfg.minimap.copy(enabled = !cfg.minimap.enabled))
                }
                client.player?.sendOverlayMessage(
                    Component.literal("§b[Stitchmap] §7Minimap ${if (updated.minimap.enabled) "§aON" else "§cOFF"}")
                )
            }
            while (zoomIn.consumeClick()) {
                val updated = backend.configStore.updateAndSave { it.zoomIn() }
                client.player?.sendOverlayMessage(Component.literal("§b[Stitchmap] §7Zoom: §f${updated.minimap.zoom}x"))
            }
            while (zoomOut.consumeClick()) {
                val updated = backend.configStore.updateAndSave { it.zoomOut() }
                client.player?.sendOverlayMessage(Component.literal("§b[Stitchmap] §7Zoom: §f${updated.minimap.zoom}x"))
            }
            while (toggleRadar.consumeClick()) {
                val updated = backend.configStore.updateAndSave { cfg ->
                    cfg.copy(radar = cfg.radar.copy(enabled = !cfg.radar.enabled))
                }
                client.player?.sendOverlayMessage(
                    Component.literal("§b[Stitchmap] §7Radar ${if (updated.radar.enabled) "§aON" else "§cOFF"}")
                )
            }
        }
    }
}

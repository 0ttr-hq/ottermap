package com.otterhq.ottermap.fabric26.render

import com.otterhq.ottermap.core.config.ConfigStore
import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.render.StitchmapPalette
import com.otterhq.ottermap.fabric26.OtterMapClient
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

class ConfigScreen(
    private val parent: Screen?,
    private val configStore: ConfigStore = OtterMapClient.backend.configStore
) : Screen(Component.translatable("screen.stitchmap.config.title")) {
    private var draft: OtterMapConfig = configStore.current

    override fun init() {
        val btnW = 152
        val btnH = 20
        val gapX = 12
        val gapY = 24
        val leftX = width / 2 - btnW - gapX / 2
        val rightX = width / 2 + gapX / 2
        val startY = 44

        fun addToggle(x: Int, row: Int, label: () -> Component, update: (OtterMapConfig) -> OtterMapConfig) {
            addRenderableWidget(
                Button.builder(label()) { btn ->
                    draft = update(draft).validated()
                    btn.message = label()
                }.bounds(x, startY + gapY * row, btnW, btnH).build()
            )
        }

        // Column 1: Minimap & Storage
        addToggle(leftX, 0, { Component.literal("Minimap: ${onOff(draft.minimap.enabled)}") }) {
            it.copy(minimap = it.minimap.copy(enabled = !it.minimap.enabled))
        }
        addToggle(leftX, 1, { Component.literal("Shape: ${draft.minimap.shape}") }) { it.cycleShape() }
        addToggle(leftX, 2, { Component.literal("Position: ${draft.minimap.position}") }) { it.cyclePosition() }
        addToggle(leftX, 3, { Component.literal("Size: ${draft.minimap.size}px") }) { it.cycleSize() }
        addToggle(leftX, 4, { Component.literal("Zoom: ${draft.minimap.zoom}x") }) {
            val zoomed = it.zoomIn()
            if (zoomed.minimap.zoom == it.minimap.zoom) {
                it.copy(minimap = it.minimap.copy(zoom = OtterMapConfig.ZOOM_LEVELS.first()))
            } else zoomed
        }
        addToggle(leftX, 5, { Component.literal("Mode: ${if (draft.rendering.surfaceMode) "Surface" else "Cave"}") }) {
            it.copy(rendering = it.rendering.copy(surfaceMode = !it.rendering.surfaceMode))
        }
        addToggle(leftX, 6, { Component.literal("History: ${onOff(draft.storage.historyEnabled)}") }) {
            it.copy(storage = it.storage.copy(historyEnabled = !it.storage.historyEnabled))
        }

        // Column 2: Entity Radar & Sharing
        addToggle(rightX, 0, { Component.literal("Radar: ${onOff(draft.radar.enabled)}") }) {
            it.copy(radar = it.radar.copy(enabled = !it.radar.enabled))
        }
        addToggle(rightX, 1, { Component.literal("Range: ${draft.radar.range}m") }) { it.cycleRadarRange() }
        addToggle(rightX, 2, { Component.literal("Players: ${onOff(draft.radar.showPlayers)}") }) {
            it.copy(radar = it.radar.copy(showPlayers = !it.radar.showPlayers))
        }
        addToggle(rightX, 3, { Component.literal("Hostile: ${onOff(draft.radar.showHostile)}") }) {
            it.copy(radar = it.radar.copy(showHostile = !it.radar.showHostile))
        }
        addToggle(rightX, 4, { Component.literal("Passive: ${onOff(draft.radar.showPassive)}") }) {
            it.copy(radar = it.radar.copy(showPassive = !it.radar.showPassive))
        }
        addToggle(rightX, 5, { Component.literal("Items: ${onOff(draft.radar.showItems)}") }) {
            it.copy(radar = it.radar.copy(showItems = !it.radar.showItems))
        }
        addToggle(rightX, 6, { Component.literal("Auto-Accept Share: ${onOff(draft.sharing.autoAccept)}") }) {
            it.copy(sharing = it.sharing.copy(autoAccept = !it.sharing.autoAccept))
        }

        val doneY = minOf(height - 32, startY + gapY * 7 + 12)
        addRenderableWidget(
            Button.builder(Component.literal("Save & Done")) {
                configStore.updateAndSave { draft }
                onClose()
            }.bounds(width / 2 - 100, doneY, 200, 20).build()
        )
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor) {
        super.extractRenderState(graphics)
        graphics.centeredText(font, title, width / 2, 16, StitchmapPalette.TEXT)
        graphics.centeredText(font, "Minimap & Storage", width / 2 - 82, 32, StitchmapPalette.TEXT_DIM)
        graphics.centeredText(font, "Radar & Sharing", width / 2 + 82, 32, StitchmapPalette.TEXT_DIM)
    }

    override fun onClose() {
        minecraft.gui.setScreen(parent)
    }

    override fun isPauseScreen(): Boolean = false

    private fun onOff(enabled: Boolean): String = if (enabled) "ON" else "OFF"
}

package com.otterhq.ottermap.fabric26.render

import com.mojang.blaze3d.platform.InputConstants
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.render.FullscreenMapPresenter
import com.otterhq.ottermap.fabric26.OtterMapClient
import com.otterhq.ottermap.fabric26.input.KeyBindings
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.network.chat.Component

class FullscreenMapScreen : Screen(Component.translatable("screen.stitchmap.map.title")) {
    private val backend = OtterMapClient.backend
    private val textureStore = OtterMapClient.textureStore
    private val serverId = OtterMapClient.activeServerId
    private val presenter = FullscreenMapPresenter()

    private var searchField: EditBox? = null
    private var modeButton: Button? = null

    override fun init() {
        val player = minecraft.player
        val level = minecraft.level
        if (player != null && level != null) {
            presenter.initializePositionIfUnset(
                player.x,
                player.z,
                DimensionId.normalize(level.dimension().identifier().toString())
            )
        }

        val y = 4
        var x = 6
        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.dim.overworld")) {
                presenter.activeDimension = DimensionId.OVERWORLD
            }.bounds(x, y, 62, 20).build()
        )
        x += 65

        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.dim.nether")) {
                presenter.activeDimension = DimensionId.THE_NETHER
            }.bounds(x, y, 48, 20).build()
        )
        x += 51

        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.dim.end")) {
                presenter.activeDimension = DimensionId.THE_END
            }.bounds(x, y, 36, 20).build()
        )
        x += 42

        modeButton = addRenderableWidget(
            Button.builder(modeLabel()) { btn ->
                backend.configStore.updateAndSave { cfg ->
                    cfg.copy(rendering = cfg.rendering.copy(surfaceMode = !cfg.rendering.surfaceMode))
                }
                btn.message = modeLabel()
            }.bounds(x, y, 52, 20).build()
        )
        x += 55

        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.center")) {
                val p = minecraft.player ?: return@builder
                val l = minecraft.level ?: return@builder
                presenter.centerOn(p.x, p.z, DimensionId.normalize(l.dimension().identifier().toString()))
            }.bounds(x, y, 46, 20).build()
        )

        val configW = 44
        val goW = 28
        val rightEdge = width - 6
        val leftEnd = x + 46 + 6

        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.config")) {
                minecraft.gui.setScreen(ConfigScreen(this))
            }.bounds(rightEdge - configW, y, configW, 20).build()
        )

        val goX = rightEdge - configW - 4 - goW
        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.go")) {
                searchField?.let { presenter.jumpToCoordinates(it.value) }
            }.bounds(goX, y, goW, 20).build()
        )

        val maxSearchW = (goX - 4 - leftEnd).coerceIn(36, 92)
        val searchX = goX - 4 - maxSearchW
        searchField = EditBox(
            font,
            searchX,
            y + 1,
            maxSearchW,
            18,
            Component.translatable("screen.stitchmap.map.search_placeholder")
        ).apply {
            setHint(Component.translatable("screen.stitchmap.map.search_placeholder"))
            setMaxLength(48)
        }.also { addRenderableWidget(it) }
    }

    override fun extractBackground(graphics: GuiGraphicsExtractor) {
        // Flat opaque map backdrop rendered in extractRenderState.
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor) {
        backend.tileCache.processPendingGpuOps(textureStore, 8)
        val player = minecraft.player
        val level = minecraft.level
        val playerDim = level?.let { DimensionId.normalize(it.dimension().identifier().toString()) }
        val waypoints = backend.waypointManager.listWaypoints(serverId, presenter.activeDimension)
        val commands = presenter.buildDrawCommands(
            tileCache = backend.tileCache,
            serverId = serverId,
            surfaceMode = backend.config.rendering.surfaceMode,
            width = width,
            height = height,
            mouseX = graphics.mouseX(),
            mouseY = graphics.mouseY(),
            waypoints = waypoints,
            playerX = player?.x,
            playerZ = player?.z,
            playerYaw = player?.yRot ?: 0.0f,
            playerDimension = playerDim,
            rightHintWidth = font.width(FullscreenMapPresenter.RIGHT_HINT)
        )
        GuiRenderBridge.execute(graphics, font, textureStore, commands)
        super.extractRenderState(graphics)
    }

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (super.mouseClicked(event, doubleClick)) return true
        if (event.isLeftMouse && presenter.isInsideViewport(event.y(), height)) {
            presenter.dragging = true
            return true
        }
        return false
    }

    override fun mouseDragged(event: MouseButtonEvent, deltaX: Double, deltaY: Double): Boolean {
        if (presenter.dragging && event.isLeftMouse) {
            presenter.panByScreenDelta(deltaX, deltaY)
            return true
        }
        return super.mouseDragged(event, deltaX, deltaY)
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        if (event.isLeftMouse && presenter.dragging) {
            presenter.dragging = false
            return true
        }
        return super.mouseReleased(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (scrollY == 0.0) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        presenter.zoomAt(mouseX, mouseY, width, height, scrollY)
        return true
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        val field = searchField
        if (field != null && field.isFocused) {
            if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
                presenter.jumpToCoordinates(field.value)
                field.setFocused(false)
                return true
            }
            if (event.key() == InputConstants.KEY_ESCAPE) {
                field.setFocused(false)
                return true
            }
            return super.keyPressed(event)
        }
        if (KeyMappingHelper.isActiveAndMatches(KeyBindings.openMap, event)) {
            onClose()
            return true
        }
        return super.keyPressed(event)
    }

    override fun isPauseScreen(): Boolean = false

    private fun modeLabel(): Component = Component.translatable(
        if (backend.config.rendering.surfaceMode) "screen.stitchmap.map.surface" else "screen.stitchmap.map.cave"
    )
}

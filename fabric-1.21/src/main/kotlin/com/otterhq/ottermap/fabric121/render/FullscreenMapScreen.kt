package com.otterhq.ottermap.fabric121.render

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.render.FullscreenMapPresenter
import com.otterhq.ottermap.fabric121.OtterMapClient
import com.otterhq.ottermap.fabric121.input.KeyBindings
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import org.lwjgl.glfw.GLFW

class FullscreenMapScreen : Screen(Component.translatable("screen.stitchmap.map.title")) {
    private val backend = OtterMapClient.backend
    private val textureStore = OtterMapClient.textureStore
    private val serverId = OtterMapClient.activeServerId
    private val presenter = FullscreenMapPresenter()

    private var searchField: EditBox? = null
    private var modeButton: Button? = null

    override fun init() {
        val player = minecraft?.player
        val level = minecraft?.level
        if (player != null && level != null) {
            presenter.initializePositionIfUnset(
                player.x,
                player.z,
                DimensionId.normalize(level.dimension().location().toString())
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
                val p = minecraft?.player ?: return@builder
                val l = minecraft?.level ?: return@builder
                presenter.centerOn(p.x, p.z, DimensionId.normalize(l.dimension().location().toString()))
            }.bounds(x, y, 46, 20).build()
        )

        val configW = 44
        val goW = 28
        val rightEdge = width - 6
        val leftEnd = x + 46 + 6

        addRenderableWidget(
            Button.builder(Component.translatable("screen.stitchmap.map.config")) {
                minecraft?.setScreen(ConfigScreen(this))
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

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        // Flat opaque map backdrop avoids 1.21.4 double-blur crash.
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        backend.tileCache.processPendingGpuOps(textureStore, 8)
        val player = minecraft?.player
        val level = minecraft?.level
        val playerDim = level?.let { DimensionId.normalize(it.dimension().location().toString()) }
        val waypoints = backend.waypointManager.listWaypoints(serverId, presenter.activeDimension)
        val commands = presenter.buildDrawCommands(
            tileCache = backend.tileCache,
            serverId = serverId,
            surfaceMode = backend.config.rendering.surfaceMode,
            width = width,
            height = height,
            mouseX = mouseX,
            mouseY = mouseY,
            waypoints = waypoints,
            playerX = player?.x,
            playerZ = player?.z,
            playerYaw = player?.yRot ?: 0.0f,
            playerDimension = playerDim,
            rightHintWidth = font.width(FullscreenMapPresenter.RIGHT_HINT)
        )
        GuiRenderBridge.execute(graphics, font, textureStore, commands)
        super.render(graphics, mouseX, mouseY, partialTick)
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (super.mouseClicked(mouseX, mouseY, button)) return true
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && presenter.isInsideViewport(mouseY, height)) {
            presenter.dragging = true
            return true
        }
        return false
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        if (presenter.dragging && button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            presenter.panByScreenDelta(dragX, dragY)
            return true
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && presenter.dragging) {
            presenter.dragging = false
            return true
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (scrollY == 0.0) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        presenter.zoomAt(mouseX, mouseY, width, height, scrollY)
        return true
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val field = searchField
        if (field != null && field.isFocused) {
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                presenter.jumpToCoordinates(field.value)
                field.setFocused(false)
                return true
            }
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                field.setFocused(false)
                return true
            }
            return super.keyPressed(keyCode, scanCode, modifiers)
        }
        if (KeyBindings.openMap.matches(keyCode, scanCode)) {
            onClose()
            return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun isPauseScreen(): Boolean = false

    private fun modeLabel(): Component = Component.translatable(
        if (backend.config.rendering.surfaceMode) "screen.stitchmap.map.surface" else "screen.stitchmap.map.cave"
    )
}

package com.otterhq.ottermap.fabric26.render

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.fabric26.OtterMapClient
import com.otterhq.ottermap.fabric26.radar.EntityScanner
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth

object MinimapHud : HudElement {
    private val HUD_ID = Identifier.fromNamespaceAndPath("stitchmap", "minimap")

    fun register() {
        HudElementRegistry.addLast(HUD_ID, this)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor) {
        val client = Minecraft.getInstance()
        val player = client.player ?: return
        val level = client.level ?: return
        if (client.gui.hud.isHidden) return

        val backend = OtterMapClient.backend
        val textureStore = OtterMapClient.textureStore
        backend.tileCache.processPendingGpuOps(textureStore, 4)

        val config = backend.config
        if (!config.minimap.enabled || client.gui.screen() is FullscreenMapScreen) return

        val serverId = OtterMapClient.activeServerId
        if (serverId.isBlank()) return

        val partialTicks = graphics.partialTicks().toDouble()
        val playerX = Mth.lerp(partialTicks, player.xo, player.x)
        val playerZ = Mth.lerp(partialTicks, player.zo, player.z)
        val dim = DimensionId.normalize(level.dimension().identifier().toString())
        val size = config.minimap.size
        val circular = config.minimap.shape.equals("circle", ignoreCase = true)
        val zoom = config.minimap.zoom
        val surfaceMode = config.rendering.surfaceMode

        val presenter = backend.minimapPresenter
        if (presenter.shouldRebuild(
                serverId, dim, playerX, playerZ, zoom, size, circular, surfaceMode, backend.tileCache.version
            ) || textureStore.get(TextureStore.MINIMAP_HANDLE) == null
        ) {
            val pixels = presenter.buildMinimapPixels(
                backend.tileCache, serverId, dim, playerX, playerZ, zoom, size, circular, surfaceMode
            )
            textureStore.uploadTexture(TextureStore.MINIMAP_HANDLE, size, size, pixels)
        }

        val waypoints = backend.waypointManager.listWaypoints(serverId, dim)
        val contacts = if (config.radar.enabled) {
            val samples = EntityScanner.sampleEntities(level, player, graphics.partialTicks())
            backend.radarModel.update(samples, playerX, playerZ, config.radar)
        } else {
            emptyList()
        }

        val commands = presenter.buildDrawCommands(
            config = config,
            textureHandle = TextureStore.MINIMAP_HANDLE,
            screenWidth = graphics.guiWidth(),
            screenHeight = graphics.guiHeight(),
            playerX = playerX,
            playerY = player.blockPosition().y,
            playerZ = playerZ,
            playerYaw = player.getYRot(graphics.partialTicks()),
            waypoints = waypoints,
            contacts = contacts
        )
        GuiRenderBridge.execute(graphics, client.font, textureStore, commands)
    }
}

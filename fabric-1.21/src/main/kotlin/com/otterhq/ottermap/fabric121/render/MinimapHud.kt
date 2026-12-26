package com.otterhq.ottermap.fabric121.render

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.fabric121.OtterMapClient
import com.otterhq.ottermap.fabric121.radar.EntityScanner
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback
import net.minecraft.client.DeltaTracker
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.util.Mth

object MinimapHud : HudRenderCallback {
    fun register() {
        HudRenderCallback.EVENT.register(this)
    }

    override fun onHudRender(graphics: GuiGraphics, deltaTracker: DeltaTracker) {
        val client = Minecraft.getInstance()
        val player = client.player ?: return
        val level = client.level ?: return
        if (client.options.hideGui) return

        val backend = OtterMapClient.backend
        val textureStore = OtterMapClient.textureStore
        backend.tileCache.processPendingGpuOps(textureStore, 4)

        val config = backend.config
        if (!config.minimap.enabled || client.screen is FullscreenMapScreen) return

        val serverId = OtterMapClient.activeServerId
        if (serverId.isBlank()) return

        val partialTicks = deltaTracker.getGameTimeDeltaPartialTick(false)
        val playerX = Mth.lerp(partialTicks.toDouble(), player.xo, player.x)
        val playerZ = Mth.lerp(partialTicks.toDouble(), player.zo, player.z)
        val dim = DimensionId.normalize(level.dimension().location().toString())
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
            val samples = EntityScanner.sampleEntities(level, player, partialTicks)
            backend.radarModel.update(samples, playerX, playerZ, config.radar)
        } else {
            emptyList()
        }

        val commands = presenter.buildDrawCommands(
            config = config,
            textureHandle = TextureStore.MINIMAP_HANDLE,
            screenWidth = client.window.guiScaledWidth,
            screenHeight = client.window.guiScaledHeight,
            playerX = playerX,
            playerY = player.blockPosition().y,
            playerZ = playerZ,
            playerYaw = player.getViewYRot(partialTicks),
            waypoints = waypoints,
            contacts = contacts
        )
        GuiRenderBridge.execute(graphics, client.font, textureStore, commands)
    }
}

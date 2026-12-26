package com.otterhq.ottermap.fabric121

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.sanitizeId
import com.otterhq.ottermap.core.platform.MapBackend
import com.otterhq.ottermap.core.platform.PlatformHost
import com.otterhq.ottermap.fabric121.capture.BlockColors
import com.otterhq.ottermap.fabric121.capture.CaptureScheduler
import com.otterhq.ottermap.fabric121.command.OtterMapCommands
import com.otterhq.ottermap.fabric121.input.KeyBindings
import com.otterhq.ottermap.fabric121.net.SharingTransport
import com.otterhq.ottermap.fabric121.render.MinimapHud
import com.otterhq.ottermap.fabric121.render.TextureStore
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.world.level.storage.LevelResource
import java.nio.file.Path

object OtterMapClient : ClientModInitializer {
    @Volatile
    var activeServerId: String = "default"
        private set

    lateinit var backend: MapBackend
        private set

    lateinit var textureStore: TextureStore
        private set

    lateinit var captureScheduler: CaptureScheduler
        private set

    override fun onInitializeClient() {
        val loader = FabricLoader.getInstance()
        val host = object : PlatformHost {
            override val gameDir: Path = loader.gameDir
            override val configDir: Path = loader.configDir
            override fun currentServerId(): String = activeServerId
            override fun currentDimension(): DimensionId {
                val level = Minecraft.getInstance().level ?: return DimensionId.OVERWORLD
                return DimensionId.normalize(level.dimension().location().toString())
            }
            override fun warn(message: String) = OtterMapMod.LOGGER.warn(message)
            override fun info(message: String) = OtterMapMod.LOGGER.info(message)
        }

        val transport = SharingTransport()
        backend = MapBackend(host, transport, BlockColors::resolveRegistryColor)
        textureStore = TextureStore()
        captureScheduler = CaptureScheduler(backend) { activeServerId }

        KeyBindings.register()
        captureScheduler.registerEvents()
        MinimapHud.register()
        transport.registerReceiver { backend.shareController.handleIncoming(it) }
        OtterMapCommands.register()

        ClientPlayConnectionEvents.JOIN.register { _, _, client ->
            activeServerId = resolveServerId(client)
            captureScheduler.resetSession()
            backend.onWorldJoin(activeServerId)
        }

        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            captureScheduler.resetSession()
            backend.onWorldDisconnect()
            activeServerId = "default"
        }

        Runtime.getRuntime().addShutdownHook(Thread(::shutdownAll, "stitchmap-shutdown"))
        OtterMapMod.LOGGER.info("Stitchmap client initialized (MC 1.21.4).")
    }

    private fun resolveServerId(client: Minecraft): String {
        val entry = client.currentServer
        if (entry != null && entry.ip.isNotBlank()) {
            return sanitizeId(entry.ip)
        }
        val integrated = client.singleplayerServer
        if (integrated != null) {
            val name = integrated.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().fileName
            if (name != null) return sanitizeId("sp_$name")
        }
        return "default"
    }

    private fun shutdownAll() {
        captureScheduler.shutdown()
        backend.shutdown()
    }
}

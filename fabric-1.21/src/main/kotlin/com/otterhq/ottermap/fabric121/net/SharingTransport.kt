package com.otterhq.ottermap.fabric121.net

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.sharing.ShareMessage
import com.otterhq.ottermap.core.sharing.ShareTransport
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

class SharingTransport : ShareTransport {
    fun registerReceiver(onMessage: (ShareMessage) -> Unit) {
        ClientPlayNetworking.registerGlobalReceiver(MapPayload.TYPE) { payload, context ->
            context.client().execute {
                onMessage(ShareMessage.fromWire(payload.packet))
            }
        }
    }

    override fun canSend(): Boolean = ClientPlayNetworking.canSend(MapPayload.TYPE)

    override fun send(message: ShareMessage) {
        ClientPlayNetworking.send(MapPayload(message.toWire()))
    }

    override fun currentDimension(): DimensionId {
        val level = Minecraft.getInstance().level ?: return DimensionId.OVERWORLD
        return DimensionId.normalize(level.dimension().location().toString())
    }

    override fun notifyUser(message: String) {
        val player = Minecraft.getInstance().player ?: return
        player.displayClientMessage(Component.literal("§b[Stitchmap] §r$message"), false)
    }

    override fun runOnMainThread(action: () -> Unit) {
        Minecraft.getInstance().execute(action)
    }
}

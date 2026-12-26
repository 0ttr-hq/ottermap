package com.otterhq.ottermap.fabric26

import com.otterhq.ottermap.core.sharing.ShareMessageKind
import com.otterhq.ottermap.core.sharing.WireSharePacket
import com.otterhq.ottermap.fabric26.net.MapPayload
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object OtterMapMod : ModInitializer {
    const val MOD_ID = "stitchmap"
    val LOGGER: Logger = LoggerFactory.getLogger(MOD_ID)

    override fun onInitialize() {
        PayloadTypeRegistry.serverboundPlay().register(MapPayload.TYPE, MapPayload.CODEC)
        PayloadTypeRegistry.clientboundPlay().register(MapPayload.TYPE, MapPayload.CODEC)

        ServerPlayNetworking.registerGlobalReceiver(MapPayload.TYPE) { payload, context ->
            val sender = context.player()
            val pkt = payload.packet
            val targetName = pkt.peerName
            context.server().execute {
                val target = context.server().playerList.getPlayerByName(targetName)
                if (target == null) {
                    val msg = "Player is not online: $targetName".encodeToByteArray()
                    ServerPlayNetworking.send(
                        sender,
                        MapPayload(WireSharePacket(ShareMessageKind.ERROR, targetName, pkt.dimension, 0, 0, msg))
                    )
                    return@execute
                }
                val relayed = MapPayload(
                    pkt.copy(peerName = sender.scoreboardName)
                )
                if (ServerPlayNetworking.canSend(target, MapPayload.TYPE)) {
                    ServerPlayNetworking.send(target, relayed)
                } else {
                    val msg = "Peer does not have Stitchmap installed.".encodeToByteArray()
                    ServerPlayNetworking.send(
                        sender,
                        MapPayload(WireSharePacket(ShareMessageKind.ERROR, targetName, pkt.dimension, 0, 0, msg))
                    )
                }
            }
        }

        LOGGER.info("Stitchmap initialized (MC 26.4).")
    }
}

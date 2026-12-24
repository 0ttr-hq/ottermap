package com.otterhq.ottermap;

import com.otterhq.ottermap.sharing.MapPayload;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.network.ServerPlayerEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;

/**
 * Common entrypoint for OtterMap. Registers custom sharing payload channels and relays
 * player-to-player sync packets with verified sender identity.
 */
public final class OtterMap implements ModInitializer {
    public static final String MOD_ID = "ottermap";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        PayloadTypeRegistry.playC2S().register(MapPayload.ID, MapPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapPayload.ID, MapPayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(MapPayload.ID, (payload, context) -> {
            ServerPlayerEntity sender = context.player();
            String targetName = payload.peerName();
            context.server().execute(() -> {
                ServerPlayerEntity target = context.server().getPlayerManager().getPlayer(targetName);
                if (target == null) {
                    byte[] msg = ("Player is not online: " + targetName).getBytes(StandardCharsets.UTF_8);
                    ServerPlayNetworking.send(sender, new MapPayload(
                            MapPayload.MessageType.ERROR, targetName, payload.dimension(), 0, 0, msg));
                    return;
                }
                MapPayload relayed = new MapPayload(
                        payload.type(),
                        sender.getGameProfile().getName(),
                        payload.dimension(),
                        payload.sequence(),
                        payload.total(),
                        payload.data()
                );
                if (ServerPlayNetworking.canSend(target, MapPayload.ID)) {
                    ServerPlayNetworking.send(target, relayed);
                } else {
                    byte[] msg = ("Peer does not have OtterMap installed.").getBytes(StandardCharsets.UTF_8);
                    ServerPlayNetworking.send(sender, new MapPayload(
                            MapPayload.MessageType.ERROR, targetName, payload.dimension(), 0, 0, msg));
                }
            });
        });

        LOGGER.info("OtterMap initialized.");
    }
}

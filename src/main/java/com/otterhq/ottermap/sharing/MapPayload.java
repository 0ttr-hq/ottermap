package com.otterhq.ottermap.sharing;

import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/**
 * Custom Fabric networking payload used for peer-to-peer map synchronization between players.
 * Both C2S and S2C share this record; the server relays packets to the named target player
 * while overwriting {@code peerName} with the verified sender username.
 */
public record MapPayload(
        MessageType type,
        String peerName,
        String dimension,
        int sequence,
        int total,
        byte[] data
) implements CustomPayload {
    public static final int MAX_DATA_BYTES = 28 * 1024;
    public static final Id<MapPayload> ID = new Id<>(Identifier.of("ottermap", "map_sync"));
    public static final PacketCodec<RegistryByteBuf, MapPayload> CODEC =
            PacketCodec.of(MapPayload::write, MapPayload::read);

    public MapPayload {
        if (type == null) {
            throw new IllegalArgumentException("MessageType must not be null");
        }
        peerName = peerName == null ? "" : peerName;
        dimension = dimension == null ? "" : dimension;
        data = data == null ? new byte[0] : data;
        if (data.length > MAX_DATA_BYTES) {
            throw new IllegalArgumentException("MapPayload exceeds max size: " + data.length);
        }
    }

    public enum MessageType {
        SHARE_REQUEST,
        SHARE_ACCEPT,
        SHARE_DENY,
        MANIFEST,
        CHUNK_BATCH,
        SYNC_COMPLETE,
        ERROR
    }

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }

    private void write(RegistryByteBuf buf) {
        buf.writeByte(type.ordinal());
        buf.writeString(peerName, 128);
        buf.writeString(dimension, 128);
        buf.writeVarInt(sequence);
        buf.writeVarInt(total);
        buf.writeVarInt(data.length);
        if (data.length > 0) {
            buf.writeBytes(data);
        }
    }

    private static MapPayload read(RegistryByteBuf buf) {
        int ordinal = buf.readUnsignedByte();
        MessageType[] values = MessageType.values();
        MessageType type = ordinal < values.length ? values[ordinal] : MessageType.ERROR;
        String peerName = buf.readString(128);
        String dimension = buf.readString(128);
        int sequence = buf.readVarInt();
        int total = buf.readVarInt();
        int dataLen = buf.readVarInt();
        if (dataLen < 0 || dataLen > MAX_DATA_BYTES) {
            throw new IllegalArgumentException("Invalid MapPayload byte length: " + dataLen);
        }
        byte[] data = new byte[dataLen];
        if (dataLen > 0) {
            buf.readBytes(data);
        }
        return new MapPayload(type, peerName, dimension, sequence, total, data);
    }
}

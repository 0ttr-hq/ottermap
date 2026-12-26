package com.otterhq.ottermap.fabric121.net

import com.otterhq.ottermap.core.sharing.ShareMessageKind
import com.otterhq.ottermap.core.sharing.WireSharePacket
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.ResourceLocation

data class MapPayload(val packet: WireSharePacket) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<MapPayload> = TYPE

    private fun write(buf: RegistryFriendlyByteBuf) {
        buf.writeByte(packet.kind.ordinal)
        buf.writeUtf(packet.peerName, WireSharePacket.MAX_STRING_LENGTH)
        buf.writeUtf(packet.dimension, WireSharePacket.MAX_STRING_LENGTH)
        buf.writeVarInt(packet.sequence)
        buf.writeVarInt(packet.total)
        buf.writeVarInt(packet.data.size)
        if (packet.data.isNotEmpty()) {
            buf.writeBytes(packet.data)
        }
    }

    companion object {
        val TYPE: CustomPacketPayload.Type<MapPayload> =
            CustomPacketPayload.Type(ResourceLocation.fromNamespaceAndPath("stitchmap", "map_sync"))

        val CODEC: StreamCodec<RegistryFriendlyByteBuf, MapPayload> =
            StreamCodec.ofMember({ payload, buf -> payload.write(buf) }, ::read)

        private fun read(buf: RegistryFriendlyByteBuf): MapPayload {
            val kind = ShareMessageKind.fromOrdinal(buf.readUnsignedByte().toInt())
            val peerName = buf.readUtf(WireSharePacket.MAX_STRING_LENGTH)
            val dimension = buf.readUtf(WireSharePacket.MAX_STRING_LENGTH)
            val sequence = buf.readVarInt()
            val total = buf.readVarInt()
            val dataLen = buf.readVarInt()
            require(dataLen in 0..WireSharePacket.MAX_DATA_BYTES) {
                "Invalid MapPayload byte length: $dataLen"
            }
            val data = ByteArray(dataLen)
            if (dataLen > 0) {
                buf.readBytes(data)
            }
            return MapPayload(WireSharePacket(kind, peerName, dimension, sequence, total, data))
        }
    }
}

package com.otterhq.ottermap.core.sharing

import com.otterhq.ottermap.core.model.DimensionId

enum class ShareMessageKind {
    SHARE_REQUEST,
    SHARE_ACCEPT,
    SHARE_DENY,
    MANIFEST,
    CHUNK_BATCH,
    SYNC_COMPLETE,
    ERROR;

    companion object {
        fun fromOrdinal(ordinal: Int): ShareMessageKind =
            entries.getOrElse(ordinal) { ERROR }
    }
}

data class WireSharePacket(
    val kind: ShareMessageKind,
    val peerName: String,
    val dimension: String,
    val sequence: Int,
    val total: Int,
    val data: ByteArray = ByteArray(0)
) {
    init {
        require(data.size <= MAX_DATA_BYTES) { "Share packet exceeds max size: ${data.size}" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireSharePacket) return false
        return kind == other.kind &&
            peerName == other.peerName &&
            dimension == other.dimension &&
            sequence == other.sequence &&
            total == other.total &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + peerName.hashCode()
        result = 31 * result + dimension.hashCode()
        result = 31 * result + sequence
        result = 31 * result + total
        result = 31 * result + data.contentHashCode()
        return result
    }

    companion object {
        const val MAX_DATA_BYTES = 28 * 1024
        const val MAX_STRING_LENGTH = 128
    }
}

sealed interface ShareMessage {
    val peerName: String
    val dimension: DimensionId

    data class Request(override val peerName: String, override val dimension: DimensionId) : ShareMessage
    data class Accept(override val peerName: String, override val dimension: DimensionId) : ShareMessage
    data class Deny(override val peerName: String, override val dimension: DimensionId) : ShareMessage
    data class ManifestFrame(
        override val peerName: String,
        override val dimension: DimensionId,
        val sequence: Int,
        val total: Int,
        val data: ByteArray
    ) : ShareMessage
    data class ChunkBatch(
        override val peerName: String,
        override val dimension: DimensionId,
        val sequence: Int,
        val data: ByteArray
    ) : ShareMessage
    data class SyncComplete(
        override val peerName: String,
        override val dimension: DimensionId,
        val sequence: Int,
        val total: Int
    ) : ShareMessage
    data class Error(
        override val peerName: String,
        override val dimension: DimensionId,
        val message: String
    ) : ShareMessage

    fun toWire(): WireSharePacket = when (this) {
        is Request -> WireSharePacket(ShareMessageKind.SHARE_REQUEST, peerName, dimension.value, 0, 1)
        is Accept -> WireSharePacket(ShareMessageKind.SHARE_ACCEPT, peerName, dimension.value, 0, 1)
        is Deny -> WireSharePacket(ShareMessageKind.SHARE_DENY, peerName, dimension.value, 0, 1)
        is ManifestFrame -> WireSharePacket(ShareMessageKind.MANIFEST, peerName, dimension.value, sequence, total, data)
        is ChunkBatch -> WireSharePacket(ShareMessageKind.CHUNK_BATCH, peerName, dimension.value, sequence, 0, data)
        is SyncComplete -> WireSharePacket(ShareMessageKind.SYNC_COMPLETE, peerName, dimension.value, sequence, total)
        is Error -> WireSharePacket(
            ShareMessageKind.ERROR,
            peerName,
            dimension.value,
            0,
            0,
            message.encodeToByteArray().let {
                if (it.size <= WireSharePacket.MAX_DATA_BYTES) it else it.copyOf(WireSharePacket.MAX_DATA_BYTES)
            }
        )
    }

    companion object {
        fun fromWire(packet: WireSharePacket): ShareMessage {
            val dim = DimensionId.normalize(packet.dimension)
            return when (packet.kind) {
                ShareMessageKind.SHARE_REQUEST -> Request(packet.peerName, dim)
                ShareMessageKind.SHARE_ACCEPT -> Accept(packet.peerName, dim)
                ShareMessageKind.SHARE_DENY -> Deny(packet.peerName, dim)
                ShareMessageKind.MANIFEST -> ManifestFrame(packet.peerName, dim, packet.sequence, packet.total, packet.data)
                ShareMessageKind.CHUNK_BATCH -> ChunkBatch(packet.peerName, dim, packet.sequence, packet.data)
                ShareMessageKind.SYNC_COMPLETE -> SyncComplete(packet.peerName, dim, packet.sequence, packet.total)
                ShareMessageKind.ERROR -> Error(
                    packet.peerName,
                    dim,
                    if (packet.data.isNotEmpty()) packet.data.decodeToString() else "Unknown error"
                )
            }
        }
    }
}

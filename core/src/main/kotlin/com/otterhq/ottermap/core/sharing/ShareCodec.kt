package com.otterhq.ottermap.core.sharing

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.storage.Lz4Codec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

object ShareCodec {
    fun encodeManifest(manifest: Map<ChunkCoord, Long>): ByteArray {
        val baos = ByteArrayOutputStream(manifest.size * 16 + 4)
        DataOutputStream(baos).use { out ->
            out.writeInt(manifest.size)
            for ((coord, ts) in manifest) {
                out.writeLong(coord.packed)
                out.writeLong(ts)
            }
        }
        return Lz4Codec.compressWithLength(baos.toByteArray())
    }

    fun decodeManifest(compressed: ByteArray): Map<ChunkCoord, Long> {
        val raw = try {
            Lz4Codec.decompressWithLength(compressed)
        } catch (ex: IllegalArgumentException) {
            throw IOException("Corrupt manifest payload", ex)
        }
        val manifest = HashMap<ChunkCoord, Long>()
        DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val count = input.readInt()
            if (count !in 0..2_000_000) throw IOException("Invalid manifest count: $count")
            repeat(count) {
                val packed = input.readLong()
                val ts = input.readLong()
                manifest[ChunkCoord(packed)] = ts
            }
        }
        return manifest
    }

    fun encodeBatch(blobs: List<ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream(Fragmenter.FRAME_SIZE)
        DataOutputStream(baos).use { out ->
            out.writeInt(blobs.size)
            for (blob in blobs) {
                out.writeInt(blob.size)
                out.write(blob)
            }
        }
        return baos.toByteArray()
    }

    fun decodeBatch(raw: ByteArray): List<ChunkSnapshot> {
        val chunks = ArrayList<ChunkSnapshot>()
        DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val count = input.readInt()
            if (count !in 0..1024) throw IOException("Invalid chunk batch count: $count")
            repeat(count) {
                val len = input.readInt()
                if (len !in 1..WireSharePacket.MAX_DATA_BYTES) {
                    throw IOException("Invalid chunk blob size: $len")
                }
                val compressed = ByteArray(len)
                input.readFully(compressed)
                chunks.add(ChunkSnapshot.fromCompressedBytes(compressed))
            }
        }
        return chunks
    }
}

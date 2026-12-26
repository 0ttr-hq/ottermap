package com.otterhq.ottermap.core.model

import com.otterhq.ottermap.core.storage.Lz4Codec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.CRC32

/**
 * Immutable 16x16 chunk snapshot with palette-encoded blocks, heightmap, 4x4 biome grid,
 * block light levels, optional precomputed ARGB colors, and CRC32 integrity verification.
 * Preserves exact OMAP v1 binary serialization compatibility.
 */
class ChunkSnapshot(
    val coord: ChunkCoord,
    val timestamp: Long,
    blockPalette: List<String>,
    blockIndices: ShortArray,
    heightmap: ShortArray,
    biomePalette: List<String>,
    biomeIndices: ShortArray,
    blockLight: ByteArray,
    colors: IntArray?
) {
    val blockPalette: List<String> = blockPalette.toList()
    private val blockIndices: ShortArray = blockIndices.copyOf()
    private val heightmap: ShortArray = heightmap.copyOf()
    val biomePalette: List<String> = biomePalette.toList()
    private val biomeIndices: ShortArray = biomeIndices.copyOf()
    private val blockLight: ByteArray = blockLight.copyOf()
    private val colors: IntArray? = colors?.copyOf()

    init {
        require(this.blockPalette.isNotEmpty()) { "Block palette must not be empty" }
        require(this.biomePalette.isNotEmpty()) { "Biome palette must not be empty" }
        require(this.blockIndices.size == COLUMN_COUNT) { "Block indices must have length $COLUMN_COUNT" }
        require(this.heightmap.size == COLUMN_COUNT) { "Heightmap must have length $COLUMN_COUNT" }
        require(this.biomeIndices.size == BIOME_COUNT) { "Biome indices must have length $BIOME_COUNT" }
        require(this.blockLight.size == COLUMN_COUNT) { "Block light must have length $COLUMN_COUNT" }
        require(this.colors == null || this.colors.size == COLUMN_COUNT) {
            "Colors must have length $COLUMN_COUNT"
        }
    }

    val chunkX: Int get() = coord.x
    val chunkZ: Int get() = coord.z
    val region: RegionCoord get() = coord.region
    val localX: Int get() = coord.localX
    val localZ: Int get() = coord.localZ
    val localIndex: Int get() = coord.localIndex
    val hasColors: Boolean get() = colors != null

    fun blockId(x: Int, z: Int): String {
        val idx = blockIndices[columnIndex(x, z)].toInt() and 0xFFFF
        return blockPalette.getOrElse(idx) { DEFAULT_BLOCK }
    }

    fun height(x: Int, z: Int): Int = heightmap[columnIndex(x, z)].toInt()

    fun biomeId(x: Int, z: Int): String {
        val bIdx = ((z ushr 2) shl 2) or (x ushr 2)
        val paletteIdx = biomeIndices[bIdx].toInt() and 0xFFFF
        return biomePalette.getOrElse(paletteIdx) { DEFAULT_BIOME }
    }

    fun blockLight(x: Int, z: Int): Int = blockLight[columnIndex(x, z)].toInt() and 0x0F

    fun color(x: Int, z: Int): Argb {
        val arr = colors ?: return Argb.TRANSPARENT
        return Argb(arr[columnIndex(x, z)])
    }

    fun withTimestamp(newTimestamp: Long): ChunkSnapshot = ChunkSnapshot(
        coord = coord,
        timestamp = newTimestamp,
        blockPalette = blockPalette,
        blockIndices = blockIndices,
        heightmap = heightmap,
        biomePalette = biomePalette,
        biomeIndices = biomeIndices,
        blockLight = blockLight,
        colors = colors
    )

    fun contentEquals(other: ChunkSnapshot?): Boolean {
        if (other == null) return false
        return coord == other.coord &&
            blockPalette == other.blockPalette &&
            blockIndices.contentEquals(other.blockIndices) &&
            heightmap.contentEquals(other.heightmap) &&
            biomePalette == other.biomePalette &&
            biomeIndices.contentEquals(other.biomeIndices) &&
            blockLight.contentEquals(other.blockLight) &&
            when {
                colors == null && other.colors == null -> true
                colors != null && other.colors != null -> colors.contentEquals(other.colors)
                else -> false
            }
    }

    fun toBytes(): ByteArray {
        val payloadOut = ByteArrayOutputStream(2048)
        DataOutputStream(payloadOut).use { out ->
            out.writeByte(FORMAT_VERSION)
            out.writeInt(coord.x)
            out.writeInt(coord.z)
            out.writeLong(timestamp)

            out.writeShort(blockPalette.size)
            for (blockId in blockPalette) writeUtfString(out, blockId)
            for (index in blockIndices) out.writeShort(index.toInt())

            for (height in heightmap) out.writeShort(height.toInt())

            out.writeShort(biomePalette.size)
            for (biomeId in biomePalette) writeUtfString(out, biomeId)
            for (index in biomeIndices) out.writeShort(index.toInt())

            out.write(blockLight)

            val colorArr = colors
            if (colorArr != null) {
                out.writeBoolean(true)
                for (c in colorArr) out.writeInt(c)
            } else {
                out.writeBoolean(false)
            }
        }

        val payload = payloadOut.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val result = payload.copyOf(payload.size + 4)
        result[payload.size] = ((crc ushr 24) and 0xFF).toByte()
        result[payload.size + 1] = ((crc ushr 16) and 0xFF).toByte()
        result[payload.size + 2] = ((crc ushr 8) and 0xFF).toByte()
        result[payload.size + 3] = (crc and 0xFF).toByte()
        return result
    }

    fun toCompressedBytes(): ByteArray = Lz4Codec.compressWithLength(toBytes())

    class Builder(private val coord: ChunkCoord) {
        var timestamp: Long = System.currentTimeMillis()
        private val blockPalette = ArrayList<String>()
        private val blockLookup = HashMap<String, Short>()
        private val blockIndices = ShortArray(COLUMN_COUNT)
        private val heightmap = ShortArray(COLUMN_COUNT)
        private val biomePalette = ArrayList<String>()
        private val biomeLookup = HashMap<String, Short>()
        private val biomeIndices = ShortArray(BIOME_COUNT)
        private val blockLight = ByteArray(COLUMN_COUNT)
        private var colors: IntArray? = null

        init {
            val airIdx = registerBlock(DEFAULT_BLOCK)
            blockIndices.fill(airIdx)
            val plainsIdx = registerBiome(DEFAULT_BIOME)
            biomeIndices.fill(plainsIdx)
        }

        fun setColumn(x: Int, z: Int, blockId: String?, height: Int, light: Int, argb: Argb = Argb.TRANSPARENT) {
            val idx = columnIndex(x, z)
            blockIndices[idx] = registerBlock(blockId ?: DEFAULT_BLOCK)
            heightmap[idx] = height.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            blockLight[idx] = light.coerceIn(0, 15).toByte()
            if (argb.value != 0) {
                val arr = colors ?: IntArray(COLUMN_COUNT).also { colors = it }
                arr[idx] = argb.value
            }
        }

        fun setBiome(bx: Int, bz: Int, biomeId: String?) {
            require(bx in 0 until BIOME_GRID_SIZE && bz in 0 until BIOME_GRID_SIZE) {
                "Biome cell out of bounds: ($bx, $bz)"
            }
            biomeIndices[(bz shl 2) or bx] = registerBiome(biomeId ?: DEFAULT_BIOME)
        }

        fun fillBiome(biomeId: String?) {
            biomeIndices.fill(registerBiome(biomeId ?: DEFAULT_BIOME))
        }

        fun build(): ChunkSnapshot = ChunkSnapshot(
            coord = coord,
            timestamp = timestamp,
            blockPalette = blockPalette,
            blockIndices = blockIndices,
            heightmap = heightmap,
            biomePalette = biomePalette,
            biomeIndices = biomeIndices,
            blockLight = blockLight,
            colors = colors
        )

        private fun registerBlock(id: String): Short =
            blockLookup.getOrPut(id) {
                val next = blockPalette.size.toShort()
                blockPalette.add(id)
                next
            }

        private fun registerBiome(id: String): Short =
            biomeLookup.getOrPut(id) {
                val next = biomePalette.size.toShort()
                biomePalette.add(id)
                next
            }
    }

    companion object {
        const val SIZE = 16
        const val COLUMN_COUNT = SIZE * SIZE
        const val BIOME_GRID_SIZE = 4
        const val BIOME_COUNT = BIOME_GRID_SIZE * BIOME_GRID_SIZE
        const val FORMAT_VERSION = 1
        const val DEFAULT_BLOCK = "minecraft:air"
        const val DEFAULT_BIOME = "minecraft:plains"
        private const val MAX_STRING_BYTES = 1024

        inline fun build(coord: ChunkCoord, block: Builder.() -> Unit): ChunkSnapshot =
            Builder(coord).apply(block).build()

        fun columnIndex(x: Int, z: Int): Int {
            require(x in 0 until SIZE && z in 0 until SIZE) {
                "Column out of bounds: ($x, $z)"
            }
            return (z shl 4) or x
        }

        fun fromBytes(raw: ByteArray): ChunkSnapshot {
            if (raw.size < 5) throw IOException("Chunk payload too short")
            val payloadLen = raw.size - 4
            val storedChecksum = ((raw[payloadLen].toInt() and 0xFF) shl 24) or
                ((raw[payloadLen + 1].toInt() and 0xFF) shl 16) or
                ((raw[payloadLen + 2].toInt() and 0xFF) shl 8) or
                (raw[payloadLen + 3].toInt() and 0xFF)
            val computedChecksum = CRC32().apply { update(raw, 0, payloadLen) }.value.toInt()
            if (storedChecksum != computedChecksum) {
                throw IOException(
                    "Chunk CRC32 mismatch: expected ${storedChecksum.toUInt().toString(16)}, " +
                        "got ${computedChecksum.toUInt().toString(16)}"
                )
            }

            ByteArrayInputStream(raw, 0, payloadLen).use { bais ->
                DataInputStream(bais).use { input ->
                    val version = input.readUnsignedByte()
                    if (version != FORMAT_VERSION) {
                        throw IOException("Unsupported chunk format version: $version")
                    }
                    val coord = ChunkCoord(input.readInt(), input.readInt())
                    val timestamp = input.readLong()

                    val blockPaletteSize = input.readUnsignedShort()
                    if (blockPaletteSize == 0 || blockPaletteSize > 4096) {
                        throw IOException("Invalid block palette size: $blockPaletteSize")
                    }
                    val blockPalette = List(blockPaletteSize) { readUtfString(input) }
                    val blockIndices = ShortArray(COLUMN_COUNT) {
                        val idx = input.readShort()
                        if ((idx.toInt() and 0xFFFF) >= blockPaletteSize) {
                            throw IOException("Block palette index out of bounds: $idx")
                        }
                        idx
                    }

                    val heightmap = ShortArray(COLUMN_COUNT) { input.readShort() }

                    val biomePaletteSize = input.readUnsignedShort()
                    if (biomePaletteSize == 0 || biomePaletteSize > 1024) {
                        throw IOException("Invalid biome palette size: $biomePaletteSize")
                    }
                    val biomePalette = List(biomePaletteSize) { readUtfString(input) }
                    val biomeIndices = ShortArray(BIOME_COUNT) {
                        val idx = input.readShort()
                        if ((idx.toInt() and 0xFFFF) >= biomePaletteSize) {
                            throw IOException("Biome palette index out of bounds: $idx")
                        }
                        idx
                    }

                    val blockLight = ByteArray(COLUMN_COUNT)
                    input.readFully(blockLight)
                    for (i in blockLight.indices) {
                        blockLight[i] = (blockLight[i].toInt() and 0x0F).toByte()
                    }

                    val hasColors = input.readBoolean()
                    val colors = if (hasColors) IntArray(COLUMN_COUNT) { input.readInt() } else null

                    if (bais.available() != 0) {
                        throw IOException("Unexpected trailing bytes in chunk payload: ${bais.available()}")
                    }

                    return ChunkSnapshot(
                        coord = coord,
                        timestamp = timestamp,
                        blockPalette = blockPalette,
                        blockIndices = blockIndices,
                        heightmap = heightmap,
                        biomePalette = biomePalette,
                        biomeIndices = biomeIndices,
                        blockLight = blockLight,
                        colors = colors
                    )
                }
            }
        }

        fun fromCompressedBytes(compressed: ByteArray): ChunkSnapshot = try {
            fromBytes(Lz4Codec.decompressWithLength(compressed))
        } catch (ex: IllegalArgumentException) {
            throw IOException("Failed to decompress chunk data", ex)
        }

        private fun writeUtfString(out: DataOutputStream, value: String) {
            val bytes = value.encodeToByteArray()
            if (bytes.size > MAX_STRING_BYTES) {
                throw IOException("Identifier string too long: ${bytes.size}")
            }
            out.writeShort(bytes.size)
            out.write(bytes)
        }

        private fun readUtfString(input: DataInputStream): String {
            val len = input.readUnsignedShort()
            if (len > MAX_STRING_BYTES) {
                throw IOException("Identifier string too long: $len")
            }
            val bytes = ByteArray(len)
            input.readFully(bytes)
            return bytes.decodeToString()
        }
    }
}

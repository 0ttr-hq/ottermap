package com.otterhq.ottermap.core.sharing

import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.MergeEngine
import com.otterhq.ottermap.core.storage.MergeResult
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.inputStream
import kotlin.io.path.outputStream

/**
 * Out-of-band export and import for `.stitchmap-export` (OMEX v1) archives.
 */
object ExportImport {
    val MAGIC = byteArrayOf('O'.code.toByte(), 'M'.code.toByte(), 'E'.code.toByte(), 'X'.code.toByte())
    const val FORMAT_VERSION = 1
    const val EXTENSION = ".stitchmap-export"

    fun exportDimension(
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        outputFile: Path
    ): Int {
        val allChunks = storage.listRegions(serverId, dimension)
            .flatMap { region -> storage.getRegionChunks(serverId, dimension, region) }
        return writeArchive(dimension, allChunks, outputFile)
    }

    fun exportRegions(
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        minRegionX: Int,
        minRegionZ: Int,
        maxRegionX: Int,
        maxRegionZ: Int,
        outputFile: Path
    ): Int {
        val loX = minOf(minRegionX, maxRegionX)
        val hiX = maxOf(minRegionX, maxRegionX)
        val loZ = minOf(minRegionZ, maxRegionZ)
        val hiZ = maxOf(minRegionZ, maxRegionZ)
        val selected = buildList {
            for (rz in loZ..hiZ) {
                for (rx in loX..hiX) {
                    addAll(storage.getRegionChunks(serverId, dimension, RegionCoord(rx, rz)))
                }
            }
        }
        return writeArchive(dimension, selected, outputFile)
    }

    fun readExportDimension(inputFile: Path): DimensionId =
        DataInputStream(inputFile.inputStream()).use { input ->
            validateHeader(input)
            DimensionId.normalize(readUtfString(input))
        }

    fun importFile(
        storage: MapStorage,
        serverId: String,
        overrideDimension: DimensionId?,
        inputFile: Path
    ): MergeResult {
        val chunks = ArrayList<ChunkSnapshot>()
        val targetDim: DimensionId
        DataInputStream(inputFile.inputStream()).use { input ->
            validateHeader(input)
            val fileDim = DimensionId.normalize(readUtfString(input))
            input.readLong() // exportedAt timestamp
            targetDim = overrideDimension ?: fileDim

            val chunkCount = input.readInt()
            if (chunkCount < 0) throw IOException("Invalid export chunk count: $chunkCount")
            repeat(chunkCount) {
                val len = input.readInt()
                if (len !in 1..(16 * 1024 * 1024)) {
                    throw IOException("Invalid exported chunk blob size: $len")
                }
                val compressed = ByteArray(len)
                input.readFully(compressed)
                chunks.add(ChunkSnapshot.fromCompressedBytes(compressed))
            }
        }
        return MergeEngine.mergeChunks(storage, serverId, targetDim, chunks)
    }

    private fun writeArchive(dimension: DimensionId, chunks: List<ChunkSnapshot>, outputFile: Path): Int {
        outputFile.parent?.createDirectories()
        DataOutputStream(outputFile.outputStream()).use { out ->
            out.write(MAGIC)
            out.writeInt(FORMAT_VERSION)
            writeUtfString(out, dimension.value)
            out.writeLong(System.currentTimeMillis())
            out.writeInt(chunks.size)
            for (chunk in chunks) {
                val compressed = chunk.toCompressedBytes()
                out.writeInt(compressed.size)
                out.write(compressed)
            }
        }
        return chunks.size
    }

    private fun validateHeader(input: DataInputStream) {
        val magic = ByteArray(4)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) {
            throw IOException("Invalid export file magic (expected OMEX)")
        }
        val version = input.readInt()
        if (version != FORMAT_VERSION) {
            throw IOException("Unsupported export format version: $version")
        }
    }

    private fun writeUtfString(out: DataOutputStream, value: String) {
        val bytes = value.encodeToByteArray()
        out.writeShort(bytes.size)
        out.write(bytes)
    }

    private fun readUtfString(input: DataInputStream): String {
        val len = input.readUnsignedShort()
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return bytes.decodeToString()
    }
}

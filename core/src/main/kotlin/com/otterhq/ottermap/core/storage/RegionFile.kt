package com.otterhq.ottermap.core.storage

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.RegionCoord
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.moveTo

/**
 * Thread-safe OMAP v1 binary region file storing up to 32x32 LZ4-compressed chunk snapshots.
 *
 * Layout:
 * - Header (16 bytes): magic "OMAP", int version (1), int chunkCount, int flags (0)
 * - Chunk table (1024 x 16 bytes): int offset, int size, long timestamp
 * - Chunk data (offset >= 16400): LZ4-compressed [ChunkSnapshot] blobs
 */
class RegionFile(val path: Path, val coord: RegionCoord) : AutoCloseable {
    private val lock = ReentrantReadWriteLock()
    private var channel: FileChannel
    private val offsets = IntArray(CHUNK_COUNT)
    private val sizes = IntArray(CHUNK_COUNT)
    private val timestamps = LongArray(CHUNK_COUNT)
    private var count: Int = 0
    private var liveBytes: Long = 0L
    private var closed: Boolean = false

    val regionX: Int get() = coord.x
    val regionZ: Int get() = coord.z

    val chunkCount: Int get() = lock.read { count }

    init {
        path.parent?.createDirectories()
        channel = FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        )
        if (channel.size() == 0L) {
            initializeEmptyFile()
        } else {
            loadHeaderAndTable()
        }
    }

    fun timestamp(localX: Int, localZ: Int): Long {
        val slot = slotIndex(localX, localZ)
        return lock.read {
            if (offsets[slot] <= 0 || sizes[slot] <= 0) 0L else timestamps[slot]
        }
    }

    fun readChunk(localX: Int, localZ: Int): ChunkSnapshot? {
        val slot = slotIndex(localX, localZ)
        return lock.read {
            ensureOpen()
            val offset = offsets[slot]
            val size = sizes[slot]
            if (offset <= 0 || size <= 0) null
            else ChunkSnapshot.fromCompressedBytes(readBytes(offset, size))
        }
    }

    fun writeChunk(chunk: ChunkSnapshot): ChunkSnapshot? {
        val slot = slotIndex(chunk.localX, chunk.localZ)
        val compressed = chunk.toCompressedBytes()
        return lock.write {
            ensureOpen()
            val oldOffset = offsets[slot]
            val oldSize = sizes[slot]
            val previous = if (oldOffset > 0 && oldSize > 0) {
                runCatching { ChunkSnapshot.fromCompressedBytes(readBytes(oldOffset, oldSize)) }.getOrNull()
            } else {
                null
            }
            writeChunkLocked(slot, chunk.timestamp, compressed, oldOffset, oldSize)
            previous
        }
    }

    fun writeChunkIfNewer(chunk: ChunkSnapshot): WriteIfNewerResult {
        val slot = slotIndex(chunk.localX, chunk.localZ)
        val compressed = chunk.toCompressedBytes()
        return lock.write {
            ensureOpen()
            val oldOffset = offsets[slot]
            val oldSize = sizes[slot]
            val existed = oldOffset > 0 && oldSize > 0
            if (existed && chunk.timestamp <= timestamps[slot]) {
                return@write WriteIfNewerResult(MergeOutcome.SKIPPED_OLDER, null)
            }
            val previous = if (existed) {
                runCatching { ChunkSnapshot.fromCompressedBytes(readBytes(oldOffset, oldSize)) }.getOrNull()
            } else {
                null
            }
            writeChunkLocked(slot, chunk.timestamp, compressed, oldOffset, oldSize)
            val outcome = if (existed) MergeOutcome.UPDATED else MergeOutcome.ADDED
            WriteIfNewerResult(outcome, previous)
        }
    }

    fun deleteChunk(localX: Int, localZ: Int): Boolean {
        val slot = slotIndex(localX, localZ)
        return lock.write {
            ensureOpen()
            if (offsets[slot] <= 0 || sizes[slot] <= 0) return@write false
            liveBytes -= sizes[slot]
            offsets[slot] = 0
            sizes[slot] = 0
            timestamps[slot] = 0L
            count--
            writeTableEntry(slot, 0, 0, 0L)
            writeHeader()
            maybeCompactLocked()
            true
        }
    }

    fun manifest(): Map<ChunkCoord, Long> = lock.read {
        val result = HashMap<ChunkCoord, Long>()
        for (i in 0 until CHUNK_COUNT) {
            if (offsets[i] > 0 && sizes[i] > 0) {
                result[coord.chunkAt(i and 31, i ushr 5)] = timestamps[i]
            }
        }
        result
    }

    fun readAllChunks(): List<ChunkSnapshot> = lock.read {
        ensureOpen()
        val chunks = ArrayList<ChunkSnapshot>(count)
        for (i in 0 until CHUNK_COUNT) {
            if (offsets[i] > 0 && sizes[i] > 0) {
                try {
                    chunks.add(ChunkSnapshot.fromCompressedBytes(readBytes(offsets[i], sizes[i])))
                } catch (_: IOException) {
                    // Skip unreadable chunk entries without failing the entire region scan.
                }
            }
        }
        chunks
    }

    fun compact() {
        lock.write {
            ensureOpen()
            compactLocked()
        }
    }

    fun flush() {
        lock.write {
            if (!closed && channel.isOpen) {
                channel.force(true)
            }
        }
    }

    override fun close() {
        lock.write {
            if (!closed) {
                closed = true
                if (channel.isOpen) {
                    channel.close()
                }
            }
        }
    }

    data class WriteIfNewerResult(val outcome: MergeOutcome, val previous: ChunkSnapshot?)

    private fun writeChunkLocked(slot: Int, timestamp: Long, compressed: ByteArray, oldOffset: Int, oldSize: Int) {
        val newSize = compressed.size
        val newOffset = if (oldOffset >= DATA_START && newSize <= oldSize) {
            oldOffset
        } else {
            var appendPos = maxOf(channel.size(), DATA_START.toLong())
            if (appendPos + newSize > Int.MAX_VALUE) {
                compactLocked()
                appendPos = maxOf(channel.size(), DATA_START.toLong())
            }
            if (appendPos + newSize > Int.MAX_VALUE) {
                throw IOException("Region file exceeded 2 GiB offset limit: $path")
            }
            appendPos.toInt()
        }

        writeBufferTo(channel, newOffset.toLong(), ByteBuffer.wrap(compressed))
        if (oldOffset > 0 && oldSize > 0) {
            liveBytes = liveBytes - oldSize + newSize
        } else {
            liveBytes += newSize
            count++
        }
        offsets[slot] = newOffset
        sizes[slot] = newSize
        timestamps[slot] = timestamp

        writeTableEntry(slot, newOffset, newSize, timestamp)
        writeHeader()
        maybeCompactLocked()
    }

    private fun maybeCompactLocked() {
        if (channel.size() > DATA_START + (liveBytes * 2L) + COMPACT_WASTE_THRESHOLD) {
            compactLocked()
        }
    }

    private fun compactLocked() {
        val tempPath = path.resolveSibling("${path.fileName}.tmp")
        val newOffsets = IntArray(CHUNK_COUNT)
        val newSizes = IntArray(CHUNK_COUNT)
        val newTimestamps = LongArray(CHUNK_COUNT)
        var newCount = 0
        var newLiveBytes = 0L

        try {
            FileChannel.open(
                tempPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE
            ).use { tempChannel ->
                var writePos = DATA_START
                for (i in 0 until CHUNK_COUNT) {
                    if (offsets[i] > 0 && sizes[i] > 0) {
                        val blob = readBytes(offsets[i], sizes[i])
                        writeBufferTo(tempChannel, writePos.toLong(), ByteBuffer.wrap(blob))
                        newOffsets[i] = writePos
                        newSizes[i] = blob.size
                        newTimestamps[i] = timestamps[i]
                        writePos += blob.size
                        newLiveBytes += blob.size
                        newCount++
                    }
                }
                writeBufferTo(tempChannel, 0L, buildHeaderBuffer(newCount))

                val tableBuf = ByteBuffer.allocate(TABLE_SIZE)
                for (i in 0 until CHUNK_COUNT) {
                    tableBuf.putInt(newOffsets[i])
                    tableBuf.putInt(newSizes[i])
                    tableBuf.putLong(newTimestamps[i])
                }
                tableBuf.flip()
                writeBufferTo(tempChannel, HEADER_SIZE.toLong(), tableBuf)
                tempChannel.force(true)
            }
        } catch (ex: IOException) {
            tempPath.deleteIfExists()
            throw ex
        }

        channel.close()
        try {
            tempPath.moveTo(path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            tempPath.moveTo(path, StandardCopyOption.REPLACE_EXISTING)
        }
        channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)
        newOffsets.copyInto(offsets)
        newSizes.copyInto(sizes)
        newTimestamps.copyInto(timestamps)
        count = newCount
        liveBytes = newLiveBytes
    }

    private fun initializeEmptyFile() {
        count = 0
        liveBytes = 0L
        offsets.fill(0)
        sizes.fill(0)
        timestamps.fill(0L)
        writeBufferTo(channel, 0L, buildHeaderBuffer(0))
        writeBufferTo(channel, HEADER_SIZE.toLong(), ByteBuffer.allocate(TABLE_SIZE))
    }

    private fun loadHeaderAndTable() {
        val fileSize = channel.size()
        if (fileSize < DATA_START) {
            throw IOException("Corrupt region file (too small): $path")
        }
        val headerBuf = ByteBuffer.allocate(HEADER_SIZE)
        readBufferFrom(channel, 0L, headerBuf)
        headerBuf.flip()

        val magic = ByteArray(4)
        headerBuf.get(magic)
        if (!magic.contentEquals(MAGIC)) {
            throw IOException("Invalid region magic in $path")
        }
        val version = headerBuf.getInt()
        if (version != FORMAT_VERSION) {
            throw IOException("Unsupported region format version $version in $path")
        }
        headerBuf.getInt() // recomputed from table
        headerBuf.getInt() // reserved flags

        val tableBuf = ByteBuffer.allocate(TABLE_SIZE)
        readBufferFrom(channel, HEADER_SIZE.toLong(), tableBuf)
        tableBuf.flip()

        var loadedCount = 0
        var totalLive = 0L
        for (i in 0 until CHUNK_COUNT) {
            val offset = tableBuf.getInt()
            val size = tableBuf.getInt()
            val ts = tableBuf.getLong()
            if (offset >= DATA_START && size > 0 && offset.toLong() + size <= fileSize) {
                offsets[i] = offset
                sizes[i] = size
                timestamps[i] = ts
                loadedCount++
                totalLive += size
            } else {
                offsets[i] = 0
                sizes[i] = 0
                timestamps[i] = 0L
            }
        }
        count = loadedCount
        liveBytes = totalLive
    }

    private fun writeHeader() {
        writeBufferTo(channel, 0L, buildHeaderBuffer(count))
    }

    private fun writeTableEntry(slot: Int, offset: Int, size: Int, timestamp: Long) {
        val entry = ByteBuffer.allocate(TABLE_ENTRY_SIZE).apply {
            putInt(offset)
            putInt(size)
            putLong(timestamp)
            flip()
        }
        writeBufferTo(channel, HEADER_SIZE + slot.toLong() * TABLE_ENTRY_SIZE, entry)
    }

    private fun readBytes(offset: Int, size: Int): ByteArray {
        val buf = ByteBuffer.allocate(size)
        readBufferFrom(channel, offset.toLong(), buf)
        return buf.array()
    }

    private fun ensureOpen() {
        if (closed || !channel.isOpen) {
            throw IOException("RegionFile is closed: $path")
        }
    }

    companion object {
        val MAGIC = byteArrayOf('O'.code.toByte(), 'M'.code.toByte(), 'A'.code.toByte(), 'P'.code.toByte())
        const val FORMAT_VERSION = 1
        const val REGION_SIZE = 32
        const val CHUNK_COUNT = REGION_SIZE * REGION_SIZE
        const val HEADER_SIZE = 16
        const val TABLE_ENTRY_SIZE = 16
        const val TABLE_SIZE = CHUNK_COUNT * TABLE_ENTRY_SIZE
        const val DATA_START = HEADER_SIZE + TABLE_SIZE
        private const val COMPACT_WASTE_THRESHOLD = 65536L

        private fun buildHeaderBuffer(count: Int): ByteBuffer =
            ByteBuffer.allocate(HEADER_SIZE).apply {
                put(MAGIC)
                putInt(FORMAT_VERSION)
                putInt(count)
                putInt(0)
                flip()
            }

        private fun writeBufferTo(ch: FileChannel, position: Long, buf: ByteBuffer) {
            var pos = position
            while (buf.hasRemaining()) {
                val written = ch.write(buf, pos)
                if (written <= 0) {
                    throw IOException("Failed to write bytes to channel at offset $pos")
                }
                pos += written
            }
        }

        private fun readBufferFrom(ch: FileChannel, position: Long, buf: ByteBuffer) {
            var pos = position
            while (buf.hasRemaining()) {
                val read = ch.read(buf, pos)
                if (read < 0) {
                    throw IOException("Unexpected EOF reading channel at offset $pos")
                }
                pos += read
            }
        }

        private fun slotIndex(localX: Int, localZ: Int): Int {
            require(localX in 0 until REGION_SIZE && localZ in 0 until REGION_SIZE) {
                "Local chunk coords out of bounds: ($localX, $localZ)"
            }
            return (localZ shl 5) or localX
        }
    }
}

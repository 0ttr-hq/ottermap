package com.otterhq.ottermap.core.storage

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.RegionCoord
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes

/**
 * Stores chained LZ4-compressed backward binary deltas in
 * `<dimensionDir>/history/h.<rx>.<rz>.stitchmap-hist` (OHST v1).
 */
class HistoryManager(
    enabled: Boolean,
    maxEntriesPerChunk: Int,
    maxAgeDays: Int
) {
    private val fileLocks = ConcurrentHashMap<Path, ReentrantReadWriteLock>()

    @Volatile
    var isEnabled: Boolean = enabled
        private set

    @Volatile
    var maxEntriesPerChunk: Int = maxEntriesPerChunk.coerceAtLeast(0)
        private set

    @Volatile
    var maxAgeDays: Int = maxAgeDays.coerceAtLeast(0)
        private set

    fun updateSettings(enabled: Boolean, maxEntriesPerChunk: Int, maxAgeDays: Int) {
        this.isEnabled = enabled
        this.maxEntriesPerChunk = maxEntriesPerChunk.coerceAtLeast(0)
        this.maxAgeDays = maxAgeDays.coerceAtLeast(0)
    }

    fun recordPreviousVersion(dimensionDir: Path, previous: ChunkSnapshot, current: ChunkSnapshot) {
        if (!isEnabled || maxEntriesPerChunk <= 0 || previous.contentEquals(current)) return

        val compressedDelta = Lz4Codec.compressWithLength(computeDelta(current.toBytes(), previous.toBytes()))
        val localIndex = current.localIndex
        val histFile = historyFilePath(dimensionDir, current.region)

        lockFor(histFile).write {
            val byChunk = loadFileLocked(histFile)
            val entries = byChunk.getOrPut(localIndex) { ArrayList() }
            entries.add(DeltaEntry(localIndex, previous.timestamp, compressedDelta))
            entries.sortBy { it.timestamp }
            pruneChunkEntries(entries, System.currentTimeMillis())
            if (entries.isEmpty()) byChunk.remove(localIndex)
            saveFileLocked(histFile, byChunk)
        }
    }

    fun getHistory(dimensionDir: Path, current: ChunkSnapshot): List<ChunkSnapshot> {
        val histFile = historyFilePath(dimensionDir, current.region)
        if (!histFile.exists()) return emptyList()

        val entries = lockFor(histFile).read {
            loadFileLocked(histFile)[current.localIndex]?.toList().orEmpty()
        }
        if (entries.isEmpty()) return emptyList()

        val result = ArrayList<ChunkSnapshot>(entries.size)
        var cursor = current.toBytes()
        for (i in entries.lastIndex downTo 0) {
            val delta = Lz4Codec.decompressWithLength(entries[i].compressedDelta)
            cursor = applyDelta(cursor, delta)
            result.add(ChunkSnapshot.fromBytes(cursor))
        }
        return result
    }

    fun getHistoryTimestamps(dimensionDir: Path, coord: ChunkCoord): List<Long> {
        val histFile = historyFilePath(dimensionDir, coord.region)
        if (!histFile.exists()) return emptyList()

        return lockFor(histFile).read {
            loadFileLocked(histFile)[coord.localIndex]?.map { it.timestamp }.orEmpty()
        }
    }

    fun pruneRegion(dimensionDir: Path, region: RegionCoord): Int {
        val histFile = historyFilePath(dimensionDir, region)
        if (!histFile.exists()) return 0

        val now = System.currentTimeMillis()
        return lockFor(histFile).write {
            val byChunk = loadFileLocked(histFile)
            var removed = 0
            val emptyKeys = ArrayList<Int>()
            for ((key, list) in byChunk) {
                val before = list.size
                pruneChunkEntries(list, now)
                removed += before - list.size
                if (list.isEmpty()) emptyKeys.add(key)
            }
            for (key in emptyKeys) byChunk.remove(key)
            if (removed > 0) saveFileLocked(histFile, byChunk)
            removed
        }
    }

    fun pruneDimension(dimensionDir: Path): Int {
        val histDir = dimensionDir.resolve(HISTORY_DIR_NAME)
        if (!histDir.isDirectory()) return 0

        var totalRemoved = 0
        for (histFile in histDir.listDirectoryEntries("*.stitchmap-hist")) {
            val parts = histFile.name.split('.')
            if (parts.size == 4 && parts[0] == "h") {
                val rx = parts[1].toIntOrNull()
                val rz = parts[2].toIntOrNull()
                if (rx != null && rz != null) {
                    totalRemoved += pruneRegion(dimensionDir, RegionCoord(rx, rz))
                }
            }
        }
        return totalRemoved
    }

    fun clearHistory(dimensionDir: Path) {
        val histDir = dimensionDir.resolve(HISTORY_DIR_NAME)
        if (!histDir.isDirectory()) return

        for (file in histDir.listDirectoryEntries()) {
            lockFor(file).write {
                file.deleteIfExists()
            }
        }
    }

    private fun pruneChunkEntries(entries: MutableList<DeltaEntry>, nowMillis: Long) {
        if (entries.isEmpty()) return
        if (maxAgeDays > 0) {
            val cutoff = nowMillis - TimeUnit.DAYS.toMillis(maxAgeDays.toLong())
            var removeCount = 0
            while (removeCount < entries.size && entries[removeCount].timestamp < cutoff) {
                removeCount++
            }
            if (removeCount > 0) entries.subList(0, removeCount).clear()
        }
        if (entries.size > maxEntriesPerChunk) {
            entries.subList(0, entries.size - maxEntriesPerChunk).clear()
        }
    }

    private fun loadFileLocked(histFile: Path): LinkedHashMap<Int, MutableList<DeltaEntry>> {
        val byChunk = LinkedHashMap<Int, MutableList<DeltaEntry>>()
        if (!histFile.exists()) return byChunk
        val raw = histFile.readBytes()
        if (raw.size < 12) return byChunk

        DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val magic = ByteArray(4)
            input.readFully(magic)
            if (!magic.contentEquals(MAGIC)) {
                throw IOException("Invalid history magic in $histFile")
            }
            val version = input.readInt()
            if (version != FORMAT_VERSION) {
                throw IOException("Unsupported history format version $version in $histFile")
            }
            val entryCount = input.readInt()
            repeat(entryCount) {
                val localIndex = input.readInt()
                val ts = input.readLong()
                val len = input.readInt()
                if (len < 0 || len > raw.size) {
                    throw IOException("Invalid delta entry length: $len")
                }
                val blob = ByteArray(len)
                input.readFully(blob)
                byChunk.getOrPut(localIndex) { ArrayList() }.add(DeltaEntry(localIndex, ts, blob))
            }
        }
        for (list in byChunk.values) list.sortBy { it.timestamp }
        return byChunk
    }

    private fun saveFileLocked(histFile: Path, byChunk: Map<Int, List<DeltaEntry>>) {
        val totalEntries = byChunk.values.sumOf { it.size }
        if (totalEntries == 0) {
            histFile.deleteIfExists()
            return
        }
        histFile.parent?.createDirectories()
        val temp = histFile.resolveSibling("${histFile.name}.tmp")
        try {
            DataOutputStream(temp.outputStream()).use { out ->
                out.write(MAGIC)
                out.writeInt(FORMAT_VERSION)
                out.writeInt(totalEntries)
                for (list in byChunk.values) {
                    for (entry in list) {
                        out.writeInt(entry.localIndex)
                        out.writeLong(entry.timestamp)
                        out.writeInt(entry.compressedDelta.size)
                        out.write(entry.compressedDelta)
                    }
                }
            }
        } catch (ex: IOException) {
            temp.deleteIfExists()
            throw ex
        }
        try {
            temp.moveTo(histFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            temp.moveTo(histFile, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun lockFor(path: Path): ReentrantReadWriteLock =
        fileLocks.computeIfAbsent(path.toAbsolutePath().normalize()) { ReentrantReadWriteLock() }

    private class DeltaEntry(val localIndex: Int, val timestamp: Long, val compressedDelta: ByteArray)

    companion object {
        val MAGIC = byteArrayOf('O'.code.toByte(), 'H'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte())
        const val FORMAT_VERSION = 1
        private const val HISTORY_DIR_NAME = "history"

        fun historyFilePath(dimensionDir: Path, region: RegionCoord): Path =
            dimensionDir.resolve(HISTORY_DIR_NAME).resolve(region.historyFileName)

        internal fun computeDelta(current: ByteArray, previous: ByteArray): ByteArray {
            val baos = ByteArrayOutputStream(256)
            val runs = ArrayList<Pair<Int, Int>>()
            val maxCommon = minOf(current.size, previous.size)

            var i = 0
            while (i < previous.size) {
                val differs = i >= maxCommon || current[i] != previous[i]
                if (!differs) {
                    i++
                    continue
                }
                val start = i
                while (i < previous.size && (i - start) < 32767) {
                    val d = i >= maxCommon || current[i] != previous[i]
                    if (!d) {
                        var matchRun = 0
                        while (i + matchRun < maxCommon && matchRun < 8 && current[i + matchRun] == previous[i + matchRun]) {
                            matchRun++
                        }
                        if (matchRun >= 8) break
                    }
                    i++
                }
                runs.add(start to (i - start))
            }

            DataOutputStream(baos).use { out ->
                out.writeInt(previous.size)
                out.writeInt(runs.size)
                for ((offset, len) in runs) {
                    out.writeInt(offset)
                    out.writeShort(len)
                    out.write(previous, offset, len)
                }
            }
            return baos.toByteArray()
        }

        internal fun applyDelta(current: ByteArray, delta: ByteArray): ByteArray {
            DataInputStream(ByteArrayInputStream(delta)).use { input ->
                val previousLen = input.readInt()
                if (previousLen !in 0..(16 * 1024 * 1024)) {
                    throw IOException("Invalid delta target length: $previousLen")
                }
                val runCount = input.readInt()
                if (runCount < 0) {
                    throw IOException("Invalid delta run count: $runCount")
                }
                val out = current.copyOf(previousLen)
                repeat(runCount) {
                    val offset = input.readInt()
                    val len = input.readUnsignedShort()
                    if (offset < 0 || offset + len > previousLen) {
                        throw IOException("Delta run out of bounds: offset=$offset, len=$len")
                    }
                    input.readFully(out, offset, len)
                }
                return out
            }
        }
    }
}

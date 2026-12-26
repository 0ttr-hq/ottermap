package com.otterhq.ottermap.core.storage

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.model.sanitizeId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

@Serializable
data class DimensionMetadata(
    val serverId: String = "default",
    val dimension: String = DimensionId.OVERWORLD.value,
    val createdAt: Long = 0L,
    val lastModified: Long = 0L,
    val lastSyncTimestamps: Map<String, Long> = emptyMap()
)

fun interface ChunkUpdateListener {
    fun onChunkUpdated(serverId: String, dimension: DimensionId, coord: ChunkCoord?)
}

/**
 * Thread-safe manager for Stitchmap OMAP v1 region files, JSON metadata, and OHST v1 history.
 */
class MapStorage(
    val rootDir: Path,
    val historyManager: HistoryManager,
    maxOpenRegions: Int = DEFAULT_MAX_OPEN_REGIONS
) : AutoCloseable {
    private val maxOpenRegions = maxOpenRegions.coerceAtLeast(4)
    private val regionsLock = Any()
    private val openRegions = LinkedHashMap<RegionKey, RegionHandle>(32, 0.75f, true)
    private val updateListeners = CopyOnWriteArrayList<ChunkUpdateListener>()

    fun addChunkUpdateListener(listener: ChunkUpdateListener) {
        updateListeners.add(listener)
    }

    fun removeChunkUpdateListener(listener: ChunkUpdateListener) {
        updateListeners.remove(listener)
    }

    fun serverDir(serverId: String): Path = rootDir.resolve(sanitizeId(serverId))

    fun dimensionDir(serverId: String, dimension: DimensionId): Path =
        serverDir(serverId).resolve(dimension.value)

    fun regionsDir(serverId: String, dimension: DimensionId): Path =
        dimensionDir(serverId, dimension).resolve("regions")

    fun saveChunk(serverId: String, dimension: DimensionId, chunk: ChunkSnapshot) {
        val normServer = sanitizeId(serverId)
        val key = RegionKey(normServer, dimension, chunk.region)
        val previous = withRegion(key, createIfMissing = true) { it.writeChunk(chunk) }

        if (previous != null && historyManager.isEnabled) {
            historyManager.recordPreviousVersion(dimensionDir(normServer, dimension), previous, chunk)
        }
        touchMetadata(normServer, dimension, chunk.timestamp)
        notifyChunkUpdated(normServer, dimension, chunk.coord)
    }

    fun saveChunkIfNewer(serverId: String, dimension: DimensionId, chunk: ChunkSnapshot): MergeOutcome {
        val normServer = sanitizeId(serverId)
        val key = RegionKey(normServer, dimension, chunk.region)
        val result = withRegion(key, createIfMissing = true) { it.writeChunkIfNewer(chunk) }
            ?: return MergeOutcome.SKIPPED_OLDER

        if (result.outcome != MergeOutcome.SKIPPED_OLDER) {
            val prev = result.previous
            if (prev != null && historyManager.isEnabled) {
                historyManager.recordPreviousVersion(dimensionDir(normServer, dimension), prev, chunk)
            }
            touchMetadata(normServer, dimension, chunk.timestamp)
            notifyChunkUpdated(normServer, dimension, chunk.coord)
        }
        return result.outcome
    }

    fun getChunk(serverId: String, dimension: DimensionId, coord: ChunkCoord): ChunkSnapshot? {
        val key = RegionKey(sanitizeId(serverId), dimension, coord.region)
        return withRegion(key, createIfMissing = false) { it.readChunk(coord.localX, coord.localZ) }
    }

    fun getChunkTimestamp(serverId: String, dimension: DimensionId, coord: ChunkCoord): Long {
        val key = RegionKey(sanitizeId(serverId), dimension, coord.region)
        return withRegion(key, createIfMissing = false) { it.timestamp(coord.localX, coord.localZ) } ?: 0L
    }

    fun getDimensionManifest(serverId: String, dimension: DimensionId): Map<ChunkCoord, Long> {
        val normServer = sanitizeId(serverId)
        val manifest = HashMap<ChunkCoord, Long>()
        for (region in listRegions(normServer, dimension)) {
            val key = RegionKey(normServer, dimension, region)
            val regionManifest = withRegion(key, createIfMissing = false) { it.manifest() }
            if (regionManifest != null) manifest.putAll(regionManifest)
        }
        return manifest
    }

    fun getRegionChunks(serverId: String, dimension: DimensionId, region: RegionCoord): List<ChunkSnapshot> {
        val key = RegionKey(sanitizeId(serverId), dimension, region)
        return withRegion(key, createIfMissing = false) { it.readAllChunks() }.orEmpty()
    }

    fun listRegions(serverId: String, dimension: DimensionId): List<RegionCoord> {
        val dir = regionsDir(serverId, dimension)
        if (!dir.isDirectory()) return emptyList()
        return dir.listDirectoryEntries().mapNotNull { parseRegionFileName(it.name) }
    }

    fun listDimensions(serverId: String): List<DimensionId> {
        val dir = serverDir(serverId)
        if (!dir.isDirectory()) return emptyList()
        return dir.listDirectoryEntries()
            .filter { it.isDirectory() && it.resolve("regions").isDirectory() }
            .map { DimensionId.normalize(it.name) }
            .sortedBy { it.value }
    }

    @OptIn(ExperimentalPathApi::class)
    fun clearDimension(serverId: String, dimension: DimensionId) {
        val normServer = sanitizeId(serverId)
        closeRegionsMatching(normServer, dimension)
        dimensionDir(normServer, dimension).deleteRecursively()
        notifyChunkUpdated(normServer, dimension, null)
    }

    @OptIn(ExperimentalPathApi::class)
    fun clearServer(serverId: String) {
        val normServer = sanitizeId(serverId)
        closeRegionsMatching(normServer, null)
        serverDir(normServer).deleteRecursively()
        notifyChunkUpdated(normServer, DimensionId.OVERWORLD, null)
    }

    fun readMetadata(serverId: String, dimension: DimensionId): DimensionMetadata {
        val normServer = sanitizeId(serverId)
        val metaPath = dimensionDir(normServer, dimension).resolve("metadata.json")
        if (!metaPath.exists()) {
            val now = System.currentTimeMillis()
            return DimensionMetadata(normServer, dimension.value, now, now)
        }
        val parsed = runCatching { JSON.decodeFromString<DimensionMetadata>(metaPath.readText()) }.getOrNull()
        val now = System.currentTimeMillis()
        return (parsed ?: DimensionMetadata(normServer, dimension.value, now, now)).copy(
            serverId = normServer,
            dimension = dimension.value
        )
    }

    fun writeMetadata(serverId: String, dimension: DimensionId, metadata: DimensionMetadata) {
        val normServer = sanitizeId(serverId)
        val dimDir = dimensionDir(normServer, dimension)
        dimDir.createDirectories()
        val metaPath = dimDir.resolve("metadata.json")
        synchronized(regionsLock) {
            metaPath.writeText(JSON.encodeToString(DimensionMetadata.serializer(), metadata))
        }
    }

    fun updateLastSyncTimestamp(serverId: String, dimension: DimensionId, peerName: String, timestamp: Long) {
        val meta = readMetadata(serverId, dimension)
        val updated = meta.copy(
            lastModified = maxOf(meta.lastModified, timestamp),
            lastSyncTimestamps = meta.lastSyncTimestamps + (peerName to timestamp)
        )
        writeMetadata(serverId, dimension, updated)
    }

    fun flushAll() {
        val snapshot = synchronized(regionsLock) {
            openRegions.values.toList().onEach { it.activeUsers++ }
        }
        var firstError: IOException? = null
        for (handle in snapshot) {
            try {
                handle.regionFile.flush()
            } catch (ex: IOException) {
                if (firstError == null) firstError = ex
            } finally {
                releaseRegion(handle)
            }
        }
        if (firstError != null) throw firstError
    }

    override fun close() {
        val toClose = synchronized(regionsLock) {
            val list = openRegions.values.toList()
            openRegions.clear()
            list
        }
        var firstError: IOException? = null
        for (handle in toClose) {
            try {
                handle.regionFile.close()
            } catch (ex: IOException) {
                if (firstError == null) firstError = ex
            }
        }
        if (firstError != null) throw firstError
    }

    private inline fun <T> withRegion(
        key: RegionKey,
        createIfMissing: Boolean,
        block: (RegionFile) -> T
    ): T? {
        val handle = acquireRegion(key, createIfMissing) ?: return null
        return try {
            block(handle.regionFile)
        } finally {
            releaseRegion(handle)
        }
    }

    private fun acquireRegion(key: RegionKey, createIfMissing: Boolean): RegionHandle? {
        val regionPath = regionsDir(key.serverId, key.dimension).resolve(key.region.regionFileName)
        var evicted: List<RegionFile> = emptyList()
        val handle = synchronized(regionsLock) {
            val existing = openRegions[key]
            if (existing != null) {
                existing.activeUsers++
                return@synchronized existing
            }
            if (!createIfMissing && !regionPath.exists()) {
                return@synchronized null
            }
            val created = RegionHandle(RegionFile(regionPath, key.region)).apply { activeUsers = 1 }
            openRegions[key] = created

            if (openRegions.size > maxOpenRegions) {
                val toEvict = ArrayList<RegionFile>()
                val it = openRegions.entries.iterator()
                while (openRegions.size > maxOpenRegions && it.hasNext()) {
                    val candidate = it.next().value
                    if (candidate.activeUsers == 0) {
                        toEvict.add(candidate.regionFile)
                        it.remove()
                    }
                }
                evicted = toEvict
            }
            created
        }
        for (file in evicted) {
            try {
                file.close()
            } catch (_: IOException) {
                // Best-effort close on eviction.
            }
        }
        return handle
    }

    private fun releaseRegion(handle: RegionHandle) {
        synchronized(regionsLock) {
            handle.activeUsers = (handle.activeUsers - 1).coerceAtLeast(0)
        }
    }

    private fun closeRegionsMatching(normServer: String, dimension: DimensionId?) {
        val toClose = synchronized(regionsLock) {
            val list = ArrayList<RegionFile>()
            val it = openRegions.entries.iterator()
            while (it.hasNext()) {
                val (key, handle) = it.next()
                if (key.serverId == normServer && (dimension == null || key.dimension == dimension)) {
                    list.add(handle.regionFile)
                    it.remove()
                }
            }
            list
        }
        for (file in toClose) file.close()
    }

    private fun touchMetadata(normServer: String, dimension: DimensionId, timestamp: Long) {
        try {
            val metaPath = dimensionDir(normServer, dimension).resolve("metadata.json")
            if (!metaPath.exists()) {
                writeMetadata(
                    normServer,
                    dimension,
                    DimensionMetadata(normServer, dimension.value, timestamp, timestamp)
                )
            }
        } catch (_: IOException) {
            // Metadata updates must not fail chunk persistence.
        }
    }

    private fun notifyChunkUpdated(serverId: String, dimension: DimensionId, coord: ChunkCoord?) {
        for (listener in updateListeners) {
            listener.onChunkUpdated(serverId, dimension, coord)
        }
    }

    private data class RegionKey(val serverId: String, val dimension: DimensionId, val region: RegionCoord)

    private class RegionHandle(val regionFile: RegionFile, var activeUsers: Int = 0)

    companion object {
        private const val DEFAULT_MAX_OPEN_REGIONS = 64
        private val JSON = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun parseRegionFileName(name: String): RegionCoord? {
            if (!name.startsWith("r.") || !name.endsWith(".stitchmap")) return null
            val parts = name.split('.')
            if (parts.size != 4) return null
            val rx = parts[1].toIntOrNull() ?: return null
            val rz = parts[2].toIntOrNull() ?: return null
            return RegionCoord(rx, rz)
        }
    }
}

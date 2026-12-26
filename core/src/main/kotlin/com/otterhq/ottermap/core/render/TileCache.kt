package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.sanitizeId
import com.otterhq.ottermap.core.platform.RenderBridge
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded LRU cache holding CPU pixel buffers (for minimap compositing) and lazily uploaded
 * GPU texture handles (for the fullscreen map screen).
 *
 * Preserves the R2/R3/R4 concurrency fixes:
 * - dirty flag cleared only after confirming in-flight submission
 * - `pendingDirty` captures invalidations arriving during initial renders
 * - GPU upload re-verifies cache residency under lock before creating/uploading textures
 */
class TileCache(
    private val renderer: TileRenderer,
    private val configProvider: () -> OtterMapConfig
) {
    private val lock = Any()
    private val entries = LinkedHashMap<TileKey, TileEntry>(64, 0.75f, true)
    private val inFlight = HashSet<TileKey>()
    private val pendingDirty = HashSet<TileKey>()
    private val pendingUploads = ConcurrentLinkedQueue<PendingUpload>()
    private val pendingDestroys = ConcurrentLinkedQueue<TextureHandle>()
    private val versionCounter = AtomicLong(0L)
    private val handleSeq = AtomicLong(1L)

    val version: Long get() = versionCounter.get()

    fun getTilePixels(
        serverId: String,
        dimension: DimensionId,
        tileX: Int,
        tileZ: Int,
        surfaceMode: Boolean
    ): IntArray? {
        val key = TileKey(sanitizeId(serverId), dimension, tileX, tileZ, surfaceMode)
        return synchronized(lock) {
            val entry = entries[key]
            if (entry == null || entry.dirty) {
                scheduleLocked(key)
            }
            entry?.pixels
        }
    }

    fun getTileTexture(
        serverId: String,
        dimension: DimensionId,
        tileX: Int,
        tileZ: Int,
        surfaceMode: Boolean
    ): TextureHandle? {
        val key = TileKey(sanitizeId(serverId), dimension, tileX, tileZ, surfaceMode)
        return synchronized(lock) {
            val entry = entries[key]
            if (entry == null || entry.dirty) {
                scheduleLocked(key)
            }
            entry?.textureHandle
        }
    }

    fun invalidateChunk(serverId: String, dimension: DimensionId, coord: ChunkCoord?) {
        val normServer = sanitizeId(serverId)
        if (coord == null) {
            clear(normServer, dimension)
            return
        }
        val tileX = Math.floorDiv(coord.x, TileRenderer.TILE_CHUNKS)
        val tileZ = Math.floorDiv(coord.z, TileRenderer.TILE_CHUNKS)
        val southTileZ = Math.floorDiv(coord.z + 1, TileRenderer.TILE_CHUNKS)

        synchronized(lock) {
            for (surfaceMode in booleanArrayOf(true, false)) {
                markDirtyLocked(TileKey(normServer, dimension, tileX, tileZ, surfaceMode))
                if (southTileZ != tileZ) {
                    markDirtyLocked(TileKey(normServer, dimension, tileX, southTileZ, surfaceMode))
                }
            }
        }
    }

    fun processPendingGpuOps(bridge: RenderBridge, maxUploadsPerFrame: Int) {
        while (true) {
            val destroyHandle = pendingDestroys.poll() ?: break
            bridge.destroyTexture(destroyHandle)
        }

        var uploaded = 0
        while (uploaded < maxUploadsPerFrame) {
            val upload = pendingUploads.poll() ?: break
            val (handle, pixelsSnapshot) = synchronized(lock) {
                val entry = entries[upload.key] ?: return@synchronized null
                if (entry.pixels !== upload.pixels) return@synchronized null
                val targetHandle = entry.textureHandle ?: TextureHandle(handleSeq.getAndIncrement()).also {
                    entry.textureHandle = it
                }
                targetHandle to upload.pixels
            } ?: continue

            bridge.uploadTexture(handle, TileRenderer.TILE_PIXELS, TileRenderer.TILE_PIXELS, pixelsSnapshot)
            uploaded++
        }
    }

    fun clear(serverId: String? = null, dimension: DimensionId? = null) {
        synchronized(lock) {
            val normServer = serverId?.let(::sanitizeId)
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val (key, entry) = it.next()
                val serverMatch = normServer.isNullOrEmpty() || key.serverId == normServer
                val dimMatch = dimension == null || key.dimension == dimension
                if (serverMatch && dimMatch) {
                    enqueueDestroyLocked(entry)
                    it.remove()
                }
            }
            inFlight.removeIf { key ->
                (normServer.isNullOrEmpty() || key.serverId == normServer) &&
                    (dimension == null || key.dimension == dimension)
            }
            pendingDirty.removeIf { key ->
                (normServer.isNullOrEmpty() || key.serverId == normServer) &&
                    (dimension == null || key.dimension == dimension)
            }
        }
        versionCounter.incrementAndGet()
    }

    fun shutdown() {
        clear()
        renderer.shutdown()
    }

    private fun markDirtyLocked(key: TileKey) {
        val entry = entries[key]
        if (entry != null) {
            entry.dirty = true
        } else if (key in inFlight) {
            pendingDirty.add(key)
        }
    }

    private fun scheduleLocked(key: TileKey) {
        // Must check inFlight BEFORE clearing dirty so mid-render invalidations are preserved.
        if (!inFlight.add(key)) return
        entries[key]?.dirty = false
        renderer.submitRender(key, ::onRenderComplete)
    }

    private fun onRenderComplete(key: TileKey, pixels: IntArray) {
        synchronized(lock) {
            inFlight.remove(key)
            val wasPendingDirty = pendingDirty.remove(key)
            val entry = entries.getOrPut(key) { TileEntry(key) }
            val needsRerender = entry.dirty || wasPendingDirty
            entry.pixels = pixels
            entry.dirty = false
            evictExcessLocked()
            pendingUploads.add(PendingUpload(key, pixels))
            if (needsRerender) {
                scheduleLocked(key)
            }
        }
        versionCounter.incrementAndGet()
    }

    private fun evictExcessLocked() {
        val maxEntries = configProvider().rendering.tileCacheSize.coerceAtLeast(16)
        val it = entries.entries.iterator()
        while (entries.size > maxEntries && it.hasNext()) {
            val eldest = it.next().value
            enqueueDestroyLocked(eldest)
            it.remove()
        }
    }

    private fun enqueueDestroyLocked(entry: TileEntry) {
        val existing = entry.textureHandle ?: return
        pendingDestroys.add(existing)
        entry.textureHandle = null
    }

    private data class PendingUpload(val key: TileKey, val pixels: IntArray)

    private class TileEntry(val key: TileKey) {
        @Volatile
        var pixels: IntArray? = null

        @Volatile
        var dirty: Boolean = false

        @Volatile
        var textureHandle: TextureHandle? = null
    }
}

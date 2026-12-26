package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.storage.MapStorage
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Renders 16x16-chunk (256x256-pixel) map tiles asynchronously on background daemon threads.
 */
class TileRenderer(
    private val storage: MapStorage,
    private val fallbackColorResolver: ((String) -> Int?)? = null
) {
    private val threadCounter = AtomicInteger(1)
    private val executor: ExecutorService = Executors.newFixedThreadPool(WORKER_THREADS) { runnable ->
        Thread(runnable, "stitchmap-tile-${threadCounter.getAndIncrement()}").apply { isDaemon = true }
    }

    fun submitRender(key: TileKey, onComplete: (TileKey, IntArray) -> Unit) {
        executor.execute {
            onComplete(key, renderTilePixels(key))
        }
    }

    fun renderTilePixels(key: TileKey): IntArray {
        val pixels = IntArray(TILE_PIXELS * TILE_PIXELS)
        val baseChunkX = key.tileX * TILE_CHUNKS
        val baseChunkZ = key.tileZ * TILE_CHUNKS

        val chunks = Array(TILE_CHUNKS) { arrayOfNulls<ChunkSnapshot>(TILE_CHUNKS) }
        val northEdgeRow = IntArray(TILE_PIXELS)
        val hasNorthEdge = BooleanArray(TILE_PIXELS)

        for (cz in 0 until TILE_CHUNKS) {
            for (cx in 0 until TILE_CHUNKS) {
                chunks[cz][cx] = loadChunkSafe(key.serverId, key.dimension, ChunkCoord(baseChunkX + cx, baseChunkZ + cz))
            }
        }
        for (cx in 0 until TILE_CHUNKS) {
            val north = loadChunkSafe(key.serverId, key.dimension, ChunkCoord(baseChunkX + cx, baseChunkZ - 1))
                ?: continue
            for (lx in 0 until ChunkSnapshot.SIZE) {
                val px = cx * ChunkSnapshot.SIZE + lx
                northEdgeRow[px] = north.height(lx, ChunkSnapshot.SIZE - 1)
                hasNorthEdge[px] = true
            }
        }

        for (cz in 0 until TILE_CHUNKS) {
            for (cx in 0 until TILE_CHUNKS) {
                val chunk = chunks[cz][cx] ?: continue
                val tileBaseX = cx * ChunkSnapshot.SIZE
                val tileBaseZ = cz * ChunkSnapshot.SIZE

                for (lz in 0 until ChunkSnapshot.SIZE) {
                    val py = tileBaseZ + lz
                    for (lx in 0 until ChunkSnapshot.SIZE) {
                        val px = tileBaseX + lx
                        val northHeight = when {
                            lz > 0 -> chunk.height(lx, lz - 1)
                            cz > 0 -> chunks[cz - 1][cx]?.height(lx, ChunkSnapshot.SIZE - 1) ?: chunk.height(lx, lz)
                            hasNorthEdge[px] -> northEdgeRow[px]
                            else -> chunk.height(lx, lz)
                        }
                        pixels[py * TILE_PIXELS + px] = BlockColorTable.resolveColumnColor(
                            chunk = chunk,
                            x = lx,
                            z = lz,
                            northHeight = northHeight,
                            surfaceMode = key.surfaceMode,
                            fallbackColorResolver = fallbackColorResolver
                        ).value
                    }
                }
            }
        }
        return pixels
    }

    private fun loadChunkSafe(serverId: String, dimension: DimensionId, coord: ChunkCoord): ChunkSnapshot? =
        try {
            storage.getChunk(serverId, dimension, coord)
        } catch (_: IOException) {
            null
        }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        const val TILE_CHUNKS = 16
        const val TILE_PIXELS = TILE_CHUNKS * ChunkSnapshot.SIZE
        private const val WORKER_THREADS = 2
    }
}

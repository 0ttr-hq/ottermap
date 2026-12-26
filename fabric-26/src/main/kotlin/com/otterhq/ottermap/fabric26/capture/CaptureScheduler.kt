package com.otterhq.ottermap.fabric26.capture

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.platform.MapBackend
import com.otterhq.ottermap.fabric26.OtterMapMod
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.chunk.LevelChunk
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class CaptureScheduler(
    private val backend: MapBackend,
    private val serverIdProvider: () -> String
) {
    private val lastCaptureMillis = ConcurrentHashMap<ChunkCoord, Long>()
    private val executor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(QUEUE_CAPACITY),
        { runnable -> Thread(runnable, "stitchmap-capture").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    private var tickCounter = 0
    private var lastSessionKey = ""

    fun registerEvents() {
        ClientChunkEvents.CHUNK_LOAD.register { level, chunk ->
            scheduleCapture(level, chunk)
        }
        ClientChunkEvents.CHUNK_UNLOAD.register { _, chunk ->
            lastCaptureMillis.remove(ChunkCoord(chunk.pos.x(), chunk.pos.z()))
        }
        ClientTickEvents.END_CLIENT_TICK.register(::onClientTick)
    }

    fun resetSession() {
        lastCaptureMillis.clear()
        lastSessionKey = ""
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun onClientTick(client: Minecraft) {
        val level = client.level ?: return
        val player = client.player ?: return
        tickCounter++
        if (tickCounter < RECAPTURE_TICK_INTERVAL) return
        tickCounter = 0

        val playerChunkX = player.chunkPosition().x()
        val playerChunkZ = player.chunkPosition().z()
        for (dz in -RECAPTURE_RADIUS_CHUNKS..RECAPTURE_RADIUS_CHUNKS) {
            for (dx in -RECAPTURE_RADIUS_CHUNKS..RECAPTURE_RADIUS_CHUNKS) {
                val chunk = level.chunkSource.getChunk(playerChunkX + dx, playerChunkZ + dz, false) ?: continue
                scheduleCapture(level, chunk)
            }
        }
    }

    private fun scheduleCapture(level: ClientLevel, chunk: LevelChunk) {
        val serverId = serverIdProvider()
        if (serverId.isBlank()) return
        val dimension = DimensionId.normalize(level.dimension().identifier().toString())
        val sessionKey = "$serverId|${dimension.value}"
        if (sessionKey != lastSessionKey) {
            lastCaptureMillis.clear()
            lastSessionKey = sessionKey
        }

        val coord = ChunkCoord(chunk.pos.x(), chunk.pos.z())
        val now = System.currentTimeMillis()
        val interval = backend.config.capture.interval.coerceAtLeast(100L)
        val previous = lastCaptureMillis[coord]
        if (previous != null && now - previous < interval) return
        lastCaptureMillis[coord] = now

        val playerY = Minecraft.getInstance().player?.blockPosition()?.y ?: 64
        val snapshot = ChunkSnapshotter.snapshotChunk(level, chunk, serverId, dimension, playerY)
        if (backend.config.capture.backgroundThread) {
            executor.execute { persistSnapshot(snapshot) }
        } else {
            persistSnapshot(snapshot)
        }
    }

    private fun persistSnapshot(snapshot: RawChunkSnapshot) {
        try {
            val data = ChunkSnapshotter.buildChunkSnapshot(snapshot)
            backend.recordCapturedChunk(snapshot.serverId, snapshot.dimension, data)
        } catch (ex: IOException) {
            OtterMapMod.LOGGER.warn(
                "Failed to persist chunk ({}, {}): {}",
                snapshot.coord.x,
                snapshot.coord.z,
                ex.message
            )
        }
    }

    companion object {
        private const val QUEUE_CAPACITY = 256
        private const val RECAPTURE_RADIUS_CHUNKS = 3
        private const val RECAPTURE_TICK_INTERVAL = 20
    }
}

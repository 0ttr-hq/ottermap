package com.otterhq.ottermap.core.sharing

import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.MergeEngine
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

interface ShareTransport {
    fun canSend(): Boolean
    fun send(message: ShareMessage)
    fun currentDimension(): DimensionId
    fun notifyUser(message: String)
    fun runOnMainThread(action: () -> Unit)
}

/**
 * Pure Kotlin P2P map sharing session controller using manifest diffing, LZ4 compression,
 * rate-limited batch streaming, and executor-ordered completion.
 */
class ShareSessionController(
    private val storage: MapStorage,
    private val configProvider: () -> OtterMapConfig,
    private val serverIdProvider: () -> String,
    private val transport: ShareTransport,
    private val onWarn: (String) -> Unit = {}
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stitchmap-share").apply { isDaemon = true }
    }

    private val incomingRequests = ConcurrentHashMap<String, DimensionId>()
    private val acceptedPeers = ConcurrentHashMap.newKeySet<String>()
    private val pendingManifests = ConcurrentHashMap<String, Fragmenter.ManifestAssembler>()
    private val receivedChunkCounts = ConcurrentHashMap<String, Int>()

    fun initiateShare(targetPlayer: String): Boolean {
        if (!transport.canSend()) {
            transport.notifyUser("§cServer does not support Stitchmap direct sharing. Use /stitchmap export instead.")
            return false
        }
        val normPeer = normalizePeer(targetPlayer)
        val dim = transport.currentDimension()
        acceptedPeers.add(normPeer)
        transport.send(ShareMessage.Request(targetPlayer, dim))
        transport.notifyUser("§aSent map share request to §f$targetPlayer§a for §f${dim.value}§a.")
        return true
    }

    fun acceptShare(fromPlayer: String): Boolean {
        val normPeer = normalizePeer(fromPlayer)
        val dim = incomingRequests.remove(normPeer)
        if (dim == null) {
            transport.notifyUser("§cNo pending share request from §f$fromPlayer§c.")
            return false
        }
        if (!transport.canSend()) {
            transport.notifyUser("§cServer does not support Stitchmap direct sharing.")
            return false
        }
        acceptedPeers.add(normPeer)
        receivedChunkCounts[normPeer] = 0
        transport.send(ShareMessage.Accept(fromPlayer, dim))
        transport.notifyUser("§aAccepted map share with §f$fromPlayer§a. Exchanging manifests...")
        sendManifestAsync(fromPlayer, dim)
        return true
    }

    fun denyShare(fromPlayer: String): Boolean {
        val normPeer = normalizePeer(fromPlayer)
        val dim = incomingRequests.remove(normPeer)
        if (dim == null) {
            transport.notifyUser("§cNo pending share request from §f$fromPlayer§c.")
            return false
        }
        if (transport.canSend()) {
            transport.send(ShareMessage.Deny(fromPlayer, dim))
        }
        transport.notifyUser("§eDenied map share request from §f$fromPlayer§e.")
        return true
    }

    fun handleIncoming(message: ShareMessage) {
        val peer = message.peerName
        val normPeer = normalizePeer(peer)
        val dim = message.dimension

        when (message) {
            is ShareMessage.Request -> {
                if (configProvider().sharing.autoAccept) {
                    acceptedPeers.add(normPeer)
                    receivedChunkCounts[normPeer] = 0
                    transport.send(ShareMessage.Accept(peer, dim))
                    transport.notifyUser("§aAuto-accepted map share with §f$peer§a (${dim.value}).")
                    sendManifestAsync(peer, dim)
                } else {
                    incomingRequests[normPeer] = dim
                    transport.notifyUser(
                        "§e$peer wants to share map data (${dim.value}). " +
                            "Run §f/stitchmap accept $peer§e or §f/stitchmap deny $peer§e."
                    )
                }
            }
            is ShareMessage.Accept -> {
                if (normPeer !in acceptedPeers) return
                receivedChunkCounts[normPeer] = 0
                transport.notifyUser("§a$peer accepted your share request. Exchanging manifests...")
                sendManifestAsync(peer, dim)
            }
            is ShareMessage.Deny -> {
                acceptedPeers.remove(normPeer)
                transport.notifyUser("§e$peer declined your map share request.")
            }
            is ShareMessage.ManifestFrame -> {
                if (normPeer !in acceptedPeers) return
                handleManifestFrame(peer, normPeer, dim, message)
            }
            is ShareMessage.ChunkBatch -> {
                if (normPeer !in acceptedPeers) return
                handleChunkBatch(peer, normPeer, dim, message.data)
            }
            is ShareMessage.SyncComplete -> {
                // Execute on the single worker thread so all preceding CHUNK_BATCH tasks finish first.
                executor.execute {
                    val received = receivedChunkCounts.getOrDefault(normPeer, 0)
                    acceptedPeers.remove(normPeer)
                    pendingManifests.remove(normPeer)
                    val serverId = serverIdProvider()
                    if (serverId.isNotBlank()) {
                        try {
                            storage.updateLastSyncTimestamp(serverId, dim, peer, System.currentTimeMillis())
                        } catch (_: IOException) {
                            // Best-effort metadata update.
                        }
                    }
                    transport.runOnMainThread {
                        transport.notifyUser(
                            "§aMap sync complete with §f$peer§a (received $received chunks)."
                        )
                    }
                }
            }
            is ShareMessage.Error -> {
                acceptedPeers.remove(normPeer)
                pendingManifests.remove(normPeer)
                transport.notifyUser("§cMap share error with $peer: ${message.message}")
            }
        }
    }

    fun reset() {
        incomingRequests.clear()
        acceptedPeers.clear()
        pendingManifests.clear()
        receivedChunkCounts.clear()
    }

    fun shutdown() {
        reset()
        executor.shutdownNow()
    }

    private fun sendManifestAsync(targetPeer: String, dimension: DimensionId) {
        val serverId = serverIdProvider()
        if (serverId.isBlank()) return
        executor.execute {
            try {
                val manifest = storage.getDimensionManifest(serverId, dimension)
                val frames = Fragmenter.split(ShareCodec.encodeManifest(manifest), Fragmenter.FRAME_SIZE)
                frames.forEachIndexed { seq, frame ->
                    sendOnMainThread(ShareMessage.ManifestFrame(targetPeer, dimension, seq, frames.size, frame))
                    paceBytes(frame.size)
                }
            } catch (ex: IOException) {
                onWarn("Failed sending manifest to $targetPeer: ${ex.message}")
            }
        }
    }

    private fun handleManifestFrame(
        peer: String,
        normPeer: String,
        dimension: DimensionId,
        frame: ShareMessage.ManifestFrame
    ) {
        val total = frame.total.coerceAtLeast(1)
        if (frame.sequence !in 0 until total || total > Fragmenter.MAX_FRAMES) return

        var assembly = pendingManifests.computeIfAbsent(normPeer) { Fragmenter.ManifestAssembler(total) }
        if (assembly.totalFrames != total) {
            assembly = Fragmenter.ManifestAssembler(total)
            pendingManifests[normPeer] = assembly
        }
        assembly.addFrame(frame.sequence, frame.data)
        if (!assembly.isComplete) return

        pendingManifests.remove(normPeer)
        streamDeltaChunksAsync(peer, dimension, assembly.combine())
    }

    private fun streamDeltaChunksAsync(targetPeer: String, dimension: DimensionId, manifestBytes: ByteArray) {
        val serverId = serverIdProvider()
        if (serverId.isBlank()) return
        executor.execute {
            try {
                val remoteManifest = ShareCodec.decodeManifest(manifestBytes)
                val localManifest = storage.getDimensionManifest(serverId, dimension)
                val toSend = MergeEngine.computeChunksToSend(localManifest, remoteManifest)
                if (toSend.isEmpty()) {
                    sendOnMainThread(ShareMessage.SyncComplete(targetPeer, dimension, 0, 1))
                    return@execute
                }

                notifyOnMainThread("§7Sending §f${toSend.size}§7 newer chunk(s) to §f$targetPeer§7...")

                val batch = ArrayList<ByteArray>()
                var batchBytes = 4
                var sentChunks = 0
                var seq = 0

                for (coord in toSend) {
                    val chunk = storage.getChunk(serverId, dimension, coord) ?: continue
                    val compressedChunk = chunk.toCompressedBytes()
                    if (compressedChunk.size + 8 > Fragmenter.FRAME_SIZE) continue
                    if (batchBytes + 4 + compressedChunk.size > Fragmenter.FRAME_SIZE && batch.isNotEmpty()) {
                        val encoded = ShareCodec.encodeBatch(batch)
                        sendOnMainThread(ShareMessage.ChunkBatch(targetPeer, dimension, seq++, encoded))
                        paceBytes(encoded.size)
                        sentChunks += batch.size
                        batch.clear()
                        batchBytes = 4
                        if (sentChunks % 64 == 0) {
                            notifyOnMainThread("§7Progress: $sentChunks/${toSend.size} chunks sent.")
                        }
                    }
                    batch.add(compressedChunk)
                    batchBytes += 4 + compressedChunk.size
                }

                if (batch.isNotEmpty()) {
                    val encoded = ShareCodec.encodeBatch(batch)
                    sendOnMainThread(ShareMessage.ChunkBatch(targetPeer, dimension, seq, encoded))
                    paceBytes(encoded.size)
                    sentChunks += batch.size
                }

                sendOnMainThread(ShareMessage.SyncComplete(targetPeer, dimension, seq + 1, seq + 1))
                notifyOnMainThread("§aFinished sending §f$sentChunks§a chunk(s) to §f$targetPeer§a.")
            } catch (ex: IOException) {
                onWarn("Failed streaming chunks to $targetPeer: ${ex.message}")
            }
        }
    }

    private fun handleChunkBatch(peer: String, normPeer: String, dimension: DimensionId, rawBatch: ByteArray) {
        val serverId = serverIdProvider()
        if (serverId.isBlank()) return
        executor.execute {
            try {
                val chunks = ShareCodec.decodeBatch(rawBatch)
                val res = MergeEngine.mergeChunks(storage, serverId, dimension, chunks)
                val total = receivedChunkCounts.merge(normPeer, res.added + res.updated, Int::plus) ?: 0
                if (total > 0 && chunks.isNotEmpty() && total % 64 < chunks.size) {
                    notifyOnMainThread("§7Received §f$total§7 chunk(s) from §f$peer§7...")
                }
            } catch (ex: IOException) {
                onWarn("Failed decoding chunk batch from $peer: ${ex.message}")
            }
        }
    }

    private fun paceBytes(bytes: Int) {
        val rate = configProvider().sharing.maxTransferRate.coerceAtLeast(8192L)
        val sleepNanos = ((bytes / rate.toDouble()) * 1_000_000_000.0).toLong()
        if (sleepNanos <= 100_000L) return
        try {
            Thread.sleep(sleepNanos / 1_000_000L, (sleepNanos % 1_000_000L).toInt())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun sendOnMainThread(message: ShareMessage) {
        transport.runOnMainThread {
            if (transport.canSend()) transport.send(message)
        }
    }

    private fun notifyOnMainThread(text: String) {
        transport.runOnMainThread { transport.notifyUser(text) }
    }

    private fun normalizePeer(peerName: String): String =
        peerName.trim().lowercase(Locale.ROOT)
}

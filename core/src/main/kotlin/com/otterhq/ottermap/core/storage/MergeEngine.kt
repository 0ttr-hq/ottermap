package com.otterhq.ottermap.core.storage

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

enum class MergeOutcome {
    ADDED,
    UPDATED,
    SKIPPED_OLDER
}

data class MergeResult(
    val totalProcessed: Int,
    val added: Int,
    val updated: Int,
    val skippedOlder: Int,
    val failed: Int
) {
    operator fun plus(other: MergeResult): MergeResult = MergeResult(
        totalProcessed = totalProcessed + other.totalProcessed,
        added = added + other.added,
        updated = updated + other.updated,
        skippedOlder = skippedOlder + other.skippedOlder,
        failed = failed + other.failed
    )

    companion object {
        val EMPTY = MergeResult(0, 0, 0, 0, 0)
    }
}

object MergeEngine {
    fun mergeChunk(
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        incoming: ChunkSnapshot
    ): MergeOutcome = storage.saveChunkIfNewer(serverId, dimension, incoming)

    fun mergeChunks(
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        incomingChunks: Iterable<ChunkSnapshot>
    ): MergeResult {
        var added = 0
        var updated = 0
        var skipped = 0
        var failed = 0
        for (chunk in incomingChunks) {
            try {
                when (storage.saveChunkIfNewer(serverId, dimension, chunk)) {
                    MergeOutcome.ADDED -> added++
                    MergeOutcome.UPDATED -> updated++
                    MergeOutcome.SKIPPED_OLDER -> skipped++
                }
            } catch (_: IOException) {
                failed++
            }
        }
        return MergeResult(added + updated + skipped + failed, added, updated, skipped, failed)
    }

    fun mergeStorageDirectory(
        targetStorage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        sourceRegionsDir: Path
    ): MergeResult {
        if (!sourceRegionsDir.isDirectory()) return MergeResult.EMPTY
        var total = MergeResult.EMPTY
        for (regionPath in sourceRegionsDir.listDirectoryEntries()) {
            val regionCoord = MapStorage.parseRegionFileName(regionPath.name) ?: continue
            RegionFile(regionPath, regionCoord).use { source ->
                total += mergeChunks(targetStorage, serverId, dimension, source.readAllChunks())
            }
        }
        return total
    }

    fun computeChunksToSend(
        localManifest: Map<ChunkCoord, Long>,
        remoteManifest: Map<ChunkCoord, Long>
    ): List<ChunkCoord> = buildList {
        for ((coord, localTs) in localManifest) {
            val remoteTs = remoteManifest[coord] ?: 0L
            if (localTs > remoteTs) add(coord)
        }
    }

    fun computeMissingOrNewer(
        localManifest: Map<ChunkCoord, Long>,
        remoteManifest: Map<ChunkCoord, Long>
    ): List<ChunkCoord> = computeChunksToSend(remoteManifest, localManifest)
}

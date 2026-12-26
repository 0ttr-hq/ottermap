package com.otterhq.ottermap.core.importer

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.storage.MapStorage
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

sealed interface ImportResult {
    val importerId: String
    val summary: String

    data class Success(
        override val importerId: String,
        val filesScanned: Int,
        val chunksImported: Int,
        val chunksSkipped: Int,
        val errors: Int,
        val durationMs: Long,
        override val summary: String
    ) : ImportResult

    data class Unsupported(
        override val importerId: String,
        override val summary: String
    ) : ImportResult

    data class Failure(
        override val importerId: String,
        override val summary: String,
        val cause: Throwable? = null
    ) : ImportResult
}

fun interface ImportProgressCallback {
    fun onProgress(completed: Int, total: Int, message: String)
}

sealed interface MapImporter {
    val id: String
    val displayName: String

    fun detectDataDirectory(minecraftDir: Path): Path?

    fun importAsync(
        sourceDir: Path,
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        progress: ImportProgressCallback? = null
    ): CompletableFuture<ImportResult>

    companion object {
        fun parseRegionCoords(fileName: String): RegionCoord? {
            if (fileName.isEmpty()) return null
            val dot = fileName.lastIndexOf('.')
            val base = if (dot > 0) fileName.substring(0, dot) else fileName
            return when {
                base.startsWith("r.") -> {
                    val parts = base.split('.')
                    if (parts.size >= 3) tryParsePair(parts[1], parts[2]) else null
                }
                '_' in base -> {
                    val parts = base.split('_')
                    if (parts.size >= 2) tryParsePair(parts[0], parts[1]) else null
                }
                ',' in base -> {
                    val parts = base.split(',')
                    if (parts.size >= 2) tryParsePair(parts[0], parts[1]) else null
                }
                else -> null
            }
        }

        private fun tryParsePair(a: String, b: String): RegionCoord? {
            val rx = a.toIntOrNull() ?: return null
            val rz = b.toIntOrNull() ?: return null
            return RegionCoord(rx, rz)
        }
    }
}

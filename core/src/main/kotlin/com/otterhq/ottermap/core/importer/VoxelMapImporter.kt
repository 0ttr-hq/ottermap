package com.otterhq.ottermap.core.importer

import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.model.sanitizeId
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.MergeEngine
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.zip.ZipFile
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.walk

/**
 * Importer for VoxelMap cache archives under `.minecraft/voxelmap/cache/`.
 */
object VoxelMapImporter : MapImporter {
    override val id: String = "voxelmap"
    override val displayName: String = "VoxelMap"

    private const val REGION_CHUNKS = 32
    private const val REGION_BLOCKS = REGION_CHUNKS * ChunkSnapshot.SIZE
    private const val BYTES_PER_COLUMN = 17
    private const val EXPECTED_DATA_SIZE = REGION_BLOCKS * REGION_BLOCKS * BYTES_PER_COLUMN

    override fun detectDataDirectory(minecraftDir: Path): Path? =
        minecraftDir.resolve("voxelmap").resolve("cache").takeIf { it.isDirectory() }

    @OptIn(ExperimentalPathApi::class)
    override fun importAsync(
        sourceDir: Path,
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        progress: ImportProgressCallback?
    ): CompletableFuture<ImportResult> = CompletableFuture.supplyAsync {
        val startMs = System.currentTimeMillis()
        val sources = discoverSources(sourceDir, serverId, dimension)
        if (sources.isEmpty()) {
            return@supplyAsync ImportResult.Success(
                id, 0, 0, 0, 0, System.currentTimeMillis() - startMs,
                "No VoxelMap cache archives found."
            )
        }

        var totalFiles = 0
        var imported = 0
        var skipped = 0
        var errors = 0

        for (src in sources) {
            val zipFiles = try {
                src.path.walk().filter { it.isRegularFile() && it.name.endsWith(".zip") }.toList()
            } catch (_: IOException) {
                errors++
                continue
            }

            totalFiles += zipFiles.size
            for ((index, file) in zipFiles.withIndex()) {
                progress?.onProgress(
                    totalFiles - zipFiles.size + index + 1,
                    totalFiles,
                    "Reading ${src.serverId}/${src.dimension.value}/${file.name}"
                )
                val regionCoord = MapImporter.parseRegionCoords(file.name) ?: continue
                try {
                    val timestamp = file.getLastModifiedTime().toMillis()
                    val extracted = extractCacheArchive(file, regionCoord, timestamp)
                    if (extracted.isNotEmpty()) {
                        val res = MergeEngine.mergeChunks(storage, src.serverId, src.dimension, extracted)
                        imported += res.added + res.updated
                        skipped += res.skippedOlder
                        errors += res.failed
                    }
                } catch (_: IOException) {
                    errors++
                }
            }
        }

        val summary = "Scanned $totalFiles VoxelMap cache archive(s) across ${sources.size} dimension(s); " +
            "imported $imported chunk(s), skipped $skipped older."
        ImportResult.Success(id, totalFiles, imported, skipped, errors, System.currentTimeMillis() - startMs, summary)
    }

    private fun discoverSources(
        sourceDir: Path,
        fallbackServerId: String,
        fallbackDimension: DimensionId
    ): List<DimensionSource> {
        if (containsZips(sourceDir)) {
            return listOf(DimensionSource(sourceDir, fallbackServerId, fallbackDimension))
        }
        if (childrenContainZips(sourceDir)) {
            return discoverDimensionDirs(sourceDir, fallbackServerId)
        }
        return try {
            buildList {
                for (serverDir in sourceDir.listDirectoryEntries().filter { it.isDirectory() }) {
                    val detectedServer = sanitizeId(serverDir.name)
                    if (containsZips(serverDir)) {
                        add(DimensionSource(serverDir, detectedServer, fallbackDimension))
                    } else {
                        addAll(discoverDimensionDirs(serverDir, detectedServer))
                    }
                }
            }
        } catch (_: IOException) {
            listOf(DimensionSource(sourceDir, fallbackServerId, fallbackDimension))
        }
    }

    private fun discoverDimensionDirs(serverDir: Path, serverId: String): List<DimensionSource> =
        try {
            serverDir.listDirectoryEntries()
                .filter { it.isDirectory() && containsZips(it) }
                .map { DimensionSource(it, serverId, DimensionId.normalize(it.name)) }
        } catch (_: IOException) {
            emptyList()
        }

    private fun childrenContainZips(dir: Path): Boolean =
        runCatching { dir.listDirectoryEntries().any { it.isDirectory() && containsZips(it) } }.getOrDefault(false)

    private fun containsZips(dir: Path): Boolean =
        runCatching { Files.newDirectoryStream(dir, "*.zip").use { it.iterator().hasNext() } }.getOrDefault(false)

    private fun extractCacheArchive(zipPath: Path, region: RegionCoord, timestamp: Long): List<ChunkSnapshot> {
        ZipFile(zipPath.toFile()).use { zip ->
            val dataEntry = zip.getEntry("data") ?: run {
                val entries = zip.entries()
                var fallback: java.util.zip.ZipEntry? = null
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.size >= EXPECTED_DATA_SIZE) {
                        fallback = entry
                        break
                    }
                }
                fallback
            } ?: return emptyList()

            val rawData = zip.getInputStream(dataEntry).use { it.readBytes() }
            if (rawData.size < EXPECTED_DATA_SIZE) return emptyList()
            return decodeBinaryRegion(rawData, region, timestamp)
        }
    }

    private fun decodeBinaryRegion(data: ByteArray, region: RegionCoord, timestamp: Long): List<ChunkSnapshot> {
        val baseChunkX = region.x * REGION_CHUNKS
        val baseChunkZ = region.z * REGION_CHUNKS
        val builders = Array(REGION_CHUNKS) { cz ->
            Array(REGION_CHUNKS) { cx ->
                ChunkSnapshot.Builder(ChunkCoord(baseChunkX + cx, baseChunkZ + cz)).apply {
                    this.timestamp = timestamp
                    fillBiome(ChunkSnapshot.DEFAULT_BIOME)
                }
            }
        }
        val hasData = Array(REGION_CHUNKS) { BooleanArray(REGION_CHUNKS) }

        for (bz in 0 until REGION_BLOCKS) {
            for (bx in 0 until REGION_BLOCKS) {
                val offset = (bz * REGION_BLOCKS + bx) * BYTES_PER_COLUMN
                if (offset + BYTES_PER_COLUMN > data.size) break
                val height = data[offset].toInt() and 0xFF
                if (height == 0) continue

                val light = data[offset + 3].toInt() and 0xFF
                val effectiveLight = maxOf((light ushr 4) and 0x0F, light and 0x0F)
                val cx = bx / ChunkSnapshot.SIZE
                val cz = bz / ChunkSnapshot.SIZE
                if (cx < REGION_CHUNKS && cz < REGION_CHUNKS) {
                    builders[cz][cx].setColumn(bx % ChunkSnapshot.SIZE, bz % ChunkSnapshot.SIZE, "minecraft:stone", height, effectiveLight)
                    hasData[cz][cx] = true
                }
            }
        }

        return buildList {
            for (cz in 0 until REGION_CHUNKS) {
                for (cx in 0 until REGION_CHUNKS) {
                    if (hasData[cz][cx]) add(builders[cz][cx].build())
                }
            }
        }
    }

    private data class DimensionSource(val path: Path, val serverId: String, val dimension: DimensionId)
}

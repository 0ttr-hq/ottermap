package com.otterhq.ottermap.core.importer

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.model.sanitizeId
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.MergeEngine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.walk

/**
 * Importer for JourneyMap PNG region tiles and JSON metadata under `.minecraft/journeymap/data/`.
 */
object JourneyMapImporter : MapImporter {
    override val id: String = "journeymap"
    override val displayName: String = "JourneyMap"

    private const val REGION_CHUNKS = 32
    private const val PREFERRED_LAYER = "day"
    private val DIM_PREFIXES = listOf("DIM", "the_nether", "the_end", "overworld")
    private val ROUTING_PREFIXES = setOf("mp", "sp")

    override fun detectDataDirectory(minecraftDir: Path): Path? =
        minecraftDir.resolve("journeymap").resolve("data").takeIf { it.isDirectory() }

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
                "No JourneyMap region tiles found."
            )
        }

        var totalFiles = 0
        var imported = 0
        var skipped = 0
        var errors = 0

        for (src in sources) {
            val pngFiles = try {
                src.path.walk().filter { it.isRegularFile() && it.name.endsWith(".png") }.toList()
            } catch (_: IOException) {
                errors++
                continue
            }

            totalFiles += pngFiles.size
            for ((index, tileFile) in pngFiles.withIndex()) {
                progress?.onProgress(
                    totalFiles - pngFiles.size + index + 1,
                    totalFiles,
                    "Reading ${src.serverId}/${src.dimension.value}/${tileFile.name}"
                )
                val regionCoord = MapImporter.parseRegionCoords(tileFile.name) ?: continue
                try {
                    val timestamp = tileFile.getLastModifiedTime().toMillis()
                    val biomeHint = readBiomeMetadata(tileFile)
                    val image = ImageIO.read(tileFile.toFile()) ?: continue
                    val chunks = convertPngRegion(image, regionCoord, timestamp, biomeHint)
                    val res = MergeEngine.mergeChunks(storage, src.serverId, src.dimension, chunks)
                    imported += res.added + res.updated
                    skipped += res.skippedOlder
                    errors += res.failed
                } catch (_: IOException) {
                    errors++
                }
            }
        }

        val summary = "Scanned $totalFiles JourneyMap tile(s) across ${sources.size} dimension(s); " +
            "imported $imported chunk(s), skipped $skipped older."
        ImportResult.Success(id, totalFiles, imported, skipped, errors, System.currentTimeMillis() - startMs, summary)
    }

    private fun discoverSources(
        sourceDir: Path,
        fallbackServerId: String,
        fallbackDimension: DimensionId
    ): List<DimensionSource> {
        if (containsPngs(sourceDir)) {
            return listOf(DimensionSource(sourceDir, fallbackServerId, fallbackDimension))
        }
        return try {
            buildList {
                for (topDir in sourceDir.listDirectoryEntries().filter { it.isDirectory() }) {
                    if (topDir.name.lowercase(Locale.ROOT) in ROUTING_PREFIXES) {
                        for (serverDir in topDir.listDirectoryEntries().filter { it.isDirectory() }) {
                            addAll(discoverServerDir(serverDir, fallbackServerId))
                        }
                    } else {
                        addAll(discoverServerDir(topDir, fallbackServerId))
                    }
                }
            }
        } catch (_: IOException) {
            listOf(DimensionSource(sourceDir, fallbackServerId, fallbackDimension))
        }
    }

    private fun discoverServerDir(serverDir: Path, fallbackServerId: String): List<DimensionSource> {
        if (isDimensionDir(serverDir)) {
            return preferredLayerSource(serverDir, fallbackServerId, jmDimensionName(serverDir.name))
                ?.let(::listOf)
                .orEmpty()
        }
        val detectedServer = sanitizeId(serverDir.name)
        return try {
            serverDir.listDirectoryEntries()
                .filter { it.isDirectory() }
                .mapNotNull { dimDir ->
                    preferredLayerSource(dimDir, detectedServer, jmDimensionName(dimDir.name))
                }
        } catch (_: IOException) {
            emptyList()
        }
    }

    private fun preferredLayerSource(dimDir: Path, serverId: String, dimension: DimensionId): DimensionSource? {
        if (containsPngs(dimDir)) return DimensionSource(dimDir, serverId, dimension)
        val preferredDir = dimDir.resolve(PREFERRED_LAYER)
        if (preferredDir.isDirectory() && (containsPngs(preferredDir) || hasSubdirWithPngs(preferredDir))) {
            return DimensionSource(preferredDir, serverId, dimension)
        }
        return runCatching {
            dimDir.listDirectoryEntries()
                .firstOrNull { it.isDirectory() && (containsPngs(it) || hasSubdirWithPngs(it)) }
                ?.let { DimensionSource(it, serverId, dimension) }
        }.getOrNull()
    }

    private fun isDimensionDir(dir: Path): Boolean = DIM_PREFIXES.any { dir.name.startsWith(it) }

    private fun jmDimensionName(dirName: String): DimensionId = when (dirName) {
        "DIM0" -> DimensionId.OVERWORLD
        "DIM-1" -> DimensionId.THE_NETHER
        "DIM1" -> DimensionId.THE_END
        else -> DimensionId.normalize(dirName)
    }

    private fun containsPngs(dir: Path): Boolean =
        runCatching { Files.newDirectoryStream(dir, "*.png").use { it.iterator().hasNext() } }.getOrDefault(false)

    private fun hasSubdirWithPngs(dir: Path): Boolean =
        runCatching { dir.listDirectoryEntries().any { it.isDirectory() && containsPngs(it) } }.getOrDefault(false)

    private fun readBiomeMetadata(pngFile: Path): String {
        val metaFile = pngFile.resolveSibling(pngFile.name.dropLast(4) + ".json")
        if (!metaFile.exists()) return ChunkSnapshot.DEFAULT_BIOME
        return runCatching {
            Json.parseToJsonElement(metaFile.readText()).jsonObject["biome"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: ChunkSnapshot.DEFAULT_BIOME
    }

    private fun convertPngRegion(
        image: BufferedImage,
        region: RegionCoord,
        timestamp: Long,
        biomeId: String
    ): List<ChunkSnapshot> {
        val chunks = ArrayList<ChunkSnapshot>()
        val chunksX = minOf(REGION_CHUNKS, image.width / ChunkSnapshot.SIZE)
        val chunksZ = minOf(REGION_CHUNKS, image.height / ChunkSnapshot.SIZE)
        val baseChunkX = region.x * REGION_CHUNKS
        val baseChunkZ = region.z * REGION_CHUNKS

        for (cz in 0 until chunksZ) {
            for (cx in 0 until chunksX) {
                val builder = ChunkSnapshot.Builder(ChunkCoord(baseChunkX + cx, baseChunkZ + cz)).apply {
                    this.timestamp = timestamp
                    fillBiome(biomeId)
                }
                var hasOpaque = false
                val ox = cx * ChunkSnapshot.SIZE
                val oz = cz * ChunkSnapshot.SIZE
                for (lz in 0 until ChunkSnapshot.SIZE) {
                    for (lx in 0 until ChunkSnapshot.SIZE) {
                        val argb = image.getRGB(ox + lx, oz + lz)
                        if ((argb ushr 24) > 16) {
                            builder.setColumn(lx, lz, "minecraft:stone", 64, 15, Argb(argb).opaque())
                            hasOpaque = true
                        }
                    }
                }
                if (hasOpaque) chunks.add(builder.build())
            }
        }
        return chunks
    }

    private data class DimensionSource(val path: Path, val serverId: String, val dimension: DimensionId)
}

package com.otterhq.ottermap.core.importer

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.model.sanitizeId
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.MergeEngine
import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.walk

/**
 * Importer for Xaero's World Map / Minimap archives under `.minecraft/XaeroWorldMap/`.
 */
object XaerosImporter : MapImporter {
    override val id: String = "xaeros"
    override val displayName: String = "Xaero's World Map"

    private const val REGION_CHUNKS = 32
    private const val TILES_PER_CHUNKS_CHUNK = 4
    private const val PIXELS_PER_TILE = 16
    private const val XAERO_PRELUDE = 0x00FF
    private const val XAERO_VERSION_1 = 1

    override fun detectDataDirectory(minecraftDir: Path): Path? =
        minecraftDir.resolve("XaeroWorldMap").takeIf { it.isDirectory() }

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
                "No Xaero's region archives found."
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
                    "Scanning ${src.serverId}/${src.dimension.value}/${file.name}"
                )
                val regionCoord = MapImporter.parseRegionCoords(file.name) ?: continue
                try {
                    val timestamp = file.getLastModifiedTime().toMillis()
                    val extracted = extractRegionArchive(file, regionCoord, timestamp)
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

        val summary = "Scanned $totalFiles Xaero's region archive(s) across ${sources.size} dimension(s); " +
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
                .filter { it.isDirectory() && (containsZips(it) || hasSubdirWithZips(it)) }
                .map { DimensionSource(it, serverId, DimensionId.normalize(it.name)) }
        } catch (_: IOException) {
            emptyList()
        }

    private fun childrenContainZips(dir: Path): Boolean =
        runCatching { dir.listDirectoryEntries().any { it.isDirectory() && containsZips(it) } }.getOrDefault(false)

    private fun containsZips(dir: Path): Boolean =
        runCatching { Files.newDirectoryStream(dir, "*.zip").use { it.iterator().hasNext() } }.getOrDefault(false)

    private fun hasSubdirWithZips(dir: Path): Boolean =
        runCatching { dir.listDirectoryEntries().any { it.isDirectory() && containsZips(it) } }.getOrDefault(false)

    private fun extractRegionArchive(zipPath: Path, region: RegionCoord, timestamp: Long): List<ChunkSnapshot> {
        val chunks = ArrayList<ChunkSnapshot>()
        ZipFile(zipPath.toFile()).use { zip ->
            val entries = zip.entries()
            var hasPngs = false
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                if (entry.name.lowercase(Locale.ROOT).endsWith(".png")) {
                    hasPngs = true
                    zip.getInputStream(entry).use { input ->
                        val image = ImageIO.read(input)
                        if (image != null) chunks.addAll(convertTileImage(image, region, timestamp))
                    }
                }
            }

            val xaeroEntry = zip.getEntry("region.xaero")
            if (xaeroEntry != null) {
                try {
                    zip.getInputStream(xaeroEntry).use { input ->
                        val binaryChunks = decodeXaeroBinary(input, region, timestamp)
                        if (binaryChunks.isNotEmpty()) {
                            if (hasPngs) chunks.clear()
                            chunks.addAll(binaryChunks)
                        }
                    }
                } catch (_: IOException) {
                    // Keep PNG-extracted chunks if binary decode fails.
                }
            }
        }
        return chunks
    }

    private fun decodeXaeroBinary(rawInput: InputStream, region: RegionCoord, timestamp: Long): List<ChunkSnapshot> {
        val chunks = ArrayList<ChunkSnapshot>()
        DataInputStream(rawInput).use { input ->
            val prelude = input.readUnsignedShort()
            if (prelude != XAERO_PRELUDE) return chunks
            val version = input.readInt()
            if (version < XAERO_VERSION_1) return chunks

            val baseChunkX = region.x * REGION_CHUNKS
            val baseChunkZ = region.z * REGION_CHUNKS

            while (true) {
                val coordByte = try {
                    input.readUnsignedByte()
                } catch (_: EOFException) {
                    break
                }
                val ccX = (coordByte ushr 4) and 0x0F
                val ccZ = coordByte and 0x0F

                for (tileZ in 0 until TILES_PER_CHUNKS_CHUNK) {
                    for (tileX in 0 until TILES_PER_CHUNKS_CHUNK) {
                        val marker = input.readInt()
                        if (marker == -1) continue

                        val chunkCoord = ChunkCoord(
                            baseChunkX + ccX * TILES_PER_CHUNKS_CHUNK + tileX,
                            baseChunkZ + ccZ * TILES_PER_CHUNKS_CHUNK + tileZ
                        )
                        val builder = ChunkSnapshot.Builder(chunkCoord).apply {
                            this.timestamp = timestamp
                            fillBiome(ChunkSnapshot.DEFAULT_BIOME)
                        }
                        var hasData = decodePixel(input, builder, 0, 0, marker)
                        for (pi in 1 until PIXELS_PER_TILE * PIXELS_PER_TILE) {
                            val px = pi % PIXELS_PER_TILE
                            val pz = pi / PIXELS_PER_TILE
                            hasData = decodePixel(input, builder, px, pz, input.readInt()) || hasData
                        }
                        if (hasData) chunks.add(builder.build())
                    }
                }
            }
        }
        return chunks
    }

    private fun decodePixel(
        input: DataInputStream,
        builder: ChunkSnapshot.Builder,
        x: Int,
        z: Int,
        pixelParams: Int
    ): Boolean {
        val notGrass = (pixelParams and 0x01) != 0
        val hasOverlays = (pixelParams and 0x02) != 0
        val colorType = (pixelParams ushr 2) and 0x03
        val light = (pixelParams ushr 8) and 0x0F
        val height = (pixelParams ushr 12) and 0xFF
        val hasBiome = (pixelParams and (1 shl 20)) != 0

        if (notGrass) input.readInt()

        if (hasOverlays) {
            val numOverlays = input.readUnsignedByte()
            repeat(numOverlays) {
                val overlayParams = input.readInt()
                val notWater = (overlayParams and 0x01) != 0
                val overlayColorType = (overlayParams ushr 8) and 0x0F
                val opacityGt1 = (overlayParams and 0x10) != 0
                if (notWater) input.readInt()
                if (overlayColorType == 2) input.readInt()
                if (opacityGt1) input.readInt()
            }
        }

        val customColor = if (colorType == 3) input.readInt() else 0
        if (hasBiome) input.readUnsignedByte()

        if (height == 0) return false
        val blockId = if (notGrass) "minecraft:stone" else "minecraft:grass_block"
        val argb = if (customColor != 0) Argb(customColor).opaque() else Argb.TRANSPARENT
        builder.setColumn(x, z, blockId, height, light, argb)
        return true
    }

    private fun convertTileImage(image: BufferedImage, region: RegionCoord, timestamp: Long): List<ChunkSnapshot> {
        val result = ArrayList<ChunkSnapshot>()
        val baseChunkX = region.x * REGION_CHUNKS
        val baseChunkZ = region.z * REGION_CHUNKS
        val chunksX = minOf(REGION_CHUNKS, image.width / ChunkSnapshot.SIZE)
        val chunksZ = minOf(REGION_CHUNKS, image.height / ChunkSnapshot.SIZE)

        for (cz in 0 until chunksZ) {
            for (cx in 0 until chunksX) {
                val builder = ChunkSnapshot.Builder(ChunkCoord(baseChunkX + cx, baseChunkZ + cz)).apply {
                    this.timestamp = timestamp
                    fillBiome(ChunkSnapshot.DEFAULT_BIOME)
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
                if (hasOpaque) result.add(builder.build())
            }
        }
        return result
    }

    private data class DimensionSource(val path: Path, val serverId: String, val dimension: DimensionId)
}

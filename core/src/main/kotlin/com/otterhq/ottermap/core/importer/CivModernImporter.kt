package com.otterhq.ottermap.core.importer

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.RegionCoord
import com.otterhq.ottermap.core.model.sanitizeId
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.storage.MergeEngine
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.concurrent.CompletableFuture
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Slim importer for CivModern SQLite databases.
 *
 * Intentionally avoids bundling `sqlite-jdbc` or `zstd-jni` native libraries in Stitchmap jars.
 * When optional SQLite JDBC and Zstd-JNI classes are present on the runtime classpath, imports
 * regions directly; otherwise returns [ImportResult.Unsupported] with a clear explanation.
 */
object CivModernImporter : MapImporter {
    override val id: String = "civmodern"
    override val displayName: String = "CivModern"

    private const val REGION_CHUNKS = 32
    private const val REGION_BLOCKS = REGION_CHUNKS * ChunkSnapshot.SIZE
    private const val MAP_DATA_SIZE = REGION_BLOCKS * REGION_BLOCKS * 4
    private const val Y_LEVELS_SIZE = REGION_BLOCKS * REGION_BLOCKS * 2
    private const val TIMESTAMPS_SIZE = REGION_CHUNKS * REGION_CHUNKS * 8

    override fun detectDataDirectory(minecraftDir: Path): Path? =
        listOf(
            minecraftDir.resolve("civmodern"),
            minecraftDir.resolve("config").resolve("civmodern")
        ).firstOrNull { it.isDirectory() }

    override fun importAsync(
        sourceDir: Path,
        storage: MapStorage,
        serverId: String,
        dimension: DimensionId,
        progress: ImportProgressCallback?
    ): CompletableFuture<ImportResult> = CompletableFuture.supplyAsync {
        val startMs = System.currentTimeMillis()
        val databases = discoverDatabases(sourceDir, serverId)
        if (databases.isEmpty()) {
            return@supplyAsync ImportResult.Success(
                id, 0, 0, 0, 0, System.currentTimeMillis() - startMs,
                "No CivModern map.sqlite databases found."
            )
        }

        val hasSqlite = isClassPresent("org.sqlite.JDBC")
        val zstdMethod = findZstdDecompressMethod()
        if (!hasSqlite || zstdMethod == null) {
            val missing = buildList {
                if (!hasSqlite) add("sqlite-jdbc")
                if (zstdMethod == null) add("zstd-jni")
            }.joinToString(" and ")
            return@supplyAsync ImportResult.Unsupported(
                id,
                "CivModern import requires optional runtime libraries ($missing), " +
                    "which are not bundled in slim Stitchmap jars. Found ${databases.size} database(s)."
            )
        }

        var totalRegions = 0
        var imported = 0
        var skipped = 0
        var errors = 0

        for (db in databases) {
            try {
                val counts = importDatabase(db, storage, dimension, progress, totalRegions, zstdMethod)
                totalRegions += counts.total
                imported += counts.imported
                skipped += counts.skipped
                errors += counts.errors
            } catch (_: Exception) {
                errors++
            }
        }

        val summary = "Scanned $totalRegions CivModern region(s) across ${databases.size} database(s); " +
            "imported $imported chunk(s), skipped $skipped older."
        ImportResult.Success(id, totalRegions, imported, skipped, errors, System.currentTimeMillis() - startMs, summary)
    }

    private fun discoverDatabases(sourceDir: Path, fallbackServerId: String): List<DatabaseSource> {
        val directDb = sourceDir.resolve("map.sqlite")
        if (directDb.isRegularFile()) return listOf(DatabaseSource(directDb, fallbackServerId))
        return try {
            sourceDir.listDirectoryEntries()
                .filter { it.isDirectory() }
                .mapNotNull { serverDir ->
                    val db = serverDir.resolve("map.sqlite")
                    if (db.isRegularFile()) DatabaseSource(db, sanitizeId(serverDir.name)) else null
                }
        } catch (_: IOException) {
            emptyList()
        }
    }

    private fun importDatabase(
        db: DatabaseSource,
        storage: MapStorage,
        dimension: DimensionId,
        progress: ImportProgressCallback?,
        previousTotal: Int,
        zstdDecompress: java.lang.reflect.Method
    ): ImportCounts {
        var imported = 0
        var skipped = 0
        var errors = 0

        val jdbcUrl = "jdbc:sqlite:${db.path.toAbsolutePath()}"
        DriverManager.getConnection(jdbcUrl).use { conn ->
            val regionKeys = HashSet<RegionCoord>()
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT DISTINCT x, z FROM regions").use { rs ->
                    while (rs.next()) {
                        regionKeys.add(RegionCoord(rs.getInt("x"), rs.getInt("z")))
                    }
                }
            }
            val total = regionKeys.size
            conn.prepareStatement("SELECT data FROM regions WHERE x = ? AND z = ? AND type = 'map'").use { mapStmt ->
                conn.prepareStatement("SELECT data FROM regions WHERE x = ? AND z = ? AND type = 'y_levels'").use { yStmt ->
                    conn.prepareStatement("SELECT data FROM regions WHERE x = ? AND z = ? AND type = 'chunk_timestamps'").use { tsStmt ->
                        var processed = 0
                        for (region in regionKeys) {
                            processed++
                            progress?.onProgress(
                                previousTotal + processed,
                                previousTotal + total,
                                "CivModern ${db.serverId} region (${region.x}, ${region.z})"
                            )
                            try {
                                val mapCompressed = getRegionBlob(mapStmt, region.x, region.z) ?: continue
                                val yCompressed = getRegionBlob(yStmt, region.x, region.z)
                                val tsCompressed = getRegionBlob(tsStmt, region.x, region.z)

                                val mapData = decompressInts(zstdDecompress, mapCompressed, MAP_DATA_SIZE)
                                if (mapData == null) {
                                    errors++
                                    continue
                                }
                                val yLevels = yCompressed?.let { decompressShorts(zstdDecompress, it, Y_LEVELS_SIZE) }
                                val timestamps = tsCompressed?.let { decompressLongs(zstdDecompress, it, TIMESTAMPS_SIZE) }
                                val chunks = convertRegion(region, mapData, yLevels, timestamps)
                                if (chunks.isNotEmpty()) {
                                    val res = MergeEngine.mergeChunks(storage, db.serverId, dimension, chunks)
                                    imported += res.added + res.updated
                                    skipped += res.skippedOlder
                                    errors += res.failed
                                }
                            } catch (_: Exception) {
                                errors++
                            }
                        }
                    }
                }
            }
            return ImportCounts(total, imported, skipped, errors)
        }
    }

    private fun getRegionBlob(stmt: PreparedStatement, x: Int, z: Int): ByteArray? {
        stmt.setInt(1, x)
        stmt.setInt(2, z)
        return stmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes("data") else null }
    }

    private fun decompressBytes(
        zstdDecompress: java.lang.reflect.Method,
        compressed: ByteArray,
        expectedSize: Int
    ): ByteArray? = runCatching {
        val result = zstdDecompress.invoke(null, compressed, expectedSize) as? ByteArray
        result?.takeIf { it.size >= expectedSize }
    }.getOrNull()

    private fun decompressInts(method: java.lang.reflect.Method, compressed: ByteArray, expectedSize: Int): IntArray? {
        val raw = decompressBytes(method, compressed, expectedSize) ?: return null
        val buf = ByteBuffer.wrap(raw, 0, expectedSize).order(ByteOrder.BIG_ENDIAN).asIntBuffer()
        return IntArray(buf.remaining()).also { buf.get(it) }
    }

    private fun decompressShorts(method: java.lang.reflect.Method, compressed: ByteArray, expectedSize: Int): ShortArray? {
        val raw = decompressBytes(method, compressed, expectedSize) ?: return null
        val buf = ByteBuffer.wrap(raw, 0, expectedSize).order(ByteOrder.BIG_ENDIAN).asShortBuffer()
        return ShortArray(buf.remaining()).also { buf.get(it) }
    }

    private fun decompressLongs(method: java.lang.reflect.Method, compressed: ByteArray, expectedSize: Int): LongArray? {
        val raw = decompressBytes(method, compressed, expectedSize) ?: return null
        val buf = ByteBuffer.wrap(raw, 0, expectedSize).order(ByteOrder.BIG_ENDIAN).asLongBuffer()
        return LongArray(buf.remaining()).also { buf.get(it) }
    }

    private fun convertRegion(
        region: RegionCoord,
        mapData: IntArray,
        yLevels: ShortArray?,
        timestamps: LongArray?
    ): List<ChunkSnapshot> = buildList {
        val baseChunkX = region.x * REGION_CHUNKS
        val baseChunkZ = region.z * REGION_CHUNKS
        val now = System.currentTimeMillis()
        for (cz in 0 until REGION_CHUNKS) {
            for (cx in 0 until REGION_CHUNKS) {
                val tsIdx = cz * REGION_CHUNKS + cx
                val ts = timestamps?.getOrNull(tsIdx)?.takeIf { it > 0L } ?: now
                val builder = ChunkSnapshot.Builder(ChunkCoord(baseChunkX + cx, baseChunkZ + cz)).apply {
                    timestamp = ts
                    fillBiome(ChunkSnapshot.DEFAULT_BIOME)
                }
                var hasOpaque = false
                for (lz in 0 until ChunkSnapshot.SIZE) {
                    for (lx in 0 until ChunkSnapshot.SIZE) {
                        val bx = cx * ChunkSnapshot.SIZE + lx
                        val bz = cz * ChunkSnapshot.SIZE + lz
                        val idx = bz * REGION_BLOCKS + bx
                        val argb = mapData.getOrNull(idx) ?: continue
                        if ((argb ushr 24) < 16) continue
                        val height = yLevels?.getOrNull(idx)?.toInt() ?: 64
                        builder.setColumn(lx, lz, "minecraft:stone", height, 15, Argb(argb).opaque())
                        hasOpaque = true
                    }
                }
                if (hasOpaque) add(builder.build())
            }
        }
    }

    private fun isClassPresent(name: String): Boolean =
        runCatching { Class.forName(name, false, CivModernImporter::class.java.classLoader) }.isSuccess

    private fun findZstdDecompressMethod(): java.lang.reflect.Method? = runCatching {
        val cls = Class.forName("com.github.luben.zstd.Zstd", false, CivModernImporter::class.java.classLoader)
        cls.getMethod("decompress", ByteArray::class.java, Int::class.javaPrimitiveType)
    }.getOrNull()

    private data class DatabaseSource(val path: Path, val serverId: String)
    private data class ImportCounts(val total: Int, val imported: Int, val skipped: Int, val errors: Int)
}

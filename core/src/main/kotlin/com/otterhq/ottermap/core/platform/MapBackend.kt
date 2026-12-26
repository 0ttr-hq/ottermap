package com.otterhq.ottermap.core.platform

import com.otterhq.ottermap.core.config.ConfigStore
import com.otterhq.ottermap.core.config.OtterMapConfig
import com.otterhq.ottermap.core.importer.CivModernImporter
import com.otterhq.ottermap.core.importer.JourneyMapImporter
import com.otterhq.ottermap.core.importer.MapImporter
import com.otterhq.ottermap.core.importer.VoxelMapImporter
import com.otterhq.ottermap.core.importer.XaerosImporter
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.radar.RadarModel
import com.otterhq.ottermap.core.render.MinimapPresenter
import com.otterhq.ottermap.core.render.TileCache
import com.otterhq.ottermap.core.render.TileRenderer
import com.otterhq.ottermap.core.sharing.ShareSessionController
import com.otterhq.ottermap.core.sharing.ShareTransport
import com.otterhq.ottermap.core.storage.HistoryManager
import com.otterhq.ottermap.core.storage.MapStorage
import com.otterhq.ottermap.core.waypoint.WaypointManager
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared client backend coordinating config, storage, history, waypoints, tiles, radar,
 * minimap presentation, sharing, and importers without any Minecraft/Fabric imports.
 */
class MapBackend(
    val host: PlatformHost,
    shareTransport: ShareTransport,
    fallbackColorResolver: ((String) -> Int?)? = null
) {
    val configStore = ConfigStore(host.configDir.resolve("stitchmap.json"))
    val config: OtterMapConfig get() = configStore.current

    private val storageRoot = host.gameDir.resolve("stitchmap")
    val historyManager: HistoryManager
    val storage: MapStorage
    val waypointManager: WaypointManager
    val tileRenderer: TileRenderer
    val tileCache: TileCache
    val radarModel = RadarModel()
    val minimapPresenter = MinimapPresenter()
    val shareController: ShareSessionController
    val importers: Map<String, MapImporter>

    private val capturedChunksCounter = AtomicLong(0L)

    init {
        val loaded = configStore.load()
        historyManager = HistoryManager(
            enabled = loaded.storage.historyEnabled,
            maxEntriesPerChunk = loaded.storage.maxHistoryPerChunk,
            maxAgeDays = loaded.storage.maxHistoryAgeDays
        )
        configStore.addChangeListener { updated ->
            historyManager.updateSettings(
                enabled = updated.storage.historyEnabled,
                maxEntriesPerChunk = updated.storage.maxHistoryPerChunk,
                maxAgeDays = updated.storage.maxHistoryAgeDays
            )
        }
        storage = MapStorage(storageRoot, historyManager)
        waypointManager = WaypointManager(storageRoot)
        tileRenderer = TileRenderer(storage, fallbackColorResolver)
        tileCache = TileCache(tileRenderer) { configStore.current }
        storage.addChunkUpdateListener { serverId, dimension, coord ->
            tileCache.invalidateChunk(serverId, dimension, coord)
        }
        shareController = ShareSessionController(
            storage = storage,
            configProvider = { configStore.current },
            serverIdProvider = { host.currentServerId() },
            transport = shareTransport,
            onWarn = { host.warn(it) }
        )
        importers = linkedMapOf(
            XaerosImporter.id to XaerosImporter,
            JourneyMapImporter.id to JourneyMapImporter,
            CivModernImporter.id to CivModernImporter,
            VoxelMapImporter.id to VoxelMapImporter
        )
    }

    fun recordCapturedChunk(serverId: String, dimension: DimensionId, snapshot: ChunkSnapshot) {
        storage.saveChunk(serverId, dimension, snapshot)
        capturedChunksCounter.incrementAndGet()
    }

    fun stats(): BackendStats = BackendStats(
        capturedChunks = capturedChunksCounter.get(),
        tileCacheVersion = tileCache.version,
        activeServerId = host.currentServerId()
    )

    fun onWorldJoin(serverId: String) {
        radarModel.clear()
        shareController.reset()
        minimapPresenter.invalidate()
        if (historyManager.isEnabled) {
            CompletableFuture.runAsync {
                try {
                    for (dim in storage.listDimensions(serverId)) {
                        historyManager.pruneDimension(storage.dimensionDir(serverId, dim))
                    }
                } catch (ex: IOException) {
                    host.warn("History prune failed for $serverId: ${ex.message}")
                }
            }
        }
    }

    fun onWorldDisconnect() {
        radarModel.clear()
        shareController.reset()
        minimapPresenter.invalidate()
        try {
            storage.flushAll()
        } catch (ex: IOException) {
            host.warn("Failed flushing map storage on disconnect: ${ex.message}")
        }
    }

    fun shutdown() {
        shareController.shutdown()
        tileCache.shutdown()
        try {
            storage.close()
        } catch (ex: IOException) {
            host.warn("Failed closing map storage: ${ex.message}")
        }
    }
}

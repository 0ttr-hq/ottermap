package com.otterhq.ottermap;

import com.otterhq.ottermap.capture.CaptureScheduler;
import com.otterhq.ottermap.command.OtterMapCommands;
import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.importer.CivModernImporter;
import com.otterhq.ottermap.importer.JourneyMapImporter;
import com.otterhq.ottermap.importer.MapImporter;
import com.otterhq.ottermap.importer.VoxelMapImporter;
import com.otterhq.ottermap.importer.XaerosImporter;
import com.otterhq.ottermap.keybind.KeyBindings;
import com.otterhq.ottermap.radar.EntityTracker;
import com.otterhq.ottermap.radar.RadarRenderer;
import com.otterhq.ottermap.render.MinimapRenderer;
import com.otterhq.ottermap.render.TileCache;
import com.otterhq.ottermap.render.TileRenderer;
import com.otterhq.ottermap.sharing.SharingManager;
import com.otterhq.ottermap.storage.HistoryManager;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.waypoint.WaypointManager;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.WorldSavePath;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Client entrypoint wiring configuration, storage, capture, rendering, radar, sharing,
 * importers, key bindings, and commands.
 */
public final class OtterMapClient implements ClientModInitializer {
    private static OtterMapConfig config;
    private static Path configPath;
    private static Path gameDir;
    private static HistoryManager historyManager;
    private static MapStorage storage;
    private static WaypointManager waypointManager;
    private static TileRenderer tileRenderer;
    private static TileCache tileCache;
    private static EntityTracker entityTracker;
    private static RadarRenderer radarRenderer;
    private static MinimapRenderer minimapRenderer;
    private static CaptureScheduler captureScheduler;
    private static SharingManager sharingManager;
    private static Map<String, MapImporter> importers = Collections.emptyMap();
    private static volatile String activeServerId = "default";

    @Override
    public void onInitializeClient() {
        gameDir = FabricLoader.getInstance().getGameDir();
        configPath = FabricLoader.getInstance().getConfigDir().resolve("ottermap.json");
        config = OtterMapConfig.load(configPath);

        Path storageRoot = gameDir.resolve("ottermap");
        historyManager = new HistoryManager(
                config.storage.historyEnabled,
                config.storage.maxHistoryPerChunk,
                config.storage.maxHistoryAgeDays
        );
        storage = new MapStorage(storageRoot, historyManager);
        waypointManager = new WaypointManager(storageRoot);
        tileRenderer = new TileRenderer(storage);
        tileCache = new TileCache(tileRenderer, config);
        storage.addChunkUpdateListener(tileCache::invalidateChunk);

        entityTracker = new EntityTracker(config);
        radarRenderer = new RadarRenderer(config);
        minimapRenderer = new MinimapRenderer(
                config, tileCache, waypointManager, entityTracker, radarRenderer, OtterMapClient::getCurrentServerId);
        captureScheduler = new CaptureScheduler(storage, config, OtterMapClient::getCurrentServerId);
        sharingManager = new SharingManager(storage, config, OtterMapClient::getCurrentServerId);

        Map<String, MapImporter> registry = new LinkedHashMap<>();
        registerImporter(registry, new XaerosImporter());
        registerImporter(registry, new JourneyMapImporter());
        registerImporter(registry, new CivModernImporter());
        registerImporter(registry, new VoxelMapImporter());
        importers = Collections.unmodifiableMap(registry);

        KeyBindings.register();
        captureScheduler.registerEvents();
        minimapRenderer.register();
        sharingManager.registerReceiver();
        OtterMapCommands.register();

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            activeServerId = resolveServerId(client);
            captureScheduler.resetSession();
            entityTracker.clear();
            sharingManager.reset();
            pruneHistoryAsync(activeServerId);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            captureScheduler.resetSession();
            entityTracker.clear();
            sharingManager.reset();
            try {
                storage.flushAll();
            } catch (IOException ex) {
                OtterMap.LOGGER.warn("Failed flushing map storage on disconnect: {}", ex.getMessage());
            }
            activeServerId = "default";
        });

        Runtime.getRuntime().addShutdownHook(new Thread(OtterMapClient::shutdownAll, "ottermap-shutdown"));
        OtterMap.LOGGER.info("OtterMap client initialized.");
    }

    public static OtterMapConfig getConfig() {
        return config;
    }

    public static Path getGameDir() {
        return gameDir;
    }

    public static MapStorage getStorage() {
        return storage;
    }

    public static TileCache getTileCache() {
        return tileCache;
    }

    public static WaypointManager getWaypointManager() {
        return waypointManager;
    }

    public static SharingManager getSharingManager() {
        return sharingManager;
    }

    public static Map<String, MapImporter> getImporters() {
        return importers;
    }

    public static String getCurrentServerId() {
        return activeServerId;
    }

    public static void applyAndSaveConfig() {
        if (config == null || configPath == null) {
            return;
        }
        config.validate();
        if (historyManager != null) {
            historyManager.updateSettings(
                    config.storage.historyEnabled,
                    config.storage.maxHistoryPerChunk,
                    config.storage.maxHistoryAgeDays
            );
        }
        try {
            config.save(configPath);
        } catch (IOException ex) {
            OtterMap.LOGGER.warn("Failed saving ottermap.json: {}", ex.getMessage());
        }
    }

    private static String resolveServerId(MinecraftClient client) {
        if (client == null) {
            return "default";
        }
        ServerInfo entry = client.getCurrentServerEntry();
        if (entry != null && entry.address != null && !entry.address.isBlank()) {
            return MapStorage.sanitizeId(entry.address);
        }
        IntegratedServer integrated = client.getServer();
        if (integrated != null) {
            Path root = integrated.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
            Path name = root.getFileName();
            if (name != null) {
                return MapStorage.sanitizeId("sp_" + name.toString());
            }
        }
        return "default";
    }

    private static void pruneHistoryAsync(String serverId) {
        if (historyManager == null || !historyManager.isEnabled() || storage == null) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                for (String dim : storage.listDimensions(serverId)) {
                    historyManager.pruneDimension(storage.getDimensionDir(serverId, dim));
                }
            } catch (IOException ex) {
                OtterMap.LOGGER.warn("History prune failed for {}: {}", serverId, ex.getMessage());
            }
        });
    }

    private static void registerImporter(Map<String, MapImporter> registry, MapImporter importer) {
        registry.put(importer.getId(), importer);
    }

    private static void shutdownAll() {
        if (captureScheduler != null) {
            captureScheduler.shutdown();
        }
        if (sharingManager != null) {
            sharingManager.shutdown();
        }
        if (tileCache != null) {
            tileCache.shutdown();
        }
        if (storage != null) {
            try {
                storage.close();
            } catch (IOException ex) {
                OtterMap.LOGGER.warn("Failed closing map storage: {}", ex.getMessage());
            }
        }
    }
}

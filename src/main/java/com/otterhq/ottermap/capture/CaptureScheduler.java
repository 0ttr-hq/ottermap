package com.otterhq.ottermap.capture;

import com.otterhq.ottermap.OtterMap;
import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.world.chunk.WorldChunk;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Hooks client chunk lifecycle events, throttles captures per chunk, and encodes/persists
 * snapshots asynchronously on a dedicated background daemon thread.
 */
public final class CaptureScheduler {
    private static final int QUEUE_CAPACITY = 256;
    private static final int RECAPTURE_RADIUS_CHUNKS = 3;
    private static final int RECAPTURE_TICK_INTERVAL = 20;

    private final MapStorage storage;
    private final OtterMapConfig config;
    private final Supplier<String> serverIdSupplier;
    private final ConcurrentHashMap<Long, Long> lastCaptureMillis = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor;

    private int tickCounter;
    private String lastSessionKey = "";

    public CaptureScheduler(MapStorage storage, OtterMapConfig config, Supplier<String> serverIdSupplier) {
        this.storage = storage;
        this.config = config;
        this.serverIdSupplier = serverIdSupplier;
        this.executor = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "ottermap-capture");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy()
        );
    }

    public void registerEvents() {
        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> scheduleCapture(world, chunk));
        ClientChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            long key = MapStorage.packChunkPos(chunk.getPos().x, chunk.getPos().z);
            lastCaptureMillis.remove(key);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    public void resetSession() {
        lastCaptureMillis.clear();
        lastSessionKey = "";
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    private void onClientTick(MinecraftClient client) {
        if (client.world == null || client.player == null) {
            return;
        }
        tickCounter++;
        if (tickCounter < RECAPTURE_TICK_INTERVAL) {
            return;
        }
        tickCounter = 0;

        int playerChunkX = client.player.getChunkPos().x;
        int playerChunkZ = client.player.getChunkPos().z;
        for (int dz = -RECAPTURE_RADIUS_CHUNKS; dz <= RECAPTURE_RADIUS_CHUNKS; dz++) {
            for (int dx = -RECAPTURE_RADIUS_CHUNKS; dx <= RECAPTURE_RADIUS_CHUNKS; dx++) {
                WorldChunk chunk = client.world.getChunkManager().getWorldChunk(playerChunkX + dx, playerChunkZ + dz);
                if (chunk != null) {
                    scheduleCapture(client.world, chunk);
                }
            }
        }
    }

    private void scheduleCapture(ClientWorld world, WorldChunk chunk) {
        if (world == null || chunk == null) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        String serverId = serverIdSupplier.get();
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        String dimension = world.getRegistryKey().getValue().toString();
        String sessionKey = serverId + "|" + dimension;
        if (!sessionKey.equals(lastSessionKey)) {
            lastCaptureMillis.clear();
            lastSessionKey = sessionKey;
        }

        long chunkKey = MapStorage.packChunkPos(chunk.getPos().x, chunk.getPos().z);
        long now = System.currentTimeMillis();
        long interval = Math.max(100L, config.capture.interval);
        Long previous = lastCaptureMillis.get(chunkKey);
        if (previous != null && (now - previous) < interval) {
            return;
        }
        lastCaptureMillis.put(chunkKey, now);

        int playerY = client.player != null ? client.player.getBlockY() : 64;
        ChunkCapture.RawChunkSnapshot snapshot = ChunkCapture.snapshotChunk(world, chunk, serverId, dimension, playerY);

        if (config.capture.backgroundThread) {
            executor.execute(() -> persistSnapshot(snapshot));
        } else {
            persistSnapshot(snapshot);
        }
    }

    private void persistSnapshot(ChunkCapture.RawChunkSnapshot snapshot) {
        try {
            ChunkData chunkData = ChunkCapture.buildChunkData(snapshot);
            storage.saveChunk(snapshot.serverId(), snapshot.dimension(), chunkData);
        } catch (IOException ex) {
            OtterMap.LOGGER.warn("Failed to persist chunk ({}, {}): {}",
                    snapshot.chunkX(), snapshot.chunkZ(), ex.getMessage());
        }
    }
}

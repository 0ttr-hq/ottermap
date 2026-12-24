package com.otterhq.ottermap.render;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Renders 16x16-chunk (256x256-pixel) map tiles asynchronously on background daemon threads.
 */
public final class TileRenderer {
    public static final int TILE_CHUNKS = 16;
    public static final int TILE_PIXELS = TILE_CHUNKS * ChunkData.SIZE;
    private static final int WORKER_THREADS = 2;

    private final MapStorage storage;
    private final ExecutorService executor;

    public TileRenderer(MapStorage storage) {
        this.storage = storage;
        AtomicInteger counter = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(WORKER_THREADS, runnable -> {
            Thread thread = new Thread(runnable, "ottermap-tile-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    public record TileKey(String serverId, String dimension, int tileX, int tileZ, boolean surfaceMode) {
    }

    public void submitRender(TileKey key, BiConsumer<TileKey, int[]> onComplete) {
        executor.execute(() -> {
            int[] pixels = renderTilePixels(key);
            onComplete.accept(key, pixels);
        });
    }

    public int[] renderTilePixels(TileKey key) {
        int[] pixels = new int[TILE_PIXELS * TILE_PIXELS];
        int baseChunkX = key.tileX() * TILE_CHUNKS;
        int baseChunkZ = key.tileZ() * TILE_CHUNKS;

        ChunkData[][] chunks = new ChunkData[TILE_CHUNKS][TILE_CHUNKS];
        int[] northEdgeRow = new int[TILE_PIXELS];
        boolean[] hasNorthEdge = new boolean[TILE_PIXELS];

        // Load chunks within this tile plus the row directly north for seamless slope shading.
        for (int cz = 0; cz < TILE_CHUNKS; cz++) {
            for (int cx = 0; cx < TILE_CHUNKS; cx++) {
                chunks[cz][cx] = loadChunkSafe(key.serverId(), key.dimension(), baseChunkX + cx, baseChunkZ + cz);
            }
        }
        for (int cx = 0; cx < TILE_CHUNKS; cx++) {
            ChunkData north = loadChunkSafe(key.serverId(), key.dimension(), baseChunkX + cx, baseChunkZ - 1);
            if (north != null) {
                for (int lx = 0; lx < ChunkData.SIZE; lx++) {
                    int px = cx * ChunkData.SIZE + lx;
                    northEdgeRow[px] = north.getHeight(lx, ChunkData.SIZE - 1);
                    hasNorthEdge[px] = true;
                }
            }
        }

        for (int cz = 0; cz < TILE_CHUNKS; cz++) {
            for (int cx = 0; cx < TILE_CHUNKS; cx++) {
                ChunkData chunk = chunks[cz][cx];
                if (chunk == null) {
                    continue;
                }
                int tileBaseX = cx * ChunkData.SIZE;
                int tileBaseZ = cz * ChunkData.SIZE;

                for (int lz = 0; lz < ChunkData.SIZE; lz++) {
                    int py = tileBaseZ + lz;
                    for (int lx = 0; lx < ChunkData.SIZE; lx++) {
                        int px = tileBaseX + lx;
                        int northHeight;
                        if (lz > 0) {
                            northHeight = chunk.getHeight(lx, lz - 1);
                        } else if (cz > 0 && chunks[cz - 1][cx] != null) {
                            northHeight = chunks[cz - 1][cx].getHeight(lx, ChunkData.SIZE - 1);
                        } else if (cz == 0 && hasNorthEdge[px]) {
                            northHeight = northEdgeRow[px];
                        } else {
                            northHeight = chunk.getHeight(lx, lz);
                        }
                        pixels[py * TILE_PIXELS + px] = BlockColors.resolveColumnColor(
                                chunk, lx, lz, northHeight, key.surfaceMode());
                    }
                }
            }
        }
        return pixels;
    }

    private ChunkData loadChunkSafe(String serverId, String dimension, int chunkX, int chunkZ) {
        try {
            Optional<ChunkData> opt = storage.getChunk(serverId, dimension, chunkX, chunkZ);
            return opt.orElse(null);
        } catch (IOException ex) {
            return null;
        }
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}

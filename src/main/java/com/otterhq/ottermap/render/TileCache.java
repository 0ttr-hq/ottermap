package com.otterhq.ottermap.render;

import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.storage.MapStorage;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.client.texture.TextureManager;
import net.minecraft.util.Identifier;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded LRU cache holding CPU pixel buffers (for fast minimap compositing) and lazily uploaded
 * OpenGL textures (for the fullscreen map screen). All GPU texture mutations run on the render thread.
 */
public final class TileCache {
    private final TileRenderer renderer;
    private final OtterMapConfig config;
    private final Object lock = new Object();
    private final LinkedHashMap<TileRenderer.TileKey, TileEntry> entries = new LinkedHashMap<>(64, 0.75f, true);
    private final Set<TileRenderer.TileKey> inFlight = new HashSet<>();
    private final ConcurrentLinkedQueue<PendingUpload> pendingUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Identifier> pendingDestroys = new ConcurrentLinkedQueue<>();
    private final AtomicLong version = new AtomicLong(0L);
    private final AtomicLong textureSeq = new AtomicLong(0L);

    public TileCache(TileRenderer renderer, OtterMapConfig config) {
        this.renderer = renderer;
        this.config = config;
    }

    public long getVersion() {
        return version.get();
    }

    /**
     * Returns cached ARGB pixels for the requested tile or null while queueing an async render.
     */
    public int[] getTilePixels(String serverId, String dimension, int tileX, int tileZ, boolean surfaceMode) {
        String normServer = MapStorage.sanitizeId(serverId);
        String normDim = MapStorage.normalizeDimensionId(dimension);
        TileRenderer.TileKey key = new TileRenderer.TileKey(normServer, normDim, tileX, tileZ, surfaceMode);

        TileEntry entry;
        synchronized (lock) {
            entry = entries.get(key);
            if (entry == null || entry.dirty) {
                scheduleLocked(key);
            }
            return entry != null ? entry.pixels : null;
        }
    }

    /**
     * Returns the registered GPU texture {@link Identifier} for the tile if uploaded, otherwise null.
     */
    public Identifier getTileTexture(String serverId, String dimension, int tileX, int tileZ, boolean surfaceMode) {
        String normServer = MapStorage.sanitizeId(serverId);
        String normDim = MapStorage.normalizeDimensionId(dimension);
        TileRenderer.TileKey key = new TileRenderer.TileKey(normServer, normDim, tileX, tileZ, surfaceMode);

        synchronized (lock) {
            TileEntry entry = entries.get(key);
            if (entry == null || entry.dirty) {
                scheduleLocked(key);
            }
            return entry != null ? entry.textureId : null;
        }
    }

    /**
     * Marks tiles affected by a chunk update (including its south neighbor for slope shading) dirty.
     */
    public void invalidateChunk(String serverId, String dimension, int chunkX, int chunkZ) {
        String normServer = MapStorage.sanitizeId(serverId);
        String normDim = MapStorage.normalizeDimensionId(dimension);
        if (chunkX == Integer.MIN_VALUE && chunkZ == Integer.MIN_VALUE) {
            clear(normServer, normDim);
            return;
        }
        int tileX = Math.floorDiv(chunkX, TileRenderer.TILE_CHUNKS);
        int tileZ = Math.floorDiv(chunkZ, TileRenderer.TILE_CHUNKS);
        int southTileZ = Math.floorDiv(chunkZ + 1, TileRenderer.TILE_CHUNKS);

        synchronized (lock) {
            for (boolean surfaceMode : new boolean[]{true, false}) {
                markDirtyLocked(new TileRenderer.TileKey(normServer, normDim, tileX, tileZ, surfaceMode));
                if (southTileZ != tileZ) {
                    markDirtyLocked(new TileRenderer.TileKey(normServer, normDim, tileX, southTileZ, surfaceMode));
                }
            }
        }
    }

    /**
     * Applies queued GPU uploads and destroys evicted textures. Must run on the render thread.
     */
    public void processPendingGpuOps(int maxUploadsPerFrame) {
        TextureManager textureManager = MinecraftClient.getInstance().getTextureManager();
        Identifier destroyId;
        while ((destroyId = pendingDestroys.poll()) != null) {
            textureManager.destroyTexture(destroyId);
        }

        int uploaded = 0;
        PendingUpload upload;
        while (uploaded < maxUploadsPerFrame && (upload = pendingUploads.poll()) != null) {
            TileEntry entry;
            int[] pixelsSnapshot;
            synchronized (lock) {
                entry = entries.get(upload.key);
                if (entry == null || entry.pixels != upload.pixels) {
                    continue;
                }
                // Snapshot under lock to prevent eviction racing with the GPU upload below.
                pixelsSnapshot = entry.pixels;
            }
            uploadToGpu(textureManager, entry, pixelsSnapshot);
            uploaded++;
        }
    }

    public void clear(String serverId, String dimension) {
        synchronized (lock) {
            Iterator<Map.Entry<TileRenderer.TileKey, TileEntry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<TileRenderer.TileKey, TileEntry> e = it.next();
                TileRenderer.TileKey key = e.getKey();
                boolean serverMatch = serverId == null || serverId.isEmpty() || key.serverId().equals(serverId);
                boolean dimMatch = dimension == null || dimension.isEmpty() || key.dimension().equals(dimension);
                if (serverMatch && dimMatch) {
                    enqueueDestroy(e.getValue());
                    it.remove();
                }
            }
            inFlight.removeIf(key -> (serverId == null || serverId.isEmpty() || key.serverId().equals(serverId))
                    && (dimension == null || dimension.isEmpty() || key.dimension().equals(dimension)));
        }
        version.incrementAndGet();
    }

    public void clearAll() {
        clear(null, null);
    }

    public void shutdown() {
        clearAll();
        renderer.shutdown();
    }

    private void markDirtyLocked(TileRenderer.TileKey key) {
        TileEntry entry = entries.get(key);
        if (entry != null) {
            entry.dirty = true;
        }
    }

    private void scheduleLocked(TileRenderer.TileKey key) {
        if (!inFlight.add(key)) {
            return;
        }
        renderer.submitRender(key, this::onRenderComplete);
    }

    private void onRenderComplete(TileRenderer.TileKey key, int[] pixels) {
        synchronized (lock) {
            inFlight.remove(key);
            TileEntry entry = entries.get(key);
            if (entry == null) {
                entry = new TileEntry(key);
                entries.put(key, entry);
                entry.dirty = false;
            } else if (entry.dirty) {
                // A chunk invalidation arrived while this render was in-flight.
                // Keep dirty=true so the next getTilePixels re-renders with fresh data.
                // Still update pixels so we have *something* to show.
            } else {
                entry.dirty = false;
            }
            entry.pixels = pixels;
            evictExcessLocked();
            pendingUploads.add(new PendingUpload(key, pixels));
        }
        version.incrementAndGet();
    }

    private void evictExcessLocked() {
        int maxEntries = Math.max(16, config.rendering.tileCacheSize);
        Iterator<Map.Entry<TileRenderer.TileKey, TileEntry>> it = entries.entrySet().iterator();
        while (entries.size() > maxEntries && it.hasNext()) {
            Map.Entry<TileRenderer.TileKey, TileEntry> eldest = it.next();
            enqueueDestroy(eldest.getValue());
            it.remove();
        }
    }

    private void enqueueDestroy(TileEntry entry) {
        if (entry.textureId != null) {
            pendingDestroys.add(entry.textureId);
            entry.textureId = null;
            entry.texture = null;
        }
    }

    private void uploadToGpu(TextureManager textureManager, TileEntry entry, int[] pixels) {
        int size = TileRenderer.TILE_PIXELS;
        NativeImage image;
        boolean register;
        synchronized (lock) {
            if (entry.texture == null || entry.texture.getImage() == null) {
                image = new NativeImage(NativeImage.Format.RGBA, size, size, false);
                entry.texture = new NativeImageBackedTexture(image);
                entry.textureId = Identifier.of("ottermap", "dynamic/tile_" + textureSeq.incrementAndGet());
                register = true;
            } else {
                image = entry.texture.getImage();
                if (image == null) {
                    // Texture was closed between the check and here; skip upload.
                    return;
                }
                register = false;
            }
        }

        for (int y = 0; y < size; y++) {
            int rowOffset = y * size;
            for (int x = 0; x < size; x++) {
                image.setColorArgb(x, y, pixels[rowOffset + x]);
            }
        }
        entry.texture.upload();
        if (register) {
            textureManager.registerTexture(entry.textureId, entry.texture);
        }
    }

    private record PendingUpload(TileRenderer.TileKey key, int[] pixels) {
    }

    private static final class TileEntry {
        final TileRenderer.TileKey key;
        volatile int[] pixels;
        volatile boolean dirty;
        volatile Identifier textureId;
        NativeImageBackedTexture texture;

        TileEntry(TileRenderer.TileKey key) {
            this.key = key;
        }
    }
}

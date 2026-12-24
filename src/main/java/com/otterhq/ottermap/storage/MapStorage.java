package com.otterhq.ottermap.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Thread-safe manager for OtterMap region files, metadata, and chunk history.
 *
 * <p>Directory layout:
 * <pre>
 * &lt;rootDir&gt;/
 *   &lt;server-id&gt;/
 *     &lt;dimension&gt;/
 *       regions/r.&lt;rx&gt;.&lt;rz&gt;.ottermap
 *       history/h.&lt;rx&gt;.&lt;rz&gt;.ottermap-hist
 *       metadata.json
 * </pre>
 */
public final class MapStorage implements AutoCloseable {
    private static final int DEFAULT_MAX_OPEN_REGIONS = 64;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path rootDir;
    private final HistoryManager historyManager;
    private final int maxOpenRegions;
    private final Object regionsLock = new Object();
    private final LinkedHashMap<RegionKey, RegionHandle> openRegions = new LinkedHashMap<>(32, 0.75f, true);
    private final CopyOnWriteArrayList<ChunkUpdateListener> updateListeners = new CopyOnWriteArrayList<>();

    public MapStorage(Path rootDir, HistoryManager historyManager) {
        this(rootDir, historyManager, DEFAULT_MAX_OPEN_REGIONS);
    }

    public MapStorage(Path rootDir, HistoryManager historyManager, int maxOpenRegions) {
        this.rootDir = rootDir;
        this.historyManager = historyManager;
        this.maxOpenRegions = Math.max(4, maxOpenRegions);
    }

    public Path getRootDir() {
        return rootDir;
    }

    public HistoryManager getHistoryManager() {
        return historyManager;
    }

    public void addChunkUpdateListener(ChunkUpdateListener listener) {
        if (listener != null) {
            updateListeners.add(listener);
        }
    }

    public void removeChunkUpdateListener(ChunkUpdateListener listener) {
        updateListeners.remove(listener);
    }

    public Path getServerDir(String serverId) {
        return rootDir.resolve(sanitizeId(serverId));
    }

    public Path getDimensionDir(String serverId, String dimension) {
        return getServerDir(serverId).resolve(normalizeDimensionId(dimension));
    }

    public Path getRegionsDir(String serverId, String dimension) {
        return getDimensionDir(serverId, dimension).resolve("regions");
    }

    /**
     * Persists a chunk snapshot, archives its previous state in history if enabled,
     * updates metadata, and notifies registered listeners.
     */
    public void saveChunk(String serverId, String dimension, ChunkData chunk) throws IOException {
        if (chunk == null) {
            throw new IllegalArgumentException("Chunk must not be null");
        }
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        RegionKey key = new RegionKey(normServer, normDim, chunk.regionX(), chunk.regionZ());
        Optional<ChunkData> previous;

        RegionHandle handle = acquireRegion(key, true);
        try {
            previous = handle.regionFile.writeChunk(chunk);
        } finally {
            releaseRegion(handle);
        }

        Path dimDir = getDimensionDir(normServer, normDim);
        if (previous.isPresent() && historyManager.isEnabled()) {
            historyManager.recordPreviousVersion(dimDir, previous.get(), chunk);
        }
        touchMetadata(normServer, normDim, chunk.getTimestamp());
        notifyChunkUpdated(normServer, normDim, chunk.getChunkX(), chunk.getChunkZ());
    }

    /**
     * Atomically writes a chunk only if absent or strictly newer than the stored timestamp.
     */
    public MergeEngine.MergeOutcome saveChunkIfNewer(String serverId, String dimension, ChunkData chunk)
            throws IOException {
        if (chunk == null) {
            throw new IllegalArgumentException("Chunk must not be null");
        }
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        RegionKey key = new RegionKey(normServer, normDim, chunk.regionX(), chunk.regionZ());
        RegionFile.WriteIfNewerResult result;

        RegionHandle handle = acquireRegion(key, true);
        try {
            result = handle.regionFile.writeChunkIfNewer(chunk);
        } finally {
            releaseRegion(handle);
        }

        if (result.outcome() != MergeEngine.MergeOutcome.SKIPPED_OLDER) {
            Path dimDir = getDimensionDir(normServer, normDim);
            if (result.previous().isPresent() && historyManager.isEnabled()) {
                historyManager.recordPreviousVersion(dimDir, result.previous().get(), chunk);
            }
            touchMetadata(normServer, normDim, chunk.getTimestamp());
            notifyChunkUpdated(normServer, normDim, chunk.getChunkX(), chunk.getChunkZ());
        }
        return result.outcome();
    }

    public Optional<ChunkData> getChunk(String serverId, String dimension, int chunkX, int chunkZ) throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        RegionKey key = new RegionKey(normServer, normDim, chunkX >> 5, chunkZ >> 5);
        RegionHandle handle = acquireRegion(key, false);
        if (handle == null) {
            return Optional.empty();
        }
        try {
            return handle.regionFile.readChunk(chunkX & 31, chunkZ & 31);
        } finally {
            releaseRegion(handle);
        }
    }

    public long getChunkTimestamp(String serverId, String dimension, int chunkX, int chunkZ) throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        RegionKey key = new RegionKey(normServer, normDim, chunkX >> 5, chunkZ >> 5);
        RegionHandle handle = acquireRegion(key, false);
        if (handle == null) {
            return 0L;
        }
        try {
            return handle.regionFile.getTimestamp(chunkX & 31, chunkZ & 31);
        } finally {
            releaseRegion(handle);
        }
    }

    public Map<Long, Long> getDimensionManifest(String serverId, String dimension) throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        Map<Long, Long> manifest = new HashMap<>();
        for (int[] coords : listRegionCoords(normServer, normDim)) {
            RegionKey key = new RegionKey(normServer, normDim, coords[0], coords[1]);
            RegionHandle handle = acquireRegion(key, false);
            if (handle == null) {
                continue;
            }
            try {
                manifest.putAll(handle.regionFile.getManifest());
            } finally {
                releaseRegion(handle);
            }
        }
        return manifest;
    }

    public List<ChunkData> getRegionChunks(String serverId, String dimension, int regionX, int regionZ)
            throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        RegionKey key = new RegionKey(normServer, normDim, regionX, regionZ);
        RegionHandle handle = acquireRegion(key, false);
        if (handle == null) {
            return List.of();
        }
        try {
            return handle.regionFile.readAllChunks();
        } finally {
            releaseRegion(handle);
        }
    }

    public List<int[]> listRegionCoords(String serverId, String dimension) throws IOException {
        Path regionsDir = getRegionsDir(serverId, dimension);
        if (!Files.isDirectory(regionsDir)) {
            return List.of();
        }
        List<int[]> coords = new ArrayList<>();
        try (Stream<Path> files = Files.list(regionsDir)) {
            for (Path p : files.toList()) {
                int[] parsed = parseRegionFileName(p.getFileName().toString());
                if (parsed != null) {
                    coords.add(parsed);
                }
            }
        }
        return coords;
    }

    public List<String> listDimensions(String serverId) throws IOException {
        Path serverDir = getServerDir(serverId);
        if (!Files.isDirectory(serverDir)) {
            return List.of();
        }
        List<String> dims = new ArrayList<>();
        try (Stream<Path> entries = Files.list(serverDir)) {
            for (Path p : entries.toList()) {
                if (Files.isDirectory(p) && Files.isDirectory(p.resolve("regions"))) {
                    dims.add(p.getFileName().toString());
                }
            }
        }
        Collections.sort(dims);
        return dims;
    }

    public void clearDimension(String serverId, String dimension) throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        closeRegionsMatching(normServer, normDim);
        Path dimDir = getDimensionDir(normServer, normDim);
        deleteRecursive(dimDir);
        notifyChunkUpdated(normServer, normDim, Integer.MIN_VALUE, Integer.MIN_VALUE);
    }

    public void clearServer(String serverId) throws IOException {
        String normServer = sanitizeId(serverId);
        closeRegionsMatching(normServer, null);
        deleteRecursive(getServerDir(normServer));
        notifyChunkUpdated(normServer, "", Integer.MIN_VALUE, Integer.MIN_VALUE);
    }

    public DimensionMetadata readMetadata(String serverId, String dimension) throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        Path metaPath = getDimensionDir(normServer, normDim).resolve("metadata.json");
        if (!Files.exists(metaPath)) {
            DimensionMetadata fresh = new DimensionMetadata();
            fresh.serverId = normServer;
            fresh.dimension = normDim;
            fresh.createdAt = System.currentTimeMillis();
            fresh.lastModified = fresh.createdAt;
            return fresh;
        }
        try (Reader reader = Files.newBufferedReader(metaPath, StandardCharsets.UTF_8)) {
            DimensionMetadata loaded = GSON.fromJson(reader, DimensionMetadata.class);
            if (loaded == null) {
                loaded = new DimensionMetadata();
            }
            if (loaded.lastSyncTimestamps == null) {
                loaded.lastSyncTimestamps = new HashMap<>();
            }
            loaded.serverId = normServer;
            loaded.dimension = normDim;
            return loaded;
        }
    }

    public void writeMetadata(String serverId, String dimension, DimensionMetadata metadata) throws IOException {
        String normServer = sanitizeId(serverId);
        String normDim = normalizeDimensionId(dimension);
        Path dimDir = getDimensionDir(normServer, normDim);
        Files.createDirectories(dimDir);
        Path metaPath = dimDir.resolve("metadata.json");
        synchronized (regionsLock) {
            try (Writer writer = Files.newBufferedWriter(metaPath, StandardCharsets.UTF_8)) {
                GSON.toJson(metadata, writer);
            }
        }
    }

    public void updateLastSyncTimestamp(String serverId, String dimension, String peerName, long timestamp)
            throws IOException {
        DimensionMetadata meta = readMetadata(serverId, dimension);
        meta.lastSyncTimestamps.put(peerName, timestamp);
        meta.lastModified = Math.max(meta.lastModified, timestamp);
        writeMetadata(serverId, dimension, meta);
    }

    public void flushAll() throws IOException {
        List<RegionHandle> snapshot;
        synchronized (regionsLock) {
            snapshot = new ArrayList<>(openRegions.values());
            for (RegionHandle handle : snapshot) {
                handle.activeUsers++;
            }
        }
        IOException firstError = null;
        for (RegionHandle handle : snapshot) {
            try {
                handle.regionFile.flush();
            } catch (IOException ex) {
                if (firstError == null) {
                    firstError = ex;
                }
            } finally {
                releaseRegion(handle);
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }

    @Override
    public void close() throws IOException {
        List<RegionHandle> toClose;
        synchronized (regionsLock) {
            toClose = new ArrayList<>(openRegions.values());
            openRegions.clear();
        }
        IOException firstError = null;
        for (RegionHandle handle : toClose) {
            try {
                handle.regionFile.close();
            } catch (IOException ex) {
                if (firstError == null) {
                    firstError = ex;
                }
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }

    private RegionHandle acquireRegion(RegionKey key, boolean createIfMissing) throws IOException {
        Path regionPath = getRegionsDir(key.serverId, key.dimension)
                .resolve(RegionFile.fileName(key.regionX, key.regionZ));
        List<RegionFile> toClose = null;

        synchronized (regionsLock) {
            RegionHandle existing = openRegions.get(key);
            if (existing != null) {
                existing.activeUsers++;
                return existing;
            }
            if (!createIfMissing && !Files.exists(regionPath)) {
                return null;
            }
            RegionFile regionFile = new RegionFile(regionPath, key.regionX, key.regionZ);
            RegionHandle handle = new RegionHandle(regionFile);
            handle.activeUsers = 1;
            openRegions.put(key, handle);

            if (openRegions.size() > maxOpenRegions) {
                toClose = new ArrayList<>();
                Iterator<Map.Entry<RegionKey, RegionHandle>> it = openRegions.entrySet().iterator();
                while (openRegions.size() > maxOpenRegions && it.hasNext()) {
                    Map.Entry<RegionKey, RegionHandle> entry = it.next();
                    RegionHandle candidate = entry.getValue();
                    if (candidate.activeUsers == 0) {
                        toClose.add(candidate.regionFile);
                        it.remove();
                    }
                }
            }

            if (toClose == null || toClose.isEmpty()) {
                return handle;
            }
            for (RegionFile evicted : toClose) {
                try {
                    evicted.close();
                } catch (IOException ignored) {
                    // Best-effort close on eviction.
                }
            }
            return handle;
        }
    }

    private void releaseRegion(RegionHandle handle) {
        synchronized (regionsLock) {
            handle.activeUsers = Math.max(0, handle.activeUsers - 1);
        }
    }

    private void closeRegionsMatching(String normServer, String normDim) throws IOException {
        List<RegionFile> toClose = new ArrayList<>();
        synchronized (regionsLock) {
            Iterator<Map.Entry<RegionKey, RegionHandle>> it = openRegions.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<RegionKey, RegionHandle> entry = it.next();
                RegionKey key = entry.getKey();
                boolean serverMatches = key.serverId.equals(normServer);
                boolean dimMatches = normDim == null || key.dimension.equals(normDim);
                if (serverMatches && dimMatches) {
                    toClose.add(entry.getValue().regionFile);
                    it.remove();
                }
            }
        }
        for (RegionFile file : toClose) {
            file.close();
        }
    }

    private void touchMetadata(String normServer, String normDim, long timestamp) {
        try {
            Path metaPath = getDimensionDir(normServer, normDim).resolve("metadata.json");
            if (!Files.exists(metaPath)) {
                DimensionMetadata meta = new DimensionMetadata();
                meta.serverId = normServer;
                meta.dimension = normDim;
                meta.createdAt = timestamp;
                meta.lastModified = timestamp;
                writeMetadata(normServer, normDim, meta);
            }
        } catch (IOException ignored) {
            // Metadata updates must not fail chunk persistence.
        }
    }

    private void notifyChunkUpdated(String serverId, String dimension, int chunkX, int chunkZ) {
        for (ChunkUpdateListener listener : updateListeners) {
            listener.onChunkUpdated(serverId, dimension, chunkX, chunkZ);
        }
    }

    private static void deleteRecursive(Path target) throws IOException {
        if (!Files.exists(target)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(target)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    public static int[] parseRegionFileName(String name) {
        if (!name.startsWith("r.") || !name.endsWith(".ottermap")) {
            return null;
        }
        String[] parts = name.split("\\.");
        if (parts.length != 4) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(parts[1]), Integer.parseInt(parts[2])};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static String sanitizeId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "default";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        boolean lastUnderscore = false;
        for (int i = 0; i < lower.length() && sb.length() < 128; i++) {
            char c = lower.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.'
                    || c == '-'
                    || c == '_';
            if (safe) {
                sb.append(c);
                lastUnderscore = (c == '_');
            } else if (!lastUnderscore) {
                sb.append('_');
                lastUnderscore = true;
            }
        }
        int start = 0;
        int end = sb.length();
        while (start < end && (sb.charAt(start) == '.' || sb.charAt(start) == '_')) {
            start++;
        }
        while (end > start && (sb.charAt(end - 1) == '.' || sb.charAt(end - 1) == '_')) {
            end--;
        }
        String cleaned = sb.substring(start, end);
        return cleaned.isEmpty() ? "default" : cleaned;
    }

    public static String normalizeDimensionId(String dimension) {
        if (dimension == null || dimension.isBlank()) {
            return "overworld";
        }
        String lower = dimension.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "minecraft:overworld", "overworld", "dim0", "0" -> "overworld";
            case "minecraft:the_nether", "the_nether", "nether", "dim-1", "-1" -> "the_nether";
            case "minecraft:the_end", "the_end", "end", "dim1", "1" -> "the_end";
            default -> sanitizeId(lower);
        };
    }

    public static long packChunkPos(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    public static int unpackChunkX(long packed) {
        return (int) (packed >>> 32);
    }

    public static int unpackChunkZ(long packed) {
        return (int) packed;
    }

    @FunctionalInterface
    public interface ChunkUpdateListener {
        void onChunkUpdated(String serverId, String dimension, int chunkX, int chunkZ);
    }

    public static final class DimensionMetadata {
        public String serverId;
        public String dimension;
        public long createdAt;
        public long lastModified;
        public Map<String, Long> lastSyncTimestamps = new HashMap<>();
    }

    private record RegionKey(String serverId, String dimension, int regionX, int regionZ) {
    }

    private static final class RegionHandle {
        final RegionFile regionFile;
        int activeUsers;

        RegionHandle(RegionFile regionFile) {
            this.regionFile = regionFile;
        }
    }
}

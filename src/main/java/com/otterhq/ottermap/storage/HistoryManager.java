package com.otterhq.ottermap.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * Stores chained LZ4-compressed binary deltas for historical chunk states in
 * {@code <dimensionDir>/history/h.<rx>.<rz>.ottermap-hist}.
 *
 * <p>Each delta transforms the newer serialized {@link ChunkData} bytes back into the previous
 * snapshot bytes. Reconstructing history walks the per-chunk chain from newest to oldest.
 */
public final class HistoryManager {
    public static final byte[] MAGIC = {'O', 'H', 'S', 'T'};
    public static final int FORMAT_VERSION = 1;
    private static final String HISTORY_DIR_NAME = "history";

    private final ConcurrentHashMap<Path, ReentrantReadWriteLock> fileLocks = new ConcurrentHashMap<>();
    private volatile boolean enabled;
    private volatile int maxEntriesPerChunk;
    private volatile int maxAgeDays;

    public HistoryManager(boolean enabled, int maxEntriesPerChunk, int maxAgeDays) {
        this.enabled = enabled;
        this.maxEntriesPerChunk = Math.max(0, maxEntriesPerChunk);
        this.maxAgeDays = Math.max(0, maxAgeDays);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getMaxEntriesPerChunk() {
        return maxEntriesPerChunk;
    }

    public int getMaxAgeDays() {
        return maxAgeDays;
    }

    public void updateSettings(boolean enabled, int maxEntriesPerChunk, int maxAgeDays) {
        this.enabled = enabled;
        this.maxEntriesPerChunk = Math.max(0, maxEntriesPerChunk);
        this.maxAgeDays = Math.max(0, maxAgeDays);
    }

    /**
     * Records a compressed backward delta from {@code current} to {@code previous} and prunes
     * stale entries according to current retention settings.
     */
    public void recordPreviousVersion(Path dimensionDir, ChunkData previous, ChunkData current) throws IOException {
        if (!enabled || maxEntriesPerChunk <= 0 || previous == null || current == null) {
            return;
        }
        if (previous.contentEquals(current)) {
            return;
        }

        byte[] prevBytes = previous.toBytes();
        byte[] currBytes = current.toBytes();
        byte[] compressedDelta = Lz4Codec.compressWithLength(computeDelta(currBytes, prevBytes));

        int rx = current.regionX();
        int rz = current.regionZ();
        int localIndex = current.localIndex();
        Path histFile = historyFilePath(dimensionDir, rx, rz);

        ReentrantReadWriteLock rwLock = lockFor(histFile);
        rwLock.writeLock().lock();
        try {
            Map<Integer, List<DeltaEntry>> byChunk = loadFileLocked(histFile);
            List<DeltaEntry> entries = byChunk.computeIfAbsent(localIndex, k -> new ArrayList<>());
            entries.add(new DeltaEntry(localIndex, previous.getTimestamp(), compressedDelta));
            entries.sort(Comparator.comparingLong(DeltaEntry::timestamp));
            pruneChunkEntries(entries, System.currentTimeMillis());
            if (entries.isEmpty()) {
                byChunk.remove(localIndex);
            }
            saveFileLocked(histFile, byChunk);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    /**
     * Reconstructs previous chunk versions ordered newest-previous first.
     */
    public List<ChunkData> getHistory(Path dimensionDir, ChunkData current) throws IOException {
        if (current == null) {
            return List.of();
        }
        Path histFile = historyFilePath(dimensionDir, current.regionX(), current.regionZ());
        if (!Files.exists(histFile)) {
            return List.of();
        }

        ReentrantReadWriteLock rwLock = lockFor(histFile);
        List<DeltaEntry> entries;
        rwLock.readLock().lock();
        try {
            Map<Integer, List<DeltaEntry>> byChunk = loadFileLocked(histFile);
            List<DeltaEntry> found = byChunk.get(current.localIndex());
            if (found == null || found.isEmpty()) {
                return List.of();
            }
            entries = new ArrayList<>(found);
        } finally {
            rwLock.readLock().unlock();
        }

        List<ChunkData> result = new ArrayList<>(entries.size());
        byte[] cursor = current.toBytes();
        for (int i = entries.size() - 1; i >= 0; i--) {
            DeltaEntry entry = entries.get(i);
            byte[] delta = Lz4Codec.decompressWithLength(entry.compressedDelta());
            cursor = applyDelta(cursor, delta);
            result.add(ChunkData.fromBytes(cursor));
        }
        return result;
    }

    /**
     * Lists archived timestamps for the given chunk, ordered oldest to newest.
     */
    public List<Long> getHistoryTimestamps(Path dimensionDir, int chunkX, int chunkZ) throws IOException {
        int rx = chunkX >> 5;
        int rz = chunkZ >> 5;
        int localIndex = ((chunkZ & 31) << 5) | (chunkX & 31);
        Path histFile = historyFilePath(dimensionDir, rx, rz);
        if (!Files.exists(histFile)) {
            return List.of();
        }

        ReentrantReadWriteLock rwLock = lockFor(histFile);
        rwLock.readLock().lock();
        try {
            Map<Integer, List<DeltaEntry>> byChunk = loadFileLocked(histFile);
            List<DeltaEntry> found = byChunk.get(localIndex);
            if (found == null || found.isEmpty()) {
                return List.of();
            }
            List<Long> timestamps = new ArrayList<>(found.size());
            for (DeltaEntry entry : found) {
                timestamps.add(entry.timestamp());
            }
            return Collections.unmodifiableList(timestamps);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * Prunes expired or excess history entries for one region file. Returns removed entry count.
     */
    public int pruneRegion(Path dimensionDir, int regionX, int regionZ) throws IOException {
        Path histFile = historyFilePath(dimensionDir, regionX, regionZ);
        if (!Files.exists(histFile)) {
            return 0;
        }
        long now = System.currentTimeMillis();
        ReentrantReadWriteLock rwLock = lockFor(histFile);
        rwLock.writeLock().lock();
        try {
            Map<Integer, List<DeltaEntry>> byChunk = loadFileLocked(histFile);
            int removed = 0;
            List<Integer> emptyKeys = new ArrayList<>();
            for (Map.Entry<Integer, List<DeltaEntry>> entry : byChunk.entrySet()) {
                List<DeltaEntry> list = entry.getValue();
                int before = list.size();
                pruneChunkEntries(list, now);
                removed += (before - list.size());
                if (list.isEmpty()) {
                    emptyKeys.add(entry.getKey());
                }
            }
            for (Integer key : emptyKeys) {
                byChunk.remove(key);
            }
            if (removed > 0) {
                saveFileLocked(histFile, byChunk);
            }
            return removed;
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    /**
     * Prunes all history files in a dimension directory. Returns total removed entry count.
     */
    public int pruneDimension(Path dimensionDir) throws IOException {
        Path histDir = dimensionDir.resolve(HISTORY_DIR_NAME);
        if (!Files.isDirectory(histDir)) {
            return 0;
        }
        int totalRemoved = 0;
        try (Stream<Path> files = Files.list(histDir)) {
            List<Path> list = files
                    .filter(p -> p.getFileName().toString().endsWith(".ottermap-hist"))
                    .toList();
            for (Path histFile : list) {
                String name = histFile.getFileName().toString();
                String[] parts = name.split("\\.");
                if (parts.length == 4 && "h".equals(parts[0])) {
                    try {
                        int rx = Integer.parseInt(parts[1]);
                        int rz = Integer.parseInt(parts[2]);
                        totalRemoved += pruneRegion(dimensionDir, rx, rz);
                    } catch (NumberFormatException ignored) {
                        // Ignore unexpected filename.
                    }
                }
            }
        }
        return totalRemoved;
    }

    /**
     * Deletes all history files for the given dimension directory.
     */
    public void clearHistory(Path dimensionDir) throws IOException {
        Path histDir = dimensionDir.resolve(HISTORY_DIR_NAME);
        if (!Files.isDirectory(histDir)) {
            return;
        }
        try (Stream<Path> files = Files.list(histDir)) {
            List<Path> list = files.toList();
            for (Path file : list) {
                ReentrantReadWriteLock rwLock = lockFor(file);
                rwLock.writeLock().lock();
                try {
                    Files.deleteIfExists(file);
                } finally {
                    rwLock.writeLock().unlock();
                }
            }
        }
    }

    /**
     * Computes a compact sparse diff transforming {@code current} into {@code previous}.
     * Format: int previousLen, int runCount, then runs of (int offset, short len, byte[len]).
     */
    static byte[] computeDelta(byte[] current, byte[] previous) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        List<int[]> runs = new ArrayList<>();
        int maxCommon = Math.min(current.length, previous.length);

        int i = 0;
        while (i < previous.length) {
            boolean differs = i >= maxCommon || current[i] != previous[i];
            if (!differs) {
                i++;
                continue;
            }
            int start = i;
            while (i < previous.length && (i - start) < 32767) {
                boolean d = i >= maxCommon || current[i] != previous[i];
                if (!d) {
                    // Only split runs if at least 8 bytes match consecutively to avoid run header overhead.
                    int matchRun = 0;
                    while (i + matchRun < maxCommon
                            && matchRun < 8
                            && current[i + matchRun] == previous[i + matchRun]) {
                        matchRun++;
                    }
                    if (matchRun >= 8) {
                        break;
                    }
                }
                i++;
            }
            runs.add(new int[]{start, i - start});
        }

        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(previous.length);
            out.writeInt(runs.size());
            for (int[] run : runs) {
                out.writeInt(run[0]);
                out.writeShort(run[1]);
                out.write(previous, run[0], run[1]);
            }
        }
        return baos.toByteArray();
    }

    /**
     * Applies a sparse diff produced by {@link #computeDelta(byte[], byte[])} onto {@code current}.
     */
    static byte[] applyDelta(byte[] current, byte[] delta) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(delta))) {
            int previousLen = in.readInt();
            if (previousLen < 0 || previousLen > 16 * 1024 * 1024) {
                throw new IOException("Invalid delta target length: " + previousLen);
            }
            int runCount = in.readInt();
            if (runCount < 0) {
                throw new IOException("Invalid delta run count: " + runCount);
            }

            byte[] out = Arrays.copyOf(current, previousLen);
            for (int r = 0; r < runCount; r++) {
                int offset = in.readInt();
                int len = in.readUnsignedShort();
                if (offset < 0 || offset + len > previousLen) {
                    throw new IOException("Delta run out of bounds: offset=" + offset + ", len=" + len);
                }
                in.readFully(out, offset, len);
            }
            return out;
        }
    }

    private void pruneChunkEntries(List<DeltaEntry> entries, long nowMillis) {
        if (entries.isEmpty()) {
            return;
        }
        // Only prune from the oldest head so the backward delta chain from current remains intact.
        if (maxAgeDays > 0) {
            long cutoff = nowMillis - TimeUnit.DAYS.toMillis(maxAgeDays);
            int removeCount = 0;
            while (removeCount < entries.size() && entries.get(removeCount).timestamp() < cutoff) {
                removeCount++;
            }
            if (removeCount > 0) {
                entries.subList(0, removeCount).clear();
            }
        }
        if (maxEntriesPerChunk >= 0 && entries.size() > maxEntriesPerChunk) {
            int excess = entries.size() - maxEntriesPerChunk;
            entries.subList(0, excess).clear();
        }
    }

    private Map<Integer, List<DeltaEntry>> loadFileLocked(Path histFile) throws IOException {
        Map<Integer, List<DeltaEntry>> byChunk = new LinkedHashMap<>();
        if (!Files.exists(histFile)) {
            return byChunk;
        }
        byte[] raw = Files.readAllBytes(histFile);
        if (raw.length < 12) {
            return byChunk;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            byte[] magic = new byte[4];
            in.readFully(magic);
            if (!Arrays.equals(magic, MAGIC)) {
                throw new IOException("Invalid history magic in " + histFile);
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported history format version " + version + " in " + histFile);
            }
            int entryCount = in.readInt();
            for (int i = 0; i < entryCount; i++) {
                int localIndex = in.readInt();
                long ts = in.readLong();
                int len = in.readInt();
                if (len < 0 || len > raw.length) {
                    throw new IOException("Invalid delta entry length: " + len);
                }
                byte[] blob = new byte[len];
                in.readFully(blob);
                byChunk.computeIfAbsent(localIndex, k -> new ArrayList<>())
                        .add(new DeltaEntry(localIndex, ts, blob));
            }
        }
        for (List<DeltaEntry> list : byChunk.values()) {
            list.sort(Comparator.comparingLong(DeltaEntry::timestamp));
        }
        return byChunk;
    }

    private void saveFileLocked(Path histFile, Map<Integer, List<DeltaEntry>> byChunk) throws IOException {
        int totalEntries = 0;
        for (List<DeltaEntry> list : byChunk.values()) {
            totalEntries += list.size();
        }
        if (totalEntries == 0) {
            Files.deleteIfExists(histFile);
            return;
        }

        Path parent = histFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path temp = histFile.resolveSibling(histFile.getFileName().toString() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(temp))) {
            out.write(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(totalEntries);
            for (List<DeltaEntry> list : byChunk.values()) {
                for (DeltaEntry entry : list) {
                    out.writeInt(entry.localIndex());
                    out.writeLong(entry.timestamp());
                    out.writeInt(entry.compressedDelta().length);
                    out.write(entry.compressedDelta());
                }
            }
        } catch (IOException ex) {
            Files.deleteIfExists(temp);
            throw ex;
        }

        try {
            Files.move(temp, histFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(temp, histFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private ReentrantReadWriteLock lockFor(Path path) {
        return fileLocks.computeIfAbsent(path.toAbsolutePath().normalize(), k -> new ReentrantReadWriteLock());
    }

    public static Path historyFilePath(Path dimensionDir, int regionX, int regionZ) {
        return dimensionDir.resolve(HISTORY_DIR_NAME).resolve("h." + regionX + "." + regionZ + ".ottermap-hist");
    }

    private record DeltaEntry(int localIndex, long timestamp, byte[] compressedDelta) {
    }
}

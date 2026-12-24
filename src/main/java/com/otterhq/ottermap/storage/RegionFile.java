package com.otterhq.ottermap.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe binary region file storing up to 32x32 (1024) LZ4-compressed chunk snapshots.
 *
 * <p>Layout:
 * <ul>
 *   <li>Header (16 bytes): magic "OMAP", int version (1), int chunkCount, int flags (0)</li>
 *   <li>Chunk table (1024 x 16 bytes): int offset, int size, long timestamp</li>
 *   <li>Chunk data (offset >= 16400): LZ4-compressed {@link ChunkData} blobs</li>
 * </ul>
 */
public final class RegionFile implements AutoCloseable {
    public static final byte[] MAGIC = {'O', 'M', 'A', 'P'};
    public static final int FORMAT_VERSION = 1;
    public static final int REGION_SIZE = 32;
    public static final int CHUNK_COUNT = REGION_SIZE * REGION_SIZE;
    public static final int HEADER_SIZE = 16;
    public static final int TABLE_ENTRY_SIZE = 16;
    public static final int TABLE_SIZE = CHUNK_COUNT * TABLE_ENTRY_SIZE;
    public static final int DATA_START = HEADER_SIZE + TABLE_SIZE;
    private static final long COMPACT_WASTE_THRESHOLD = 65536L;

    private final Path path;
    private final int regionX;
    private final int regionZ;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private FileChannel channel;
    private final int[] offsets = new int[CHUNK_COUNT];
    private final int[] sizes = new int[CHUNK_COUNT];
    private final long[] timestamps = new long[CHUNK_COUNT];
    private int chunkCount;
    private long liveBytes;
    private boolean closed;

    public RegionFile(Path path, int regionX, int regionZ) throws IOException {
        this.path = path;
        this.regionX = regionX;
        this.regionZ = regionZ;
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        this.channel = FileChannel.open(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE
        );
        if (channel.size() == 0L) {
            initializeEmptyFile();
        } else {
            loadHeaderAndTable();
        }
    }

    public int getRegionX() {
        return regionX;
    }

    public int getRegionZ() {
        return regionZ;
    }

    public Path getPath() {
        return path;
    }

    public int getChunkCount() {
        lock.readLock().lock();
        try {
            return chunkCount;
        } finally {
            lock.readLock().unlock();
        }
    }

    public long getTimestamp(int localX, int localZ) {
        int slot = slotIndex(localX, localZ);
        lock.readLock().lock();
        try {
            if (offsets[slot] <= 0 || sizes[slot] <= 0) {
                return 0L;
            }
            return timestamps[slot];
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Reads and decompresses a chunk at local region coordinates (0..31, 0..31).
     */
    public Optional<ChunkData> readChunk(int localX, int localZ) throws IOException {
        int slot = slotIndex(localX, localZ);
        lock.readLock().lock();
        try {
            ensureOpen();
            int offset = offsets[slot];
            int size = sizes[slot];
            if (offset <= 0 || size <= 0) {
                return Optional.empty();
            }
            byte[] compressed = readBytes(offset, size);
            return Optional.of(ChunkData.fromCompressedBytes(compressed));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Writes a chunk snapshot and returns the previous snapshot if one existed.
     */
    public Optional<ChunkData> writeChunk(ChunkData chunk) throws IOException {
        if (chunk == null) {
            throw new IllegalArgumentException("Chunk must not be null");
        }
        int slot = slotIndex(chunk.localX(), chunk.localZ());
        byte[] compressed = chunk.toCompressedBytes();

        lock.writeLock().lock();
        try {
            ensureOpen();
            Optional<ChunkData> previous = Optional.empty();
            int oldOffset = offsets[slot];
            int oldSize = sizes[slot];
            if (oldOffset > 0 && oldSize > 0) {
                try {
                    previous = Optional.of(ChunkData.fromCompressedBytes(readBytes(oldOffset, oldSize)));
                } catch (IOException ignored) {
                    // Corrupt previous snapshot is replaced cleanly.
                }
            }
            writeChunkLocked(slot, chunk.getTimestamp(), compressed, oldOffset, oldSize);
            return previous;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Atomically writes the chunk only if no entry exists or its timestamp is strictly newer.
     */
    public WriteIfNewerResult writeChunkIfNewer(ChunkData chunk) throws IOException {
        if (chunk == null) {
            throw new IllegalArgumentException("Chunk must not be null");
        }
        int slot = slotIndex(chunk.localX(), chunk.localZ());
        byte[] compressed = chunk.toCompressedBytes();

        lock.writeLock().lock();
        try {
            ensureOpen();
            int oldOffset = offsets[slot];
            int oldSize = sizes[slot];
            boolean existed = oldOffset > 0 && oldSize > 0;
            if (existed && chunk.getTimestamp() <= timestamps[slot]) {
                return new WriteIfNewerResult(MergeEngine.MergeOutcome.SKIPPED_OLDER, Optional.empty());
            }

            Optional<ChunkData> previous = Optional.empty();
            if (existed) {
                try {
                    previous = Optional.of(ChunkData.fromCompressedBytes(readBytes(oldOffset, oldSize)));
                } catch (IOException ignored) {
                    // Corrupt previous snapshot is replaced cleanly.
                }
            }
            writeChunkLocked(slot, chunk.getTimestamp(), compressed, oldOffset, oldSize);
            MergeEngine.MergeOutcome outcome = existed
                    ? MergeEngine.MergeOutcome.UPDATED
                    : MergeEngine.MergeOutcome.ADDED;
            return new WriteIfNewerResult(outcome, previous);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Removes a chunk entry from the region table and compacts if significant waste accumulates.
     */
    public boolean deleteChunk(int localX, int localZ) throws IOException {
        int slot = slotIndex(localX, localZ);
        lock.writeLock().lock();
        try {
            ensureOpen();
            if (offsets[slot] <= 0 || sizes[slot] <= 0) {
                return false;
            }
            liveBytes -= sizes[slot];
            offsets[slot] = 0;
            sizes[slot] = 0;
            timestamps[slot] = 0L;
            chunkCount--;
            writeTableEntry(slot, 0, 0, 0L);
            writeHeader();
            maybeCompactLocked();
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns a map of packed chunk positions to capture timestamps for all chunks in this region.
     */
    public Map<Long, Long> getManifest() {
        lock.readLock().lock();
        try {
            Map<Long, Long> manifest = new HashMap<>();
            int baseChunkX = regionX << 5;
            int baseChunkZ = regionZ << 5;
            for (int i = 0; i < CHUNK_COUNT; i++) {
                if (offsets[i] > 0 && sizes[i] > 0) {
                    int lx = i & 31;
                    int lz = i >>> 5;
                    long key = MapStorage.packChunkPos(baseChunkX + lx, baseChunkZ + lz);
                    manifest.put(key, timestamps[i]);
                }
            }
            return manifest;
        } finally {
            lock.readLock().unlock();
        }
    }

    public List<ChunkData> readAllChunks() throws IOException {
        lock.readLock().lock();
        try {
            ensureOpen();
            List<ChunkData> chunks = new ArrayList<>(chunkCount);
            for (int i = 0; i < CHUNK_COUNT; i++) {
                if (offsets[i] > 0 && sizes[i] > 0) {
                    try {
                        chunks.add(ChunkData.fromCompressedBytes(readBytes(offsets[i], sizes[i])));
                    } catch (IOException ignored) {
                        // Skip unreadable chunk entries without failing the entire region scan.
                    }
                }
            }
            return chunks;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Rewrites the region file cleanly with zero dead space via atomic temp-file swap.
     */
    public void compact() throws IOException {
        lock.writeLock().lock();
        try {
            ensureOpen();
            compactLocked();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void flush() throws IOException {
        lock.writeLock().lock();
        try {
            if (!closed && channel != null && channel.isOpen()) {
                channel.force(true);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public void close() throws IOException {
        lock.writeLock().lock();
        try {
            if (!closed) {
                closed = true;
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    public record WriteIfNewerResult(MergeEngine.MergeOutcome outcome, Optional<ChunkData> previous) {
    }

    private void writeChunkLocked(int slot, long timestamp, byte[] compressed, int oldOffset, int oldSize)
            throws IOException {
        int newSize = compressed.length;
        int newOffset;
        if (oldOffset >= DATA_START && newSize <= oldSize) {
            newOffset = oldOffset;
        } else {
            long fileSize = channel.size();
            long appendPos = Math.max(fileSize, DATA_START);
            if (appendPos + newSize > Integer.MAX_VALUE) {
                compactLocked();
                appendPos = Math.max(channel.size(), DATA_START);
            }
            if (appendPos + newSize > Integer.MAX_VALUE) {
                throw new IOException("Region file exceeded 2 GiB offset limit: " + path);
            }
            newOffset = (int) appendPos;
        }

        writeBytes(newOffset, compressed);

        if (oldOffset > 0 && oldSize > 0) {
            liveBytes = liveBytes - oldSize + newSize;
        } else {
            liveBytes += newSize;
            chunkCount++;
        }
        offsets[slot] = newOffset;
        sizes[slot] = newSize;
        timestamps[slot] = timestamp;

        writeTableEntry(slot, newOffset, newSize, timestamp);
        writeHeader();
        maybeCompactLocked();
    }

    private void maybeCompactLocked() throws IOException {
        long fileSize = channel.size();
        if (fileSize > DATA_START + (liveBytes * 2L) + COMPACT_WASTE_THRESHOLD) {
            compactLocked();
        }
    }

    private void compactLocked() throws IOException {
        Path tempPath = path.resolveSibling(path.getFileName().toString() + ".tmp");
        int[] newOffsets = new int[CHUNK_COUNT];
        int[] newSizes = new int[CHUNK_COUNT];
        long[] newTimestamps = new long[CHUNK_COUNT];
        int newCount = 0;
        long newLiveBytes = 0L;

        try (FileChannel tempChannel = FileChannel.open(
                tempPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE
        )) {
            int writePos = DATA_START;
            for (int i = 0; i < CHUNK_COUNT; i++) {
                if (offsets[i] > 0 && sizes[i] > 0) {
                    byte[] blob = readBytes(offsets[i], sizes[i]);
                    writeBytesTo(tempChannel, writePos, blob);
                    newOffsets[i] = writePos;
                    newSizes[i] = blob.length;
                    newTimestamps[i] = timestamps[i];
                    writePos += blob.length;
                    newLiveBytes += blob.length;
                    newCount++;
                }
            }

            ByteBuffer headerBuf = buildHeaderBuffer(newCount);
            writeBufferTo(tempChannel, 0L, headerBuf);

            ByteBuffer tableBuf = ByteBuffer.allocate(TABLE_SIZE);
            for (int i = 0; i < CHUNK_COUNT; i++) {
                tableBuf.putInt(newOffsets[i]);
                tableBuf.putInt(newSizes[i]);
                tableBuf.putLong(newTimestamps[i]);
            }
            tableBuf.flip();
            writeBufferTo(tempChannel, HEADER_SIZE, tableBuf);
            tempChannel.force(true);
        } catch (IOException ex) {
            Files.deleteIfExists(tempPath);
            throw ex;
        }

        channel.close();
        try {
            Files.move(tempPath, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tempPath, path, StandardCopyOption.REPLACE_EXISTING);
        }
        channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
        System.arraycopy(newOffsets, 0, offsets, 0, CHUNK_COUNT);
        System.arraycopy(newSizes, 0, sizes, 0, CHUNK_COUNT);
        System.arraycopy(newTimestamps, 0, timestamps, 0, CHUNK_COUNT);
        chunkCount = newCount;
        liveBytes = newLiveBytes;
    }

    private void initializeEmptyFile() throws IOException {
        chunkCount = 0;
        liveBytes = 0L;
        Arrays.fill(offsets, 0);
        Arrays.fill(sizes, 0);
        Arrays.fill(timestamps, 0L);
        writeBufferTo(channel, 0L, buildHeaderBuffer(0));
        writeBufferTo(channel, HEADER_SIZE, ByteBuffer.allocate(TABLE_SIZE));
    }

    private void loadHeaderAndTable() throws IOException {
        long fileSize = channel.size();
        if (fileSize < DATA_START) {
            throw new IOException("Corrupt region file (too small): " + path);
        }
        ByteBuffer headerBuf = ByteBuffer.allocate(HEADER_SIZE);
        readBufferFrom(channel, 0L, headerBuf);
        headerBuf.flip();

        byte[] magic = new byte[4];
        headerBuf.get(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new IOException("Invalid region magic in " + path);
        }
        int version = headerBuf.getInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported region format version " + version + " in " + path);
        }
        headerBuf.getInt(); // stored chunk count recomputed from table
        headerBuf.getInt(); // reserved flags

        ByteBuffer tableBuf = ByteBuffer.allocate(TABLE_SIZE);
        readBufferFrom(channel, HEADER_SIZE, tableBuf);
        tableBuf.flip();

        int count = 0;
        long totalLive = 0L;
        for (int i = 0; i < CHUNK_COUNT; i++) {
            int offset = tableBuf.getInt();
            int size = tableBuf.getInt();
            long ts = tableBuf.getLong();
            if (offset >= DATA_START && size > 0 && ((long) offset + size) <= fileSize) {
                offsets[i] = offset;
                sizes[i] = size;
                timestamps[i] = ts;
                count++;
                totalLive += size;
            } else {
                offsets[i] = 0;
                sizes[i] = 0;
                timestamps[i] = 0L;
            }
        }
        this.chunkCount = count;
        this.liveBytes = totalLive;
    }

    private void writeHeader() throws IOException {
        writeBufferTo(channel, 0L, buildHeaderBuffer(chunkCount));
    }

    private static ByteBuffer buildHeaderBuffer(int count) {
        ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE);
        buf.put(MAGIC);
        buf.putInt(FORMAT_VERSION);
        buf.putInt(count);
        buf.putInt(0);
        buf.flip();
        return buf;
    }

    private void writeTableEntry(int slot, int offset, int size, long timestamp) throws IOException {
        ByteBuffer entry = ByteBuffer.allocate(TABLE_ENTRY_SIZE);
        entry.putInt(offset);
        entry.putInt(size);
        entry.putLong(timestamp);
        entry.flip();
        writeBufferTo(channel, HEADER_SIZE + (long) slot * TABLE_ENTRY_SIZE, entry);
    }

    private byte[] readBytes(int offset, int size) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(size);
        readBufferFrom(channel, offset, buf);
        return buf.array();
    }

    private void writeBytes(int offset, byte[] data) throws IOException {
        writeBytesTo(channel, offset, data);
    }

    private static void writeBytesTo(FileChannel ch, long position, byte[] data) throws IOException {
        writeBufferTo(ch, position, ByteBuffer.wrap(data));
    }

    private static void writeBufferTo(FileChannel ch, long position, ByteBuffer buf) throws IOException {
        long pos = position;
        while (buf.hasRemaining()) {
            int written = ch.write(buf, pos);
            if (written <= 0) {
                throw new IOException("Failed to write bytes to channel at offset " + pos);
            }
            pos += written;
        }
    }

    private static void readBufferFrom(FileChannel ch, long position, ByteBuffer buf) throws IOException {
        long pos = position;
        while (buf.hasRemaining()) {
            int read = ch.read(buf, pos);
            if (read < 0) {
                throw new IOException("Unexpected EOF reading channel at offset " + pos);
            }
            pos += read;
        }
    }

    private void ensureOpen() throws IOException {
        if (closed || !channel.isOpen()) {
            throw new IOException("RegionFile is closed: " + path);
        }
    }

    private static int slotIndex(int localX, int localZ) {
        if (localX < 0 || localX >= REGION_SIZE || localZ < 0 || localZ >= REGION_SIZE) {
            throw new IndexOutOfBoundsException("Local chunk coords out of bounds: (" + localX + ", " + localZ + ")");
        }
        return (localZ << 5) | localX;
    }

    public static String fileName(int regionX, int regionZ) {
        return "r." + regionX + "." + regionZ + ".ottermap";
    }
}

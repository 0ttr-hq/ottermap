package com.otterhq.ottermap.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Per-chunk merge engine implementing "most recent capture wins" conflict resolution.
 */
public final class MergeEngine {

    private MergeEngine() {
    }

    public enum MergeOutcome {
        ADDED,
        UPDATED,
        SKIPPED_OLDER
    }

    public record MergeResult(int totalProcessed, int added, int updated, int skippedOlder, int failed) {
        public static final MergeResult EMPTY = new MergeResult(0, 0, 0, 0, 0);

        public MergeResult plus(MergeResult other) {
            return new MergeResult(
                    totalProcessed + other.totalProcessed,
                    added + other.added,
                    updated + other.updated,
                    skippedOlder + other.skippedOlder,
                    failed + other.failed
            );
        }
    }

    /**
     * Merges a single incoming chunk into storage atomically.
     */
    public static MergeOutcome mergeChunk(MapStorage storage, String serverId, String dimension, ChunkData incoming)
            throws IOException {
        return storage.saveChunkIfNewer(serverId, dimension, incoming);
    }

    /**
     * Merges a batch of chunks into storage using timestamp conflict resolution.
     */
    public static MergeResult mergeChunks(
            MapStorage storage,
            String serverId,
            String dimension,
            Collection<ChunkData> incomingChunks
    ) {
        int added = 0;
        int updated = 0;
        int skipped = 0;
        int failed = 0;

        for (ChunkData chunk : incomingChunks) {
            try {
                MergeOutcome outcome = storage.saveChunkIfNewer(serverId, dimension, chunk);
                switch (outcome) {
                    case ADDED -> added++;
                    case UPDATED -> updated++;
                    case SKIPPED_OLDER -> skipped++;
                }
            } catch (IOException ex) {
                failed++;
            }
        }
        return new MergeResult(added + updated + skipped + failed, added, updated, skipped, failed);
    }

    /**
     * Merges every {@code r.<rx>.<rz>.ottermap} file inside {@code sourceRegionsDir} into storage.
     */
    public static MergeResult mergeStorageDirectory(
            MapStorage targetStorage,
            String serverId,
            String dimension,
            Path sourceRegionsDir
    ) throws IOException {
        if (!Files.isDirectory(sourceRegionsDir)) {
            return MergeResult.EMPTY;
        }
        MergeResult total = MergeResult.EMPTY;
        try (Stream<Path> files = Files.list(sourceRegionsDir)) {
            for (Path regionPath : files.toList()) {
                int[] coords = MapStorage.parseRegionFileName(regionPath.getFileName().toString());
                if (coords == null) {
                    continue;
                }
                try (RegionFile sourceRegion = new RegionFile(regionPath, coords[0], coords[1])) {
                    List<ChunkData> chunks = sourceRegion.readAllChunks();
                    total = total.plus(mergeChunks(targetStorage, serverId, dimension, chunks));
                }
            }
        }
        return total;
    }

    /**
     * Computes chunk positions where the local player has strictly newer data than the remote peer.
     */
    public static List<Long> computeChunksToSend(Map<Long, Long> localManifest, Map<Long, Long> remoteManifest) {
        List<Long> toSend = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : localManifest.entrySet()) {
            long pos = entry.getKey();
            long localTs = entry.getValue();
            long remoteTs = remoteManifest.getOrDefault(pos, 0L);
            if (localTs > remoteTs) {
                toSend.add(pos);
            }
        }
        return toSend;
    }

    /**
     * Computes chunk positions where the remote peer has strictly newer data than the local player.
     */
    public static List<Long> computeMissingOrNewer(Map<Long, Long> localManifest, Map<Long, Long> remoteManifest) {
        return computeChunksToSend(remoteManifest, localManifest);
    }
}

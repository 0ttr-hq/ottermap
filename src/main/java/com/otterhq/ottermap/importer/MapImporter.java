package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.MapStorage;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Common interface for importing external Minecraft map mod data into OtterMap storage.
 */
public interface MapImporter {

    String getId();

    String getDisplayName();

    Optional<Path> detectDataDirectory(Path minecraftDir);

    CompletableFuture<ImportResult> importAsync(
            Path sourceDir,
            MapStorage storage,
            String serverId,
            String dimension,
            ProgressCallback progress
    );

    @FunctionalInterface
    interface ProgressCallback {
        void onProgress(int completed, int total, String message);
    }

    record ImportResult(
            String importerId,
            int filesScanned,
            int chunksImported,
            int chunksSkipped,
            int errors,
            long durationMs,
            String summary
    ) {
    }

    /**
     * Parses region coordinates from common filename patterns: {@code rx_rz.zip}, {@code rx,rz.png},
     * {@code rx,rz.zip}, or {@code r.rx.rz.*}.
     */
    static int[] parseRegionCoords(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return null;
        }
        String base = fileName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        if (base.startsWith("r.")) {
            String[] parts = base.split("\\.");
            if (parts.length >= 3) {
                return tryParsePair(parts[1], parts[2]);
            }
        }
        if (base.contains("_")) {
            String[] parts = base.split("_");
            if (parts.length >= 2) {
                return tryParsePair(parts[0], parts[1]);
            }
        }
        if (base.contains(",")) {
            String[] parts = base.split(",");
            if (parts.length >= 2) {
                return tryParsePair(parts[0], parts[1]);
            }
        }
        return null;
    }

    private static int[] tryParsePair(String a, String b) {
        try {
            return new int[]{Integer.parseInt(a), Integer.parseInt(b)};
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}

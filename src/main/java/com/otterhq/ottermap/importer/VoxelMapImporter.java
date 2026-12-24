package com.otterhq.ottermap.importer;

import com.otterhq.ottermap.storage.MapStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Importer stub for VoxelMap cache archives located under {@code .minecraft/voxelmap/cache/}.
 * Detects region cache files and provides the async framework hook for binary color/height decoding.
 */
public final class VoxelMapImporter implements MapImporter {

    @Override
    public String getId() {
        return "voxelmap";
    }

    @Override
    public String getDisplayName() {
        return "VoxelMap";
    }

    @Override
    public Optional<Path> detectDataDirectory(Path minecraftDir) {
        Path candidate = minecraftDir.resolve("voxelmap").resolve("cache");
        return Files.isDirectory(candidate) ? Optional.of(candidate) : Optional.empty();
    }

    @Override
    public CompletableFuture<ImportResult> importAsync(
            Path sourceDir,
            MapStorage storage,
            String serverId,
            String dimension,
            ProgressCallback progress
    ) {
        return CompletableFuture.supplyAsync(() -> {
            long startMs = System.currentTimeMillis();
            int scanned = 0;
            if (Files.isDirectory(sourceDir)) {
                try (Stream<Path> walk = Files.walk(sourceDir)) {
                    List<Path> cacheFiles = walk
                            .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".zip"))
                            .toList();
                    scanned = cacheFiles.size();
                    for (int i = 0; i < scanned; i++) {
                        if (progress != null) {
                            progress.onProgress(i + 1, scanned, "Inspected " + cacheFiles.get(i).getFileName());
                        }
                    }
                } catch (IOException ex) {
                    return new ImportResult(getId(), scanned, 0, 0, 1,
                            System.currentTimeMillis() - startMs,
                            "Failed reading VoxelMap cache: " + ex.getMessage());
                }
            }
            String summary = "Detected " + scanned + " VoxelMap cache archive(s). "
                    + "VoxelMap uses a proprietary binary format; import is not yet supported. "
                    + "Export your VoxelMap data to PNG tiles to import manually.";
            return new ImportResult(getId(), scanned, 0, 0, scanned > 0 ? 0 : 1,
                    System.currentTimeMillis() - startMs, summary);
        });
    }
}

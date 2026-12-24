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
 * Importer stub for CivModern data directories (location varies across modpack setups).
 * Detects known paths and reports discovered files while preserving the full async importer contract.
 */
public final class CivModernImporter implements MapImporter {

    @Override
    public String getId() {
        return "civmodern";
    }

    @Override
    public String getDisplayName() {
        return "CivModern";
    }

    @Override
    public Optional<Path> detectDataDirectory(Path minecraftDir) {
        List<Path> candidates = List.of(
                minecraftDir.resolve("civmodern"),
                minecraftDir.resolve("config").resolve("civmodern")
        );
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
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
                    List<Path> files = walk.filter(Files::isRegularFile).toList();
                    scanned = files.size();
                    for (int i = 0; i < scanned; i++) {
                        if (progress != null) {
                            progress.onProgress(i + 1, scanned, "Inspected " + files.get(i).getFileName());
                        }
                    }
                } catch (IOException ex) {
                    return new ImportResult(getId(), scanned, 0, 0, 1,
                            System.currentTimeMillis() - startMs,
                            "Failed reading CivModern directory: " + ex.getMessage());
                }
            }
            String summary = "Detected " + scanned + " CivModern file(s). "
                    + "CivModern uses a proprietary binary format; import is not yet supported. "
                    + "Export your CivModern data to PNG tiles to import manually.";
            return new ImportResult(getId(), scanned, 0, 0, scanned > 0 ? 0 : 1,
                    System.currentTimeMillis() - startMs, summary);
        });
    }
}

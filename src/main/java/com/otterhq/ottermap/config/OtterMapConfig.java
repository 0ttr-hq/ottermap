package com.otterhq.ottermap.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * JSON configuration model stored at {@code config/ottermap.json}.
 */
public final class OtterMapConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final double[] ZOOM_LEVELS = {0.5, 1.0, 2.0, 4.0};
    public static final List<String> SHAPES = List.of("circle", "square");
    public static final List<String> POSITIONS = List.of("top-right", "top-left", "bottom-right", "bottom-left");
    public static final int[] MINIMAP_SIZES = {96, 128, 160, 192, 224};
    public static final int[] RADAR_RANGES = {32, 64, 96, 128, 192, 256};

    public MinimapConfig minimap = new MinimapConfig();
    public RadarConfig radar = new RadarConfig();
    public CaptureConfig capture = new CaptureConfig();
    public StorageConfig storage = new StorageConfig();
    public SharingConfig sharing = new SharingConfig();
    public RenderingConfig rendering = new RenderingConfig();

    public static final class MinimapConfig {
        public boolean enabled = true;
        public int size = 128;
        public String shape = "circle";
        public String position = "top-right";
        public double zoom = 1.0;
    }

    public static final class RadarConfig {
        public boolean enabled = true;
        public int range = 64;
        public boolean showPlayers = true;
        public boolean showHostile = true;
        public boolean showPassive = false;
        public boolean showItems = false;
        public boolean showMisc = false;
        public boolean showHealthBars = true;
        public boolean highlightArmoredPlayers = true;
    }

    public static final class CaptureConfig {
        public long interval = 1000L;
        public boolean backgroundThread = true;
    }

    public static final class StorageConfig {
        public boolean historyEnabled = true;
        public int maxHistoryPerChunk = 10;
        public int maxHistoryAgeDays = 30;
    }

    public static final class SharingConfig {
        public boolean autoAccept = false;
        public long maxTransferRate = 1048576L;
    }

    public static final class RenderingConfig {
        public int tileCacheSize = 512;
        public boolean surfaceMode = true;
    }

    /**
     * Loads config from disk, writing defaults if absent or resetting invalid sections safely.
     */
    public static synchronized OtterMapConfig load(Path path) {
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                OtterMapConfig loaded = GSON.fromJson(reader, OtterMapConfig.class);
                if (loaded != null) {
                    loaded.validate();
                    return loaded;
                }
            } catch (Exception ignored) {
                // Fall back to defaults when config file cannot be parsed.
            }
        }
        OtterMapConfig defaults = new OtterMapConfig();
        defaults.validate();
        try {
            defaults.save(path);
        } catch (IOException ignored) {
            // Best-effort initial write.
        }
        return defaults;
    }

    public synchronized void save(Path path) throws IOException {
        validate();
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            GSON.toJson(this, writer);
        }
    }

    public synchronized void validate() {
        if (minimap == null) minimap = new MinimapConfig();
        if (radar == null) radar = new RadarConfig();
        if (capture == null) capture = new CaptureConfig();
        if (storage == null) storage = new StorageConfig();
        if (sharing == null) sharing = new SharingConfig();
        if (rendering == null) rendering = new RenderingConfig();

        minimap.size = clamp(minimap.size, 64, 320);
        String shape = minimap.shape == null ? "circle" : minimap.shape.toLowerCase(Locale.ROOT);
        minimap.shape = SHAPES.contains(shape) ? shape : "circle";
        String pos = minimap.position == null ? "top-right" : minimap.position.toLowerCase(Locale.ROOT);
        minimap.position = POSITIONS.contains(pos) ? pos : "top-right";
        minimap.zoom = nearestZoom(minimap.zoom);

        radar.range = clamp(radar.range, 16, 256);

        capture.interval = Math.max(100L, Math.min(60000L, capture.interval));

        storage.maxHistoryPerChunk = clamp(storage.maxHistoryPerChunk, 0, 100);
        storage.maxHistoryAgeDays = clamp(storage.maxHistoryAgeDays, 1, 3650);

        sharing.maxTransferRate = Math.max(8192L, Math.min(64L * 1024L * 1024L, sharing.maxTransferRate));

        rendering.tileCacheSize = clamp(rendering.tileCacheSize, 16, 2048);
    }

    public synchronized double zoomIn() {
        int idx = zoomIndex(minimap.zoom);
        if (idx < ZOOM_LEVELS.length - 1) {
            minimap.zoom = ZOOM_LEVELS[idx + 1];
        }
        return minimap.zoom;
    }

    public synchronized double zoomOut() {
        int idx = zoomIndex(minimap.zoom);
        if (idx > 0) {
            minimap.zoom = ZOOM_LEVELS[idx - 1];
        }
        return minimap.zoom;
    }

    public synchronized String cycleShape() {
        int idx = SHAPES.indexOf(minimap.shape);
        minimap.shape = SHAPES.get((idx + 1) % SHAPES.size());
        return minimap.shape;
    }

    public synchronized String cyclePosition() {
        int idx = POSITIONS.indexOf(minimap.position);
        minimap.position = POSITIONS.get((idx + 1) % POSITIONS.size());
        return minimap.position;
    }

    public synchronized int cycleSize() {
        for (int s : MINIMAP_SIZES) {
            if (s > minimap.size) {
                minimap.size = s;
                return minimap.size;
            }
        }
        minimap.size = MINIMAP_SIZES[0];
        return minimap.size;
    }

    public synchronized int cycleRadarRange() {
        for (int r : RADAR_RANGES) {
            if (r > radar.range) {
                radar.range = r;
                return radar.range;
            }
        }
        radar.range = RADAR_RANGES[0];
        return radar.range;
    }

    public String toJson() {
        synchronized (this) {
            return GSON.toJson(this);
        }
    }

    public static OtterMapConfig fromJson(String json) {
        OtterMapConfig parsed = GSON.fromJson(json, OtterMapConfig.class);
        if (parsed == null) {
            parsed = new OtterMapConfig();
        }
        parsed.validate();
        return parsed;
    }

    private static int zoomIndex(double value) {
        int best = 0;
        double bestDiff = Double.MAX_VALUE;
        for (int i = 0; i < ZOOM_LEVELS.length; i++) {
            double diff = Math.abs(ZOOM_LEVELS[i] - value);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    private static double nearestZoom(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return 1.0;
        }
        return ZOOM_LEVELS[zoomIndex(value)];
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}

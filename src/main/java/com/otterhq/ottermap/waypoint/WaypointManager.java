package com.otterhq.ottermap.waypoint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.otterhq.ottermap.storage.MapStorage;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe per-server waypoint store persisted as {@code <storageRoot>/<server-id>/waypoints.json}.
 */
public final class WaypointManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type LIST_TYPE = new TypeToken<List<Waypoint>>() {}.getType();

    private final Path storageRoot;
    private final Map<String, Map<String, Waypoint>> cache = new ConcurrentHashMap<>();

    public WaypointManager(Path storageRoot) {
        this.storageRoot = storageRoot;
    }

    public synchronized void addWaypoint(String serverId, Waypoint waypoint) throws IOException {
        String normServer = MapStorage.sanitizeId(serverId);
        Waypoint normalized = new Waypoint(
                waypoint.name(),
                waypoint.x(),
                waypoint.y(),
                waypoint.z(),
                MapStorage.normalizeDimensionId(waypoint.dimension()),
                waypoint.color(),
                waypoint.visible(),
                waypoint.createdAt()
        );
        Map<String, Waypoint> serverMap = loadServerMap(normServer);
        serverMap.put(waypointKey(normalized.name(), normalized.dimension()), normalized);
        saveServerMap(normServer, serverMap);
    }

    public synchronized boolean removeWaypoint(String serverId, String dimension, String name) throws IOException {
        String normServer = MapStorage.sanitizeId(serverId);
        String normDim = MapStorage.normalizeDimensionId(dimension);
        Map<String, Waypoint> serverMap = loadServerMap(normServer);
        Waypoint removed = serverMap.remove(waypointKey(name, normDim));
        if (removed == null) {
            // Fall back to removing by name across any dimension if not found in the active one.
            String lower = name.trim().toLowerCase(Locale.ROOT);
            String foundKey = null;
            for (Map.Entry<String, Waypoint> entry : serverMap.entrySet()) {
                if (entry.getValue().name().toLowerCase(Locale.ROOT).equals(lower)) {
                    foundKey = entry.getKey();
                    break;
                }
            }
            if (foundKey == null) {
                return false;
            }
            serverMap.remove(foundKey);
        }
        saveServerMap(normServer, serverMap);
        return true;
    }

    public synchronized Optional<Waypoint> getWaypoint(String serverId, String dimension, String name) {
        String normServer = MapStorage.sanitizeId(serverId);
        String normDim = MapStorage.normalizeDimensionId(dimension);
        Map<String, Waypoint> serverMap = loadServerMap(normServer);
        return Optional.ofNullable(serverMap.get(waypointKey(name, normDim)));
    }

    public synchronized List<Waypoint> listWaypoints(String serverId, String dimension) {
        String normServer = MapStorage.sanitizeId(serverId);
        String normDim = dimension == null ? null : MapStorage.normalizeDimensionId(dimension);
        Map<String, Waypoint> serverMap = loadServerMap(normServer);
        List<Waypoint> result = new ArrayList<>();
        for (Waypoint wp : serverMap.values()) {
            if (normDim == null || wp.dimension().equals(normDim)) {
                result.add(wp);
            }
        }
        result.sort(Comparator.comparing(Waypoint::name, String.CASE_INSENSITIVE_ORDER));
        return Collections.unmodifiableList(result);
    }

    public synchronized void clearServerCache(String serverId) {
        cache.remove(MapStorage.sanitizeId(serverId));
    }

    private Map<String, Waypoint> loadServerMap(String normServer) {
        Map<String, Waypoint> cached = cache.get(normServer);
        if (cached != null) {
            return cached;
        }
        Map<String, Waypoint> loaded = new LinkedHashMap<>();
        Path file = waypointsFile(normServer);
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                List<Waypoint> list = GSON.fromJson(reader, LIST_TYPE);
                if (list != null) {
                    for (Waypoint wp : list) {
                        if (wp != null && wp.name() != null && !wp.name().isBlank()) {
                            String dim = MapStorage.normalizeDimensionId(wp.dimension());
                            Waypoint normalized = new Waypoint(
                                    wp.name(), wp.x(), wp.y(), wp.z(), dim, wp.color(), wp.visible(), wp.createdAt());
                            loaded.put(waypointKey(normalized.name(), dim), normalized);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Keep empty map if waypoint file is unreadable.
            }
        }
        cache.put(normServer, loaded);
        return loaded;
    }

    private void saveServerMap(String normServer, Map<String, Waypoint> serverMap) throws IOException {
        Path file = waypointsFile(normServer);
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        List<Waypoint> ordered = new ArrayList<>(serverMap.values());
        ordered.sort(Comparator.comparing(Waypoint::dimension)
                .thenComparing(Waypoint::name, String.CASE_INSENSITIVE_ORDER));
        try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            GSON.toJson(ordered, LIST_TYPE, writer);
        }
    }

    private Path waypointsFile(String normServer) {
        return storageRoot.resolve(normServer).resolve("waypoints.json");
    }

    private static String waypointKey(String name, String normDim) {
        return normDim + "::" + name.trim().toLowerCase(Locale.ROOT);
    }
}

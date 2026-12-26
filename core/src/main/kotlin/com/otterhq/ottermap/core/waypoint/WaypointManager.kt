package com.otterhq.ottermap.core.waypoint

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import com.otterhq.ottermap.core.model.sanitizeId
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Thread-safe per-server waypoint store persisted at `<storageRoot>/<server-id>/waypoints.json`.
 */
class WaypointManager(private val storageRoot: Path) {
    private val cache = HashMap<String, LinkedHashMap<String, Waypoint>>()

    @Synchronized
    fun addWaypoint(serverId: String, waypoint: Waypoint) {
        val normServer = sanitizeId(serverId)
        val normalized = waypoint.normalized()
        val serverMap = loadServerMap(normServer)
        serverMap[waypointKey(normalized.name, DimensionId.normalize(normalized.dimension))] = normalized
        saveServerMap(normServer, serverMap)
    }

    @Synchronized
    fun removeWaypoint(serverId: String, dimension: DimensionId, name: String): Boolean {
        val normServer = sanitizeId(serverId)
        val serverMap = loadServerMap(normServer)
        val key = waypointKey(name, dimension)
        if (serverMap.remove(key) == null) {
            val lower = name.trim().lowercase(Locale.ROOT)
            val fallbackKey = serverMap.entries.firstOrNull {
                it.value.name.lowercase(Locale.ROOT) == lower
            }?.key ?: return false
            serverMap.remove(fallbackKey)
        }
        saveServerMap(normServer, serverMap)
        return true
    }

    @Synchronized
    fun getWaypoint(serverId: String, dimension: DimensionId, name: String): Waypoint? =
        loadServerMap(sanitizeId(serverId))[waypointKey(name, dimension)]

    @Synchronized
    fun listWaypoints(serverId: String, dimension: DimensionId? = null): List<Waypoint> {
        val serverMap = loadServerMap(sanitizeId(serverId))
        return serverMap.values
            .filter { dimension == null || DimensionId.normalize(it.dimension) == dimension }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    @Synchronized
    fun clearServerCache(serverId: String) {
        cache.remove(sanitizeId(serverId))
    }

    private fun loadServerMap(normServer: String): LinkedHashMap<String, Waypoint> {
        cache[normServer]?.let { return it }
        val loaded = LinkedHashMap<String, Waypoint>()
        val file = waypointsFile(normServer)
        if (file.exists()) {
            runCatching {
                JSON.decodeFromString(LIST_SERIALIZER, file.readText())
            }.getOrNull()?.forEach { raw ->
                if (raw.name.isNotBlank()) {
                    val normalized = raw.normalized()
                    loaded[waypointKey(normalized.name, DimensionId.normalize(normalized.dimension))] = normalized
                }
            }
        }
        cache[normServer] = loaded
        return loaded
    }

    private fun saveServerMap(normServer: String, serverMap: Map<String, Waypoint>) {
        val file = waypointsFile(normServer)
        file.parent?.createDirectories()
        val ordered = serverMap.values.sortedWith(
            compareBy<Waypoint> { it.dimension }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        )
        file.writeText(JSON.encodeToString(LIST_SERIALIZER, ordered))
    }

    private fun waypointsFile(normServer: String): Path =
        storageRoot.resolve(normServer).resolve("waypoints.json")

    private fun waypointKey(name: String, dimension: DimensionId): String =
        "${dimension.value}::${name.trim().lowercase(Locale.ROOT)}"

    companion object {
        private val JSON = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        private val LIST_SERIALIZER = ListSerializer(Waypoint.serializer())
    }
}

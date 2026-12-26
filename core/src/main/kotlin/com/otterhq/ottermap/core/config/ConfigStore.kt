package com.otterhq.ottermap.core.config

import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Thread-safe loader/persister for [OtterMapConfig] backed by `config/stitchmap.json`.
 */
class ConfigStore(val path: Path) {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(OtterMapConfig) -> Unit>()

    @Volatile
    var current: OtterMapConfig = OtterMapConfig()
        private set

    fun addChangeListener(listener: (OtterMapConfig) -> Unit) {
        listeners.add(listener)
    }

    fun load(): OtterMapConfig {
        val loaded = synchronized(lock) {
            if (path.exists()) {
                val parsed = runCatching { OtterMapConfig.fromJson(path.readText()) }.getOrNull()
                if (parsed != null) {
                    current = parsed
                    return@synchronized parsed
                }
            }
            val defaults = OtterMapConfig().validated()
            current = defaults
            try {
                writeLocked(defaults)
            } catch (_: Exception) {
                // Best-effort initial write.
            }
            defaults
        }
        notifyListeners(loaded)
        return loaded
    }

    fun update(transform: (OtterMapConfig) -> OtterMapConfig): OtterMapConfig {
        val updated = synchronized(lock) {
            val next = transform(current).validated()
            current = next
            next
        }
        notifyListeners(updated)
        return updated
    }

    fun save() {
        val snapshot = synchronized(lock) {
            val valid = current.validated()
            current = valid
            writeLocked(valid)
            valid
        }
        notifyListeners(snapshot)
    }

    fun updateAndSave(transform: (OtterMapConfig) -> OtterMapConfig): OtterMapConfig {
        val updated = synchronized(lock) {
            val next = transform(current).validated()
            current = next
            writeLocked(next)
            next
        }
        notifyListeners(updated)
        return updated
    }

    private fun writeLocked(config: OtterMapConfig) {
        path.parent?.createDirectories()
        path.writeText(config.toJson())
    }

    private fun notifyListeners(config: OtterMapConfig) {
        for (listener in listeners) listener(config)
    }
}

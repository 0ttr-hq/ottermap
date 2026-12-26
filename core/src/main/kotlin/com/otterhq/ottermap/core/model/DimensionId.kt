package com.otterhq.ottermap.core.model

import java.util.Locale

fun sanitizeId(raw: String?): String {
    if (raw.isNullOrBlank()) return "default"
    val lower = raw.trim().lowercase(Locale.ROOT)
    val sb = StringBuilder(lower.length)
    var lastUnderscore = false
    for (c in lower) {
        if (sb.length >= 128) break
        val safe = (c in 'a'..'z') || (c in '0'..'9') || c == '.' || c == '-' || c == '_'
        if (safe) {
            sb.append(c)
            lastUnderscore = c == '_'
        } else if (!lastUnderscore) {
            sb.append('_')
            lastUnderscore = true
        }
    }
    var start = 0
    var end = sb.length
    while (start < end && (sb[start] == '.' || sb[start] == '_')) start++
    while (end > start && (sb[end - 1] == '.' || sb[end - 1] == '_')) end--
    val cleaned = sb.substring(start, end)
    return cleaned.ifEmpty { "default" }
}

@JvmInline
value class DimensionId private constructor(val value: String) {
    override fun toString(): String = value

    companion object {
        val OVERWORLD = DimensionId("overworld")
        val THE_NETHER = DimensionId("the_nether")
        val THE_END = DimensionId("the_end")

        fun normalize(raw: String?): DimensionId {
            if (raw.isNullOrBlank()) return OVERWORLD
            return when (val lower = raw.trim().lowercase(Locale.ROOT)) {
                "minecraft:overworld", "overworld", "dim0", "0" -> OVERWORLD
                "minecraft:the_nether", "the_nether", "nether", "dim-1", "-1" -> THE_NETHER
                "minecraft:the_end", "the_end", "end", "dim1", "1" -> THE_END
                else -> DimensionId(sanitizeId(lower))
            }
        }
    }
}

package com.otterhq.ottermap.core.render

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkSnapshot
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure Kotlin block/biome color lookup and shading table.
 */
object BlockColorTable {
    const val DEFAULT_TERRAIN_RGB = 0x7D8590

    private val BASE_COLORS: Map<String, Int> = mapOf(
        "minecraft:grass_block" to 0x79C05A,
        "minecraft:short_grass" to 0x79C05A,
        "minecraft:tall_grass" to 0x79C05A,
        "minecraft:fern" to 0x6CA84D,
        "minecraft:dirt" to 0x866043,
        "minecraft:coarse_dirt" to 0x77553B,
        "minecraft:podzol" to 0x5B3F22,
        "minecraft:mycelium" to 0x6F6265,
        "minecraft:mud" to 0x3C393D,
        "minecraft:dirt_path" to 0x9E7E46,
        "minecraft:farmland" to 0x754C2E,
        "minecraft:stone" to 0x7D7D7D,
        "minecraft:cobblestone" to 0x7A7A7A,
        "minecraft:andesite" to 0x888889,
        "minecraft:diorite" to 0xB8B8B8,
        "minecraft:granite" to 0x9A6C57,
        "minecraft:deepslate" to 0x4E4E52,
        "minecraft:tuff" to 0x6C6D67,
        "minecraft:bedrock" to 0x323232,
        "minecraft:gravel" to 0x837F7E,
        "minecraft:sand" to 0xDBCFA3,
        "minecraft:red_sand" to 0xBE6621,
        "minecraft:sandstone" to 0xD6C792,
        "minecraft:red_sandstone" to 0xB56220,
        "minecraft:clay" to 0x9FA6B3,
        "minecraft:water" to 0x3F76E4,
        "minecraft:bubble_column" to 0x3F76E4,
        "minecraft:kelp" to 0x3B6FD4,
        "minecraft:seagrass" to 0x3B6FD4,
        "minecraft:lava" to 0xCF5B18,
        "minecraft:obsidian" to 0x1A1424,
        "minecraft:crying_obsidian" to 0x2A1445,
        "minecraft:ice" to 0x90B7F8,
        "minecraft:packed_ice" to 0x8EB5F6,
        "minecraft:blue_ice" to 0x74A7FD,
        "minecraft:snow" to 0xF0F4F8,
        "minecraft:snow_block" to 0xEFF4F8,
        "minecraft:powder_snow" to 0xE6EEF5,
        "minecraft:oak_leaves" to 0x48912D,
        "minecraft:spruce_leaves" to 0x3F6A3F,
        "minecraft:birch_leaves" to 0x6D9445,
        "minecraft:jungle_leaves" to 0x3F9926,
        "minecraft:acacia_leaves" to 0x688C34,
        "minecraft:dark_oak_leaves" to 0x3A6E26,
        "minecraft:mangrove_leaves" to 0x5B8C31,
        "minecraft:cherry_leaves" to 0xE6A7C1,
        "minecraft:pale_oak_leaves" to 0x89928E,
        "minecraft:oak_log" to 0x6D5533,
        "minecraft:spruce_log" to 0x3B2611,
        "minecraft:birch_log" to 0xD7D5CD,
        "minecraft:jungle_log" to 0x554322,
        "minecraft:oak_planks" to 0xA2824E,
        "minecraft:spruce_planks" to 0x725430,
        "minecraft:birch_planks" to 0xC0AF79,
        "minecraft:dark_oak_planks" to 0x432B14,
        "minecraft:terracotta" to 0x985E43,
        "minecraft:bricks" to 0x966153,
        "minecraft:netherrack" to 0x612725,
        "minecraft:soul_sand" to 0x513E32,
        "minecraft:soul_soil" to 0x4B392E,
        "minecraft:basalt" to 0x4D4D53,
        "minecraft:blackstone" to 0x2A2429,
        "minecraft:crimson_nylium" to 0x821F1F,
        "minecraft:warped_nylium" to 0x2B7265,
        "minecraft:glowstone" to 0xE6BE68,
        "minecraft:magma_block" to 0x8E3F1F,
        "minecraft:nether_bricks" to 0x2C161A,
        "minecraft:end_stone" to 0xDBDFA0,
        "minecraft:purpur_block" to 0xAA7EAA,
        "minecraft:chorus_plant" to 0x5D3A5D
    )

    fun resolveColumnColor(
        chunk: ChunkSnapshot,
        x: Int,
        z: Int,
        northHeight: Int,
        surfaceMode: Boolean,
        fallbackColorResolver: ((String) -> Int?)? = null
    ): Argb {
        val blockId = chunk.blockId(x, z)
        if (blockId == ChunkSnapshot.DEFAULT_BLOCK) return Argb.TRANSPARENT

        val rgb = if (chunk.hasColors) {
            val stored = chunk.color(x, z)
            if (stored.value != 0) stored.rgb else lookupBaseRgb(blockId, fallbackColorResolver)
        } else {
            applyBiomeTint(lookupBaseRgb(blockId, fallbackColorResolver), blockId, chunk.biomeId(x, z))
        }

        val height = chunk.height(x, z)
        return if (surfaceMode) {
            val deltaY = height - northHeight
            val slopeFactor = when {
                deltaY > 0 -> (1.0f + deltaY * 0.06f).coerceAtMost(1.22f)
                deltaY < 0 -> (1.0f + deltaY * 0.06f).coerceAtLeast(0.72f)
                else -> 1.0f
            }
            val elevFactor = 1.0f + ((height - 64) * 0.0012f).coerceIn(-0.10f, 0.12f)
            shadeRgb(rgb, slopeFactor * elevFactor)
        } else {
            val light = chunk.blockLight(x, z)
            val lightFactor = 0.28f + (light / 15.0f) * 0.92f
            val depthFactor = 0.72f + (((height + 64) / 384.0f) * 0.35f).coerceIn(0.0f, 0.35f)
            val shaded = shadeRgb(rgb, lightFactor * depthFactor)
            if (light >= 10) blendWarm(shaded, (light - 9) * 0.05f) else shaded
        }
    }

    fun lookupBaseRgb(blockId: String, fallbackColorResolver: ((String) -> Int?)? = null): Int {
        if (blockId.isEmpty()) return DEFAULT_TERRAIN_RGB
        BASE_COLORS[blockId]?.let { return it }

        val lower = blockId.lowercase(Locale.ROOT)
        return when {
            "water" in lower -> 0x3F76E4
            "lava" in lower -> 0xCF5B18
            "leaves" in lower || "vine" in lower || "moss" in lower -> 0x4A8C33
            "grass" in lower -> 0x79C05A
            "snow" in lower -> 0xEFF4F8
            "ice" in lower -> 0x8EB5F6
            "red_sand" in lower -> 0xBE6621
            "sand" in lower -> 0xDBCFA3
            "deepslate" in lower -> 0x4E4E52
            "blackstone" in lower || "obsidian" in lower -> 0x262028
            "basalt" in lower -> 0x4D4D53
            "nether" in lower -> 0x612725
            "end_stone" in lower -> 0xDBDFA0
            "wood" in lower || "log" in lower || "planks" in lower -> 0x8E6F42
            "dirt" in lower || "mud" in lower || "soil" in lower -> 0x7A573B
            "stone" in lower || "cobble" in lower || "ore" in lower -> 0x7D7D7D
            "copper" in lower -> 0xB86A4D
            "iron" in lower -> 0xC8C8C8
            "gold" in lower -> 0xE6C846
            else -> fallbackColorResolver?.invoke(blockId)?.and(0xFFFFFF) ?: DEFAULT_TERRAIN_RGB
        }
    }

    private fun applyBiomeTint(baseRgb: Int, blockId: String, biomeId: String): Int {
        val b = biomeId.lowercase(Locale.ROOT)
        if ("water" in blockId) {
            return when {
                "swamp" in b -> 0x617B64
                "warm_ocean" in b -> 0x43D5EE
                "lukewarm_ocean" in b -> 0x45ADF2
                "cold_ocean" in b || "frozen" in b -> 0x3D57D6
                else -> baseRgb
            }
        }
        if ("grass" in blockId || "leaves" in blockId) {
            return when {
                "desert" in b || "savanna" in b || "badlands" in b -> blendTint(baseRgb, 0xBFB755)
                "swamp" in b -> blendTint(baseRgb, 0x6A7039)
                "jungle" in b -> blendTint(baseRgb, 0x59C93C)
                "taiga" in b || "snow" in b || "grove" in b -> blendTint(baseRgb, 0x80B497)
                "dark_forest" in b -> blendTint(baseRgb, 0x507A32)
                "pale_garden" in b -> blendTint(baseRgb, 0x778272)
                else -> baseRgb
            }
        }
        return baseRgb
    }

    private fun blendTint(baseRgb: Int, tintRgb: Int): Int {
        val r = (((baseRgb ushr 16) and 0xFF) + ((tintRgb ushr 16) and 0xFF)) / 2
        val g = (((baseRgb ushr 8) and 0xFF) + ((tintRgb ushr 8) and 0xFF)) / 2
        val b = ((baseRgb and 0xFF) + (tintRgb and 0xFF)) / 2
        return (r shl 16) or (g shl 8) or b
    }

    private fun shadeRgb(rgb: Int, factor: Float): Argb = Argb.of(
        0xFF,
        (((rgb ushr 16) and 0xFF) * factor).roundToInt().coerceIn(0, 255),
        (((rgb ushr 8) and 0xFF) * factor).roundToInt().coerceIn(0, 255),
        ((rgb and 0xFF) * factor).roundToInt().coerceIn(0, 255)
    )

    private fun blendWarm(argb: Argb, strength: Float): Argb {
        val s = strength.coerceIn(0.0f, 0.45f)
        val r = (argb.red * (1.0f - s) + 255 * s).roundToInt().coerceIn(0, 255)
        val g = (argb.green * (1.0f - s) + 210 * s).roundToInt().coerceIn(0, 255)
        val b = (argb.blue * (1.0f - s) + 120 * s).roundToInt().coerceIn(0, 255)
        return Argb.of(0xFF, r, g, b)
    }
}

package com.otterhq.ottermap.render;

import com.otterhq.ottermap.storage.ChunkData;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.MapColor;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves block and biome colors for both live chunk capture and background tile rendering.
 */
public final class BlockColors {
    private static final int DEFAULT_TERRAIN_RGB = 0x7D8590;
    private static final Map<String, Integer> BASE_COLORS = new HashMap<>();

    static {
        put("minecraft:grass_block", 0x79C05A);
        put("minecraft:short_grass", 0x79C05A);
        put("minecraft:tall_grass", 0x79C05A);
        put("minecraft:fern", 0x6CA84D);
        put("minecraft:dirt", 0x866043);
        put("minecraft:coarse_dirt", 0x77553B);
        put("minecraft:podzol", 0x5B3F22);
        put("minecraft:mycelium", 0x6F6265);
        put("minecraft:mud", 0x3C393D);
        put("minecraft:dirt_path", 0x9E7E46);
        put("minecraft:farmland", 0x754C2E);
        put("minecraft:stone", 0x7D7D7D);
        put("minecraft:cobblestone", 0x7A7A7A);
        put("minecraft:andesite", 0x888889);
        put("minecraft:diorite", 0xB8B8B8);
        put("minecraft:granite", 0x9A6C57);
        put("minecraft:deepslate", 0x4E4E52);
        put("minecraft:tuff", 0x6C6D67);
        put("minecraft:bedrock", 0x323232);
        put("minecraft:gravel", 0x837F7E);
        put("minecraft:sand", 0xDBCFA3);
        put("minecraft:red_sand", 0xBE6621);
        put("minecraft:sandstone", 0xD6C792);
        put("minecraft:red_sandstone", 0xB56220);
        put("minecraft:clay", 0x9FA6B3);
        put("minecraft:water", 0x3F76E4);
        put("minecraft:bubble_column", 0x3F76E4);
        put("minecraft:kelp", 0x3B6FD4);
        put("minecraft:seagrass", 0x3B6FD4);
        put("minecraft:lava", 0xCF5B18);
        put("minecraft:obsidian", 0x1A1424);
        put("minecraft:crying_obsidian", 0x2A1445);
        put("minecraft:ice", 0x90B7F8);
        put("minecraft:packed_ice", 0x8EB5F6);
        put("minecraft:blue_ice", 0x74A7FD);
        put("minecraft:snow", 0xF0F4F8);
        put("minecraft:snow_block", 0xEFF4F8);
        put("minecraft:powder_snow", 0xE6EEF5);
        put("minecraft:oak_leaves", 0x48912D);
        put("minecraft:spruce_leaves", 0x3F6A3F);
        put("minecraft:birch_leaves", 0x6D9445);
        put("minecraft:jungle_leaves", 0x3F9926);
        put("minecraft:acacia_leaves", 0x688C34);
        put("minecraft:dark_oak_leaves", 0x3A6E26);
        put("minecraft:mangrove_leaves", 0x5B8C31);
        put("minecraft:cherry_leaves", 0xE6A7C1);
        put("minecraft:pale_oak_leaves", 0x89928E);
        put("minecraft:oak_log", 0x6D5533);
        put("minecraft:spruce_log", 0x3B2611);
        put("minecraft:birch_log", 0xD7D5CD);
        put("minecraft:jungle_log", 0x554322);
        put("minecraft:oak_planks", 0xA2824E);
        put("minecraft:spruce_planks", 0x725430);
        put("minecraft:birch_planks", 0xC0AF79);
        put("minecraft:dark_oak_planks", 0x432B14);
        put("minecraft:terracotta", 0x985E43);
        put("minecraft:bricks", 0x966153);
        put("minecraft:netherrack", 0x612725);
        put("minecraft:soul_sand", 0x513E32);
        put("minecraft:soul_soil", 0x4B392E);
        put("minecraft:basalt", 0x4D4D53);
        put("minecraft:blackstone", 0x2A2429);
        put("minecraft:crimson_nylium", 0x821F1F);
        put("minecraft:warped_nylium", 0x2B7265);
        put("minecraft:glowstone", 0xE6BE68);
        put("minecraft:magma_block", 0x8E3F1F);
        put("minecraft:nether_bricks", 0x2C161A);
        put("minecraft:end_stone", 0xDBDFA0);
        put("minecraft:purpur_block", 0xAA7EAA);
        put("minecraft:chorus_plant", 0x5D3A5D);
    }

    private BlockColors() {
    }

    /**
     * Captures a live ARGB block color on the client thread using Minecraft's block color
     * providers (for biome-tinted grass, leaves, and water) and {@link MapColor} fallback.
     */
    public static int extractLiveColor(ClientWorld world, BlockState state, BlockPos pos) {
        if (state == null || state.isAir()) {
            return 0;
        }
        try {
            int tinted = MinecraftClient.getInstance().getBlockColors().getColor(state, world, pos, 0);
            if (tinted != -1) {
                return 0xFF000000 | (tinted & 0xFFFFFF);
            }
        } catch (Throwable ignored) {
            // Fall through to map color.
        }
        MapColor mapColor = state.getMapColor(world, pos);
        if (mapColor != null && mapColor != MapColor.CLEAR) {
            return 0xFF000000 | (mapColor.color & 0xFFFFFF);
        }
        String blockId = Registries.BLOCK.getId(state.getBlock()).toString();
        return 0xFF000000 | lookupBaseRgb(blockId);
    }

    /**
     * Resolves the shaded ARGB pixel color for a column inside {@link ChunkData}.
     * Safe to invoke from background tile rendering threads.
     */
    public static int resolveColumnColor(
            ChunkData chunk,
            int x,
            int z,
            int northHeight,
            boolean surfaceMode
    ) {
        String blockId = chunk.getBlockId(x, z);
        if (ChunkData.DEFAULT_BLOCK.equals(blockId)) {
            return 0x00000000;
        }

        int rgb;
        if (chunk.hasColors()) {
            int stored = chunk.getColor(x, z);
            rgb = stored != 0 ? (stored & 0xFFFFFF) : lookupBaseRgb(blockId);
        } else {
            rgb = applyBiomeTint(lookupBaseRgb(blockId), blockId, chunk.getBiomeId(x, z));
        }

        int height = chunk.getHeight(x, z);
        if (surfaceMode) {
            int deltaY = height - northHeight;
            float slopeFactor;
            if (deltaY > 0) {
                slopeFactor = Math.min(1.22f, 1.0f + deltaY * 0.06f);
            } else if (deltaY < 0) {
                slopeFactor = Math.max(0.72f, 1.0f + deltaY * 0.06f);
            } else {
                slopeFactor = 1.0f;
            }
            // Subtle elevation contrast centered around sea level.
            float elevFactor = 1.0f + Math.max(-0.10f, Math.min(0.12f, (height - 64) * 0.0012f));
            return shadeRgb(rgb, slopeFactor * elevFactor);
        } else {
            int light = chunk.getBlockLight(x, z);
            float lightFactor = 0.28f + (light / 15.0f) * 0.92f;
            float depthFactor = 0.72f + Math.max(0.0f, Math.min(0.35f, (height + 64) / 384.0f * 0.35f));
            int shaded = shadeRgb(rgb, lightFactor * depthFactor);
            if (light >= 10) {
                return blendWarm(shaded, (light - 9) * 0.05f);
            }
            return shaded;
        }
    }

    public static int lookupBaseRgb(String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return DEFAULT_TERRAIN_RGB;
        }
        Integer direct = BASE_COLORS.get(blockId);
        if (direct != null) {
            return direct;
        }
        // Heuristic lookup for unmapped modded or variant blocks.
        String lower = blockId.toLowerCase(Locale.ROOT);
        if (lower.contains("water")) return 0x3F76E4;
        if (lower.contains("lava")) return 0xCF5B18;
        if (lower.contains("leaves") || lower.contains("vine") || lower.contains("moss")) return 0x4A8C33;
        if (lower.contains("grass")) return 0x79C05A;
        if (lower.contains("snow")) return 0xEFF4F8;
        if (lower.contains("ice")) return 0x8EB5F6;
        if (lower.contains("red_sand")) return 0xBE6621;
        if (lower.contains("sand")) return 0xDBCFA3;
        if (lower.contains("deepslate")) return 0x4E4E52;
        if (lower.contains("blackstone") || lower.contains("obsidian")) return 0x262028;
        if (lower.contains("basalt")) return 0x4D4D53;
        if (lower.contains("nether")) return 0x612725;
        if (lower.contains("end_stone")) return 0xDBDFA0;
        if (lower.contains("wood") || lower.contains("log") || lower.contains("planks")) return 0x8E6F42;
        if (lower.contains("dirt") || lower.contains("mud") || lower.contains("soil")) return 0x7A573B;
        if (lower.contains("stone") || lower.contains("cobble") || lower.contains("ore")) return 0x7D7D7D;
        if (lower.contains("copper")) return 0xB86A4D;
        if (lower.contains("iron")) return 0xC8C8C8;
        if (lower.contains("gold")) return 0xE6C846;

        try {
            Identifier id = Identifier.tryParse(blockId);
            if (id != null) {
                Block block = Registries.BLOCK.get(id);
                MapColor mapColor = block.getDefaultMapColor();
                if (mapColor != null && mapColor != MapColor.CLEAR) {
                    return mapColor.color & 0xFFFFFF;
                }
            }
        } catch (Throwable ignored) {
            // Safe fallback outside bootstrapped Minecraft runtime.
        }
        return DEFAULT_TERRAIN_RGB;
    }

    private static int applyBiomeTint(int baseRgb, String blockId, String biomeId) {
        if (biomeId == null) {
            return baseRgb;
        }
        String b = biomeId.toLowerCase(Locale.ROOT);
        if (blockId.contains("water")) {
            if (b.contains("swamp")) return 0x617B64;
            if (b.contains("warm_ocean")) return 0x43D5EE;
            if (b.contains("lukewarm_ocean")) return 0x45ADF2;
            if (b.contains("cold_ocean") || b.contains("frozen")) return 0x3D57D6;
            return baseRgb;
        }
        if (blockId.contains("grass") || blockId.contains("leaves")) {
            if (b.contains("desert") || b.contains("savanna") || b.contains("badlands")) {
                return shadeTint(baseRgb, 0xBFB755);
            }
            if (b.contains("swamp")) return shadeTint(baseRgb, 0x6A7039);
            if (b.contains("jungle")) return shadeTint(baseRgb, 0x59C93C);
            if (b.contains("taiga") || b.contains("snow") || b.contains("grove")) return shadeTint(baseRgb, 0x80B497);
            if (b.contains("dark_forest")) return shadeTint(baseRgb, 0x507A32);
            if (b.contains("pale_garden")) return shadeTint(baseRgb, 0x778272);
        }
        return baseRgb;
    }

    private static int shadeTint(int baseRgb, int tintRgb) {
        int r = (((baseRgb >>> 16) & 0xFF) + ((tintRgb >>> 16) & 0xFF)) / 2;
        int g = (((baseRgb >>> 8) & 0xFF) + ((tintRgb >>> 8) & 0xFF)) / 2;
        int b = ((baseRgb & 0xFF) + (tintRgb & 0xFF)) / 2;
        return (r << 16) | (g << 8) | b;
    }

    private static int shadeRgb(int rgb, float factor) {
        int r = clampChannel(Math.round(((rgb >>> 16) & 0xFF) * factor));
        int g = clampChannel(Math.round(((rgb >>> 8) & 0xFF) * factor));
        int b = clampChannel(Math.round((rgb & 0xFF) * factor));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int blendWarm(int argb, float strength) {
        float s = Math.max(0.0f, Math.min(0.45f, strength));
        int r = clampChannel(Math.round(((argb >>> 16) & 0xFF) * (1.0f - s) + 255 * s));
        int g = clampChannel(Math.round(((argb >>> 8) & 0xFF) * (1.0f - s) + 210 * s));
        int b = clampChannel(Math.round((argb & 0xFF) * (1.0f - s) + 120 * s));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int clampChannel(int value) {
        return Math.max(0, Math.min(255, value));
    }

    private static void put(String id, int rgb) {
        BASE_COLORS.put(id, rgb);
    }
}

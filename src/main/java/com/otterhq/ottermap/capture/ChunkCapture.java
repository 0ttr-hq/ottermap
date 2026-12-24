package com.otterhq.ottermap.capture;

import com.otterhq.ottermap.render.BlockColors;
import com.otterhq.ottermap.storage.ChunkData;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Extracts lightweight terrain snapshots from loaded client chunks and builds {@link ChunkData}
 * objects off the render thread.
 */
public final class ChunkCapture {

    private ChunkCapture() {
    }

    /**
     * Raw column snapshot extracted quickly while the chunk is guaranteed loaded on the client thread.
     */
    public record RawChunkSnapshot(
            String serverId,
            String dimension,
            int chunkX,
            int chunkZ,
            long timestamp,
            String[] blockIds,
            short[] heights,
            byte[] blockLight,
            int[] colors,
            String[] biomes
    ) {
    }

    /**
     * Reads top surface blocks, heights, 4x4 biomes, block light, and live block colors from a chunk.
     * Supports both open-sky dimensions and ceiling dimensions such as the Nether.
     */
    public static RawChunkSnapshot snapshotChunk(
            ClientWorld world,
            WorldChunk chunk,
            String serverId,
            String dimension,
            int playerY
    ) {
        int chunkX = chunk.getPos().x;
        int chunkZ = chunk.getPos().z;
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        int bottomY = world.getBottomY();
        int topY = world.getTopYInclusive();
        boolean hasCeiling = world.getDimension().hasCeiling();

        String[] blockIds = new String[ChunkData.COLUMN_COUNT];
        short[] heights = new short[ChunkData.COLUMN_COUNT];
        byte[] blockLight = new byte[ChunkData.COLUMN_COUNT];
        int[] colors = new int[ChunkData.COLUMN_COUNT];
        String[] biomes = new String[ChunkData.BIOME_COUNT];

        BlockPos.Mutable pos = new BlockPos.Mutable();
        int biomeSampleY = hasCeiling ? Math.max(bottomY, Math.min(topY, playerY)) : 64;

        for (int z = 0; z < ChunkData.SIZE; z++) {
            int worldZ = baseZ + z;
            for (int x = 0; x < ChunkData.SIZE; x++) {
                int worldX = baseX + x;
                int idx = (z << 4) | x;

                int foundY = hasCeiling
                        ? findCeilingFloorY(chunk, pos, worldX, worldZ, bottomY, topY, playerY)
                        : findSurfaceY(chunk, pos, worldX, worldZ, x, z, bottomY, topY);

                pos.set(worldX, foundY, worldZ);
                BlockState state = chunk.getBlockState(pos);
                blockIds[idx] = state.isAir()
                        ? ChunkData.DEFAULT_BLOCK
                        : Registries.BLOCK.getId(state.getBlock()).toString();
                heights[idx] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, foundY));
                colors[idx] = state.isAir() ? 0 : BlockColors.extractLiveColor(world, state, pos);

                pos.set(worldX, Math.min(topY, foundY + 1), worldZ);
                blockLight[idx] = (byte) Math.max(0, Math.min(15, world.getLightLevel(LightType.BLOCK, pos)));
            }
        }

        int quartY = biomeSampleY >> 2;
        for (int bz = 0; bz < ChunkData.BIOME_GRID_SIZE; bz++) {
            for (int bx = 0; bx < ChunkData.BIOME_GRID_SIZE; bx++) {
                int bIdx = (bz << 2) | bx;
                biomes[bIdx] = chunk.getBiomeForNoiseGen(bx, quartY, bz)
                        .getKey()
                        .map(key -> key.getValue().toString())
                        .orElse(ChunkData.DEFAULT_BIOME);
            }
        }

        return new RawChunkSnapshot(
                serverId,
                dimension,
                chunkX,
                chunkZ,
                System.currentTimeMillis(),
                blockIds,
                heights,
                blockLight,
                colors,
                biomes
        );
    }

    /**
     * Converts a raw snapshot into a palette-compressed {@link ChunkData} instance.
     * Intended to run on a background worker thread.
     */
    public static ChunkData buildChunkData(RawChunkSnapshot snapshot) {
        ChunkData.Builder builder = ChunkData.builder(snapshot.chunkX(), snapshot.chunkZ())
                .timestamp(snapshot.timestamp());

        for (int z = 0; z < ChunkData.SIZE; z++) {
            for (int x = 0; x < ChunkData.SIZE; x++) {
                int idx = (z << 4) | x;
                builder.setColumn(
                        x,
                        z,
                        snapshot.blockIds()[idx],
                        snapshot.heights()[idx],
                        snapshot.blockLight()[idx] & 0x0F,
                        snapshot.colors()[idx]
                );
            }
        }

        for (int bz = 0; bz < ChunkData.BIOME_GRID_SIZE; bz++) {
            for (int bx = 0; bx < ChunkData.BIOME_GRID_SIZE; bx++) {
                builder.setBiome(bx, bz, snapshot.biomes()[(bz << 2) | bx]);
            }
        }
        return builder.build();
    }

    private static int findSurfaceY(
            WorldChunk chunk,
            BlockPos.Mutable pos,
            int worldX,
            int worldZ,
            int localX,
            int localZ,
            int bottomY,
            int topY
    ) {
        int sampled = chunk.sampleHeightmap(Heightmap.Type.WORLD_SURFACE, localX, localZ);
        int y = Math.min(topY, Math.max(bottomY, sampled));
        while (y > bottomY) {
            pos.set(worldX, y, worldZ);
            if (!chunk.getBlockState(pos).isAir()) {
                return y;
            }
            y--;
        }
        return bottomY;
    }

    private static int findCeilingFloorY(
            WorldChunk chunk,
            BlockPos.Mutable pos,
            int worldX,
            int worldZ,
            int bottomY,
            int topY,
            int playerY
    ) {
        int startY = Math.min(Math.min(topY, 120), Math.max(playerY + 16, 64));
        int y = startY;
        // Skip downward through solid ceiling blocks.
        while (y > bottomY) {
            pos.set(worldX, y, worldZ);
            if (chunk.getBlockState(pos).isAir()) {
                break;
            }
            y--;
        }
        // Now descend through air until hitting the navigable floor.
        while (y > bottomY) {
            pos.set(worldX, y, worldZ);
            if (!chunk.getBlockState(pos).isAir()) {
                return y;
            }
            y--;
        }
        return Math.max(bottomY, Math.min(topY, playerY));
    }
}

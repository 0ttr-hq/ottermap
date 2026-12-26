package com.otterhq.ottermap.fabric121.capture

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.model.ChunkCoord
import com.otterhq.ottermap.core.model.ChunkSnapshot
import com.otterhq.ottermap.core.model.DimensionId
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.levelgen.Heightmap

data class RawChunkSnapshot(
    val serverId: String,
    val dimension: DimensionId,
    val coord: ChunkCoord,
    val timestamp: Long,
    val blockIds: Array<String>,
    val heights: ShortArray,
    val blockLight: ByteArray,
    val colors: IntArray,
    val biomes: Array<String>
)

object ChunkSnapshotter {
    fun snapshotChunk(
        level: ClientLevel,
        chunk: LevelChunk,
        serverId: String,
        dimension: DimensionId,
        playerY: Int
    ): RawChunkSnapshot {
        val chunkX = chunk.pos.x
        val chunkZ = chunk.pos.z
        val baseX = chunkX shl 4
        val baseZ = chunkZ shl 4
        val bottomY = level.minY
        val topY = level.maxY
        val hasCeiling = level.dimensionType().hasCeiling()

        val blockIds = Array(ChunkSnapshot.COLUMN_COUNT) { ChunkSnapshot.DEFAULT_BLOCK }
        val heights = ShortArray(ChunkSnapshot.COLUMN_COUNT)
        val blockLight = ByteArray(ChunkSnapshot.COLUMN_COUNT)
        val colors = IntArray(ChunkSnapshot.COLUMN_COUNT)
        val biomes = Array(ChunkSnapshot.BIOME_COUNT) { ChunkSnapshot.DEFAULT_BIOME }

        val pos = BlockPos.MutableBlockPos()
        val biomeSampleY = if (hasCeiling) playerY.coerceIn(bottomY, topY) else 64

        for (z in 0 until ChunkSnapshot.SIZE) {
            val worldZ = baseZ + z
            for (x in 0 until ChunkSnapshot.SIZE) {
                val worldX = baseX + x
                val idx = (z shl 4) or x

                val foundY = if (hasCeiling) {
                    findCeilingFloorY(chunk, pos, worldX, worldZ, bottomY, topY, playerY)
                } else {
                    findSurfaceY(chunk, pos, worldX, worldZ, x, z, bottomY, topY)
                }

                pos.set(worldX, foundY, worldZ)
                val state = chunk.getBlockState(pos)
                blockIds[idx] = if (state.isAir) {
                    ChunkSnapshot.DEFAULT_BLOCK
                } else {
                    BuiltInRegistries.BLOCK.getKey(state.block).toString()
                }
                heights[idx] = foundY.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                colors[idx] = if (state.isAir) 0 else BlockColors.extractLiveColor(level, state, pos).value

                pos.set(worldX, (foundY + 1).coerceAtMost(topY), worldZ)
                blockLight[idx] = level.getBrightness(LightLayer.BLOCK, pos).coerceIn(0, 15).toByte()
            }
        }

        val quartY = biomeSampleY shr 2
        for (bz in 0 until ChunkSnapshot.BIOME_GRID_SIZE) {
            for (bx in 0 until ChunkSnapshot.BIOME_GRID_SIZE) {
                val bIdx = (bz shl 2) or bx
                biomes[bIdx] = chunk.getNoiseBiome(bx, quartY, bz)
                    .unwrapKey()
                    .map { it.location().toString() }
                    .orElse(ChunkSnapshot.DEFAULT_BIOME)
            }
        }

        return RawChunkSnapshot(
            serverId = serverId,
            dimension = dimension,
            coord = ChunkCoord(chunkX, chunkZ),
            timestamp = System.currentTimeMillis(),
            blockIds = blockIds,
            heights = heights,
            blockLight = blockLight,
            colors = colors,
            biomes = biomes
        )
    }

    fun buildChunkSnapshot(snapshot: RawChunkSnapshot): ChunkSnapshot = ChunkSnapshot.build(snapshot.coord) {
        timestamp = snapshot.timestamp
        for (z in 0 until ChunkSnapshot.SIZE) {
            for (x in 0 until ChunkSnapshot.SIZE) {
                val idx = (z shl 4) or x
                setColumn(
                    x = x,
                    z = z,
                    blockId = snapshot.blockIds[idx],
                    height = snapshot.heights[idx].toInt(),
                    light = snapshot.blockLight[idx].toInt() and 0x0F,
                    argb = Argb(snapshot.colors[idx])
                )
            }
        }
        for (bz in 0 until ChunkSnapshot.BIOME_GRID_SIZE) {
            for (bx in 0 until ChunkSnapshot.BIOME_GRID_SIZE) {
                setBiome(bx, bz, snapshot.biomes[(bz shl 2) or bx])
            }
        }
    }

    private fun findSurfaceY(
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        worldX: Int,
        worldZ: Int,
        localX: Int,
        localZ: Int,
        bottomY: Int,
        topY: Int
    ): Int {
        var y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, localX, localZ).coerceIn(bottomY, topY)
        while (y > bottomY) {
            pos.set(worldX, y, worldZ)
            if (!chunk.getBlockState(pos).isAir) return y
            y--
        }
        return bottomY
    }

    private fun findCeilingFloorY(
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        worldX: Int,
        worldZ: Int,
        bottomY: Int,
        topY: Int,
        playerY: Int
    ): Int {
        var y = minOf(topY, 120).coerceAtMost(maxOf(playerY + 16, 64))
        while (y > bottomY) {
            pos.set(worldX, y, worldZ)
            if (chunk.getBlockState(pos).isAir) break
            y--
        }
        while (y > bottomY) {
            pos.set(worldX, y, worldZ)
            if (!chunk.getBlockState(pos).isAir) return y
            y--
        }
        return playerY.coerceIn(bottomY, topY)
    }
}

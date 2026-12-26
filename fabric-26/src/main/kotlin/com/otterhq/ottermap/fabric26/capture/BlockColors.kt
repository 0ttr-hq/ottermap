package com.otterhq.ottermap.fabric26.capture

import com.otterhq.ottermap.core.model.Argb
import com.otterhq.ottermap.core.render.BlockColorTable
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.MapColor

object BlockColors {
    fun extractLiveColor(level: ClientLevel, state: BlockState, pos: BlockPos): Argb {
        if (state.isAir) return Argb.TRANSPARENT
        try {
            val tintSource = Minecraft.getInstance().blockColors.getTintSource(state, 0)
            if (tintSource != null) {
                val tinted = tintSource.colorInWorld(state, level, pos)
                if (tinted != -1) return Argb.rgb(tinted)
            }
        } catch (_: Throwable) {
            // Fall through to map color.
        }
        val mapColor = state.getMapColor(level, pos)
        if (mapColor != MapColor.NONE) {
            return Argb.rgb(mapColor.col)
        }
        val blockId = BuiltInRegistries.BLOCK.getKey(state.block).toString()
        return Argb.rgb(BlockColorTable.lookupBaseRgb(blockId))
    }

    fun resolveRegistryColor(blockId: String): Int? = runCatching {
        val id = Identifier.tryParse(blockId) ?: return null
        val block = BuiltInRegistries.BLOCK.getValue(id)
        val mapColor = block.defaultMapColor()
        if (mapColor != MapColor.NONE) mapColor.col and 0xFFFFFF else null
    }.getOrNull()
}

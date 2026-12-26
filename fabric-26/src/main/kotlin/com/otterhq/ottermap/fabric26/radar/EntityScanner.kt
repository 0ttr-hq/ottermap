package com.otterhq.ottermap.fabric26.radar

import com.otterhq.ottermap.core.radar.ContactKind
import com.otterhq.ottermap.core.radar.RawEntitySample
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.util.Mth
import net.minecraft.world.entity.AgeableMob
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.ambient.AmbientCreature
import net.minecraft.world.entity.animal.fish.WaterAnimal
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.monster.Monster
import net.minecraft.world.entity.player.Player

object EntityScanner {
    fun sampleEntities(level: ClientLevel, self: LocalPlayer, partialTicks: Float): List<RawEntitySample> =
        buildList {
            for (entity in level.entitiesForRendering()) {
                if (entity === self || !entity.isAlive) continue
                val kind = classify(entity)
                val x = Mth.lerp(partialTicks.toDouble(), entity.xo, entity.x)
                val y = Mth.lerp(partialTicks.toDouble(), entity.yo, entity.y)
                val z = Mth.lerp(partialTicks.toDouble(), entity.zo, entity.z)
                val living = entity as? LivingEntity
                add(
                    RawEntitySample(
                        entityId = entity.id,
                        kind = kind,
                        label = if (kind == ContactKind.PLAYER) entity.name.string else "",
                        x = x,
                        y = y,
                        z = z,
                        health = living?.health ?: 0.0f,
                        maxHealth = living?.maxHealth ?: 0.0f,
                        armorPoints = living?.armorValue ?: 0
                    )
                )
            }
        }

    private fun classify(entity: Entity): ContactKind = when (entity) {
        is Player -> ContactKind.PLAYER
        is Monster, is Enemy -> ContactKind.HOSTILE
        is AgeableMob, is WaterAnimal, is AmbientCreature -> ContactKind.PASSIVE
        is ItemEntity -> ContactKind.ITEM
        else -> ContactKind.MISC
    }
}

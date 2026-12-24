package com.otterhq.ottermap.radar;

import com.otterhq.ottermap.config.OtterMapConfig;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.AmbientEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.mob.WaterCreatureEntity;
import net.minecraft.entity.passive.PassiveEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.MathHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Scans client world entities within radar range, classifies and filters them by config,
 * and smoothly interpolates their positions for flicker-free radar rendering.
 */
public final class EntityTracker {
    private static final double SMOOTHING = 0.45;

    private final OtterMapConfig config;
    private final Map<Integer, double[]> smoothedPositions = new HashMap<>();

    public EntityTracker(OtterMapConfig config) {
        this.config = config;
    }

    public enum EntityCategory {
        PLAYER,
        HOSTILE,
        PASSIVE,
        ITEM,
        MISC
    }

    public record TrackedEntity(
            int entityId,
            EntityCategory category,
            String label,
            double x,
            double y,
            double z,
            float health,
            float maxHealth,
            int armorPoints
    ) {
        public boolean isArmoredPlayer() {
            return category == EntityCategory.PLAYER && armorPoints > 0;
        }
    }

    public List<TrackedEntity> scan(ClientWorld world, ClientPlayerEntity self, float tickDelta) {
        if (world == null || self == null) {
            return List.of();
        }
        int maxRange = Math.max(16, Math.min(256, config.radar.range));
        double maxRangeSq = (double) maxRange * maxRange;
        double selfX = MathHelper.lerp(tickDelta, self.prevX, self.getX());
        double selfZ = MathHelper.lerp(tickDelta, self.prevZ, self.getZ());

        List<TrackedEntity> tracked = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();

        for (Entity entity : world.getEntities()) {
            if (entity == null || entity == self || !entity.isAlive()) {
                continue;
            }
            EntityCategory category = classify(entity);
            if (!isEnabled(category)) {
                continue;
            }

            double targetX = MathHelper.lerp(tickDelta, entity.prevX, entity.getX());
            double targetY = MathHelper.lerp(tickDelta, entity.prevY, entity.getY());
            double targetZ = MathHelper.lerp(tickDelta, entity.prevZ, entity.getZ());

            double dx = targetX - selfX;
            double dz = targetZ - selfZ;
            if ((dx * dx + dz * dz) > maxRangeSq) {
                continue;
            }

            int id = entity.getId();
            seen.add(id);
            double[] pos = smoothedPositions.get(id);
            if (pos == null) {
                pos = new double[]{targetX, targetY, targetZ};
                smoothedPositions.put(id, pos);
            } else {
                // Snap if entity teleported far away, otherwise smooth frame-to-frame motion.
                if (Math.abs(targetX - pos[0]) > 8.0 || Math.abs(targetZ - pos[2]) > 8.0) {
                    pos[0] = targetX;
                    pos[1] = targetY;
                    pos[2] = targetZ;
                } else {
                    pos[0] += (targetX - pos[0]) * SMOOTHING;
                    pos[1] += (targetY - pos[1]) * SMOOTHING;
                    pos[2] += (targetZ - pos[2]) * SMOOTHING;
                }
            }

            float health = 0.0f;
            float maxHealth = 0.0f;
            int armor = 0;
            if (entity instanceof LivingEntity living) {
                health = living.getHealth();
                maxHealth = living.getMaxHealth();
                armor = living.getArmor();
            }

            String label = category == EntityCategory.PLAYER ? entity.getName().getString() : "";
            tracked.add(new TrackedEntity(id, category, label, pos[0], pos[1], pos[2], health, maxHealth, armor));
        }

        smoothedPositions.keySet().retainAll(seen);
        return tracked;
    }

    public void clear() {
        smoothedPositions.clear();
    }

    private EntityCategory classify(Entity entity) {
        if (entity instanceof PlayerEntity) {
            return EntityCategory.PLAYER;
        }
        if (entity instanceof HostileEntity || entity instanceof Monster) {
            return EntityCategory.HOSTILE;
        }
        if (entity instanceof PassiveEntity || entity instanceof WaterCreatureEntity || entity instanceof AmbientEntity) {
            return EntityCategory.PASSIVE;
        }
        if (entity instanceof ItemEntity) {
            return EntityCategory.ITEM;
        }
        return EntityCategory.MISC;
    }

    private boolean isEnabled(EntityCategory category) {
        return switch (category) {
            case PLAYER -> config.radar.showPlayers;
            case HOSTILE -> config.radar.showHostile;
            case PASSIVE -> config.radar.showPassive;
            case ITEM -> config.radar.showItems;
            case MISC -> config.radar.showMisc;
        };
    }
}

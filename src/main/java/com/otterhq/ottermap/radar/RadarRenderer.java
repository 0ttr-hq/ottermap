package com.otterhq.ottermap.radar;

import com.otterhq.ottermap.config.OtterMapConfig;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;

import java.util.List;

/**
 * CivModern-style combat radar overlay rendered atop the minimap with color-coded entity dots,
 * armored player highlights, player name labels, optional health bars, and rim edge pointers.
 */
public final class RadarRenderer {
    public static final int COLOR_HOSTILE = 0xFFFF3B30;
    public static final int COLOR_PASSIVE = 0xFF34C759;
    public static final int COLOR_PLAYER = 0xFF00D8FF;
    public static final int COLOR_ITEM = 0xFFFFCC00;
    public static final int COLOR_MISC = 0xFFFFFFFF;
    private static final int COLOR_ARMOR_RING = 0xFFFFD60A;

    private final OtterMapConfig config;

    public RadarRenderer(OtterMapConfig config) {
        this.config = config;
    }

    public void render(
            DrawContext context,
            TextRenderer textRenderer,
            List<EntityTracker.TrackedEntity> entities,
            double playerX,
            double playerZ,
            double zoom,
            int mapX,
            int mapY,
            int size,
            boolean circular
    ) {
        if (entities.isEmpty()) {
            return;
        }
        double centerX = mapX + size / 2.0;
        double centerY = mapY + size / 2.0;
        double rimRadius = size / 2.0 - 4.0;

        for (EntityTracker.TrackedEntity entity : entities) {
            double rawDx = (entity.x() - playerX) * zoom;
            double rawDy = (entity.z() - playerZ) * zoom;

            boolean outside;
            double drawDx = rawDx;
            double drawDy = rawDy;
            if (circular) {
                double dist = Math.hypot(rawDx, rawDy);
                outside = dist > rimRadius;
                if (outside) {
                    double scale = rimRadius / dist;
                    drawDx = rawDx * scale;
                    drawDy = rawDy * scale;
                }
            } else {
                outside = Math.abs(rawDx) > rimRadius || Math.abs(rawDy) > rimRadius;
                if (outside) {
                    double scale = rimRadius / Math.max(Math.abs(rawDx), Math.abs(rawDy));
                    drawDx = rawDx * scale;
                    drawDy = rawDy * scale;
                }
            }

            int sx = (int) Math.round(centerX + drawDx);
            int sy = (int) Math.round(centerY + drawDy);
            int color = colorFor(entity.category());

            if (outside) {
                // Edge direction pointer for entities outside the minimap viewport yet inside radar range.
                drawEdgePointer(context, sx, sy, color, entity.isArmoredPlayer() && config.radar.highlightArmoredPlayers);
                continue;
            }

            if (entity.category() == EntityTracker.EntityCategory.PLAYER) {
                if (entity.isArmoredPlayer() && config.radar.highlightArmoredPlayers) {
                    context.fill(sx - 3, sy - 3, sx + 3, sy + 3, COLOR_ARMOR_RING);
                } else {
                    context.fill(sx - 3, sy - 3, sx + 3, sy + 3, 0xFF000000);
                }
                context.fill(sx - 2, sy - 2, sx + 2, sy + 2, color);

                if (config.radar.showHealthBars && entity.maxHealth() > 0.0f) {
                    drawHealthBar(context, sx, sy + 4, entity.health(), entity.maxHealth());
                }
                if (!entity.label().isEmpty()) {
                    drawScaledLabel(context, textRenderer, entity.label(), sx + 4, sy - 3, 0xFFFFFFFF);
                }
            } else if (entity.category() == EntityTracker.EntityCategory.HOSTILE) {
                context.fill(sx - 2, sy - 2, sx + 2, sy + 2, 0xFF000000);
                context.fill(sx - 1, sy - 1, sx + 1, sy + 1, color);
                if (config.radar.showHealthBars && entity.maxHealth() > 0.0f && entity.health() < entity.maxHealth()) {
                    drawHealthBar(context, sx, sy + 3, entity.health(), entity.maxHealth());
                }
            } else if (entity.category() == EntityTracker.EntityCategory.ITEM) {
                context.fill(sx - 1, sy - 1, sx + 1, sy + 1, color);
            } else {
                context.fill(sx - 2, sy - 2, sx + 2, sy + 2, 0xFF000000);
                context.fill(sx - 1, sy - 1, sx + 1, sy + 1, color);
            }
        }
    }

    private static void drawEdgePointer(DrawContext context, int sx, int sy, int color, boolean armored) {
        if (armored) {
            context.fill(sx - 3, sy - 3, sx + 3, sy + 3, COLOR_ARMOR_RING);
        } else {
            context.fill(sx - 2, sy - 2, sx + 2, sy + 2, 0xCC000000);
        }
        context.fill(sx - 1, sy - 1, sx + 1, sy + 1, color);
    }

    private static void drawHealthBar(DrawContext context, int centerX, int y, float health, float maxHealth) {
        int barW = 10;
        int x1 = centerX - barW / 2;
        float ratio = Math.max(0.0f, Math.min(1.0f, health / maxHealth));
        int fillW = Math.round(barW * ratio);
        int barColor = ratio > 0.5f ? 0xFF22C55E : (ratio > 0.25f ? 0xFFFACC15 : 0xFFEF4444);
        context.fill(x1 - 1, y - 1, x1 + barW + 1, y + 2, 0xCC000000);
        if (fillW > 0) {
            context.fill(x1, y, x1 + fillW, y + 1, barColor);
        }
    }

    private static void drawScaledLabel(
            DrawContext context,
            TextRenderer textRenderer,
            String text,
            int x,
            int y,
            int color
    ) {
        float scale = 0.7f;
        context.getMatrices().push();
        context.getMatrices().translate(x, y, 15.0f);
        context.getMatrices().scale(scale, scale, 1.0f);
        context.drawTextWithShadow(textRenderer, text, 0, 0, color);
        context.getMatrices().pop();
    }

    public static int colorFor(EntityTracker.EntityCategory category) {
        return switch (category) {
            case PLAYER -> COLOR_PLAYER;
            case HOSTILE -> COLOR_HOSTILE;
            case PASSIVE -> COLOR_PASSIVE;
            case ITEM -> COLOR_ITEM;
            case MISC -> COLOR_MISC;
        };
    }
}

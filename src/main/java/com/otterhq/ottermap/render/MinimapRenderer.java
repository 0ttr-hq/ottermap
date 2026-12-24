package com.otterhq.ottermap.render;

import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.radar.EntityTracker;
import com.otterhq.ottermap.radar.RadarRenderer;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.waypoint.Waypoint;
import com.otterhq.ottermap.waypoint.WaypointManager;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationAxis;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Renders the circular or square HUD minimap, waypoints, combat radar overlay, north indicator,
 * player arrow, and coordinate readout.
 */
public final class MinimapRenderer {
    private static final Identifier MINIMAP_TEX_ID = Identifier.of("ottermap", "dynamic/minimap");
    private static final int MARGIN = 8;
    private static final int UNEXPLORED_COLOR = 0xD0111827;
    private static final int GRID_COLOR = 0xD01B2638;
    private static final int BEZEL_OUTER = 0xFF334155;
    private static final int BEZEL_INNER = 0xFF1E293B;
    private static final int MAX_REBUILD_INTERVAL_MS = 50;

    private final OtterMapConfig config;
    private final TileCache tileCache;
    private final WaypointManager waypointManager;
    private final EntityTracker entityTracker;
    private final RadarRenderer radarRenderer;
    private final Supplier<String> serverIdSupplier;

    private NativeImageBackedTexture minimapTexture;
    private int textureSize;
    private boolean textureRegistered;

    private double lastPlayerX = Double.NaN;
    private double lastPlayerZ = Double.NaN;
    private double lastZoom = -1.0;
    private String lastShape = "";
    private String lastDim = "";
    private String lastServer = "";
    private boolean lastSurfaceMode = true;
    private long lastCacheVersion = -1L;
    private long lastRebuildMs;

    public MinimapRenderer(
            OtterMapConfig config,
            TileCache tileCache,
            WaypointManager waypointManager,
            EntityTracker entityTracker,
            RadarRenderer radarRenderer,
            Supplier<String> serverIdSupplier
    ) {
        this.config = config;
        this.tileCache = tileCache;
        this.waypointManager = waypointManager;
        this.entityTracker = entityTracker;
        this.radarRenderer = radarRenderer;
        this.serverIdSupplier = serverIdSupplier;
    }

    public void register() {
        HudRenderCallback.EVENT.register(this::render);
    }

    public void render(DrawContext context, RenderTickCounter tickCounter) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null || client.options.hudHidden) {
            return;
        }
        // Always drain a bounded batch of tile uploads/evictions on the render thread.
        tileCache.processPendingGpuOps(4);

        if (!config.minimap.enabled || client.currentScreen instanceof FullscreenMapScreen) {
            return;
        }

        String serverId = serverIdSupplier.get();
        if (serverId == null || serverId.isBlank()) {
            return;
        }

        float tickDelta = tickCounter.getTickDelta(false);
        ClientPlayerEntity player = client.player;
        double playerX = MathHelper.lerp(tickDelta, player.prevX, player.getX());
        double playerZ = MathHelper.lerp(tickDelta, player.prevZ, player.getZ());
        String dimension = client.world.getRegistryKey().getValue().toString();
        String normDim = MapStorage.normalizeDimensionId(dimension);

        int size = config.minimap.size;
        boolean circular = "circle".equalsIgnoreCase(config.minimap.shape);
        double zoom = config.minimap.zoom;
        boolean surfaceMode = config.rendering.surfaceMode;

        ensureTexture(client, size);
        if (shouldRebuild(serverId, normDim, playerX, playerZ, zoom, size, circular, surfaceMode)) {
            rebuildMinimapImage(serverId, normDim, playerX, playerZ, zoom, size, circular, surfaceMode);
        }

        int screenW = client.getWindow().getScaledWidth();
        int screenH = client.getWindow().getScaledHeight();
        int[] origin = computeOrigin(screenW, screenH, size, config.minimap.position);
        int mapX = origin[0];
        int mapY = origin[1];
        int centerX = mapX + size / 2;
        int centerY = mapY + size / 2;

        // Draw minimap terrain texture
        context.drawTexture(
                RenderLayer::getGuiTextured,
                MINIMAP_TEX_ID,
                mapX, mapY,
                0.0f, 0.0f,
                size, size,
                size, size
        );

        // Draw visible waypoint markers
        drawWaypoints(context, serverId, normDim, playerX, playerZ, zoom, mapX, mapY, size, circular);

        // Draw combat radar overlay
        if (config.radar.enabled) {
            List<EntityTracker.TrackedEntity> entities = entityTracker.scan(client.world, player, tickDelta);
            radarRenderer.render(context, client.textRenderer, entities, playerX, playerZ, zoom, mapX, mapY, size, circular);
        }

        // Draw player direction arrow at minimap center
        drawPlayerArrow(context, centerX, centerY, player.getYaw(tickDelta));

        // Draw North indicator at top rim
        context.fill(centerX - 5, mapY - 4, centerX + 5, mapY + 6, 0xCC0F172A);
        context.drawCenteredTextWithShadow(client.textRenderer, "N", centerX, mapY - 3, 0xFFFF5555);

        // Draw coordinates and zoom/mode label
        String coordsText = String.format(Locale.ROOT, "%d, %d, %d",
                player.getBlockX(), player.getBlockY(), player.getBlockZ());
        String infoText = String.format(Locale.ROOT, "%.1fx • %s",
                zoom, surfaceMode ? "Surface" : "Cave");

        boolean bottomAnchored = config.minimap.position.startsWith("bottom");
        int textY1 = bottomAnchored ? mapY - 22 : mapY + size + 4;
        int textY2 = textY1 + 10;
        context.drawCenteredTextWithShadow(client.textRenderer, coordsText, centerX, textY1, 0xFFE2E8F0);
        context.drawCenteredTextWithShadow(client.textRenderer, infoText, centerX, textY2, 0xFF94A3B8);
    }

    public void dispose() {
        if (textureRegistered) {
            MinecraftClient.getInstance().getTextureManager().destroyTexture(MINIMAP_TEX_ID);
            textureRegistered = false;
        }
        minimapTexture = null;
        textureSize = 0;
    }

    private void ensureTexture(MinecraftClient client, int size) {
        if (minimapTexture != null && textureSize == size && textureRegistered) {
            return;
        }
        if (textureRegistered) {
            client.getTextureManager().destroyTexture(MINIMAP_TEX_ID);
            textureRegistered = false;
        }
        NativeImage image = new NativeImage(NativeImage.Format.RGBA, size, size, false);
        minimapTexture = new NativeImageBackedTexture(image);
        client.getTextureManager().registerTexture(MINIMAP_TEX_ID, minimapTexture);
        textureRegistered = true;
        textureSize = size;
        lastCacheVersion = -1L;
    }

    private boolean shouldRebuild(
            String serverId,
            String normDim,
            double playerX,
            double playerZ,
            double zoom,
            int size,
            boolean circular,
            boolean surfaceMode
    ) {
        long cacheVer = tileCache.getVersion();
        String shape = circular ? "circle" : "square";
        if (cacheVer != lastCacheVersion
                || !serverId.equals(lastServer)
                || !normDim.equals(lastDim)
                || !shape.equals(lastShape)
                || Double.compare(zoom, lastZoom) != 0
                || surfaceMode != lastSurfaceMode
                || size != textureSize
                || Double.isNaN(lastPlayerX)) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (now - lastRebuildMs < MAX_REBUILD_INTERVAL_MS) {
            return false;
        }
        double dx = playerX - lastPlayerX;
        double dz = playerZ - lastPlayerZ;
        return (dx * dx + dz * dz) >= 0.25;
    }

    private void rebuildMinimapImage(
            String serverId,
            String normDim,
            double playerX,
            double playerZ,
            double zoom,
            int size,
            boolean circular,
            boolean surfaceMode
    ) {
        NativeImage image = minimapTexture.getImage();
        if (image == null) {
            return;
        }

        double center = (size - 1) / 2.0;
        double radius = size / 2.0;
        int tilePixels = TileRenderer.TILE_PIXELS;

        for (int py = 0; py < size; py++) {
            double dy = py - center;
            int worldZ = (int) Math.floor(playerZ + dy / zoom);
            int tileZ = Math.floorDiv(worldZ, tilePixels);
            int localTileZ = Math.floorMod(worldZ, tilePixels);

            for (int px = 0; px < size; px++) {
                double dx = px - center;
                if (circular) {
                    double dist = Math.hypot(dx, dy);
                    if (dist > radius) {
                        image.setColorArgb(px, py, 0x00000000);
                        continue;
                    }
                    if (dist >= radius - 1.0) {
                        image.setColorArgb(px, py, BEZEL_OUTER);
                        continue;
                    }
                    if (dist >= radius - 2.6) {
                        image.setColorArgb(px, py, BEZEL_INNER);
                        continue;
                    }
                } else {
                    if (px == 0 || py == 0 || px == size - 1 || py == size - 1) {
                        image.setColorArgb(px, py, BEZEL_OUTER);
                        continue;
                    }
                    if (px == 1 || py == 1 || px == size - 2 || py == size - 2) {
                        image.setColorArgb(px, py, BEZEL_INNER);
                        continue;
                    }
                }

                int worldX = (int) Math.floor(playerX + dx / zoom);
                int tileX = Math.floorDiv(worldX, tilePixels);
                int localTileX = Math.floorMod(worldX, tilePixels);

                int[] pixels = tileCache.getTilePixels(serverId, normDim, tileX, tileZ, surfaceMode);
                int argb = 0;
                if (pixels != null) {
                    argb = pixels[localTileZ * tilePixels + localTileX];
                }
                if ((argb & 0xFF000000) == 0) {
                    boolean gridLine = (Math.floorMod(worldX, 16) == 0) || (Math.floorMod(worldZ, 16) == 0);
                    argb = gridLine ? GRID_COLOR : UNEXPLORED_COLOR;
                }
                image.setColorArgb(px, py, argb);
            }
        }

        minimapTexture.upload();
        lastPlayerX = playerX;
        lastPlayerZ = playerZ;
        lastZoom = zoom;
        lastShape = circular ? "circle" : "square";
        lastDim = normDim;
        lastServer = serverId;
        lastSurfaceMode = surfaceMode;
        lastCacheVersion = tileCache.getVersion();
        lastRebuildMs = System.currentTimeMillis();
    }

    private void drawWaypoints(
            DrawContext context,
            String serverId,
            String normDim,
            double playerX,
            double playerZ,
            double zoom,
            int mapX,
            int mapY,
            int size,
            boolean circular
    ) {
        List<Waypoint> waypoints = waypointManager.listWaypoints(serverId, normDim);
        if (waypoints.isEmpty()) {
            return;
        }
        double centerX = mapX + size / 2.0;
        double centerY = mapY + size / 2.0;
        double maxOffset = size / 2.0 - 4.0;

        for (Waypoint wp : waypoints) {
            if (!wp.visible()) {
                continue;
            }
            double dx = (wp.x() + 0.5 - playerX) * zoom;
            double dy = (wp.z() + 0.5 - playerZ) * zoom;

            if (circular) {
                double dist = Math.hypot(dx, dy);
                if (dist > maxOffset) {
                    double scale = maxOffset / dist;
                    dx *= scale;
                    dy *= scale;
                }
            } else {
                dx = Math.max(-maxOffset, Math.min(maxOffset, dx));
                dy = Math.max(-maxOffset, Math.min(maxOffset, dy));
            }

            int sx = (int) Math.round(centerX + dx);
            int sy = (int) Math.round(centerY + dy);
            context.fill(sx - 2, sy - 2, sx + 2, sy + 2, 0xFF000000);
            context.fill(sx - 1, sy - 1, sx + 1, sy + 1, wp.color() | 0xFF000000);
        }
    }

    private static void drawPlayerArrow(DrawContext context, int centerX, int centerY, float yaw) {
        context.getMatrices().push();
        context.getMatrices().translate(centerX, centerY, 10.0f);
        context.getMatrices().multiply(RotationAxis.POSITIVE_Z.rotationDegrees(yaw - 180.0f));
        // Upward-pointing chevron arrow (north = 0 deg rotation when yaw == 180).
        context.fill(-1, -4, 1, -2, 0xFF000000);
        context.fill(-2, -2, 2, 1, 0xFF000000);
        context.fill(-3, 1, 3, 3, 0xFF000000);
        context.fill(0, -3, 1, -2, 0xFFFFFFFF);
        context.fill(-1, -2, 1, 0, 0xFFFFFFFF);
        context.fill(-2, 0, 2, 2, 0xFF38BDF8);
        context.getMatrices().pop();
    }

    private static int[] computeOrigin(int screenW, int screenH, int size, String position) {
        int x;
        int y;
        switch (position) {
            case "top-left" -> {
                x = MARGIN;
                y = MARGIN + 4;
            }
            case "bottom-left" -> {
                x = MARGIN;
                y = screenH - size - MARGIN - 4;
            }
            case "bottom-right" -> {
                x = screenW - size - MARGIN;
                y = screenH - size - MARGIN - 4;
            }
            default -> {
                x = screenW - size - MARGIN;
                y = MARGIN + 4;
            }
        }
        return new int[]{x, y};
    }
}

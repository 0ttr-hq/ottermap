package com.otterhq.ottermap.render;

import com.otterhq.ottermap.OtterMapClient;
import com.otterhq.ottermap.config.ConfigScreen;
import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.keybind.KeyBindings;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.waypoint.Waypoint;
import com.otterhq.ottermap.waypoint.WaypointManager;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.RotationAxis;
import org.lwjgl.glfw.GLFW;

import java.util.List;
import java.util.Locale;

/**
 * Fullscreen interactive map screen with pan/zoom, dimension tabs, surface/cave toggle,
 * waypoint markers, player marker, and coordinate search.
 */
public class FullscreenMapScreen extends Screen {
    private static final int TOP_BAR_HEIGHT = 28;
    private static final int BOTTOM_BAR_HEIGHT = 20;
    private static final double MIN_ZOOM = 0.125;
    private static final double MAX_ZOOM = 8.0;

    private final OtterMapConfig config;
    private final TileCache tileCache;
    private final WaypointManager waypointManager;
    private final String serverId;

    private String activeDimension;
    private double centerX;
    private double centerZ;
    private double zoom = 1.0;
    private boolean dragging;

    private TextFieldWidget searchField;
    private ButtonWidget modeButton;

    public FullscreenMapScreen() {
        this(
                OtterMapClient.getConfig(),
                OtterMapClient.getTileCache(),
                OtterMapClient.getWaypointManager(),
                OtterMapClient.getCurrentServerId()
        );
    }

    public FullscreenMapScreen(
            OtterMapConfig config,
            TileCache tileCache,
            WaypointManager waypointManager,
            String serverId
    ) {
        super(Text.translatable("screen.ottermap.map.title"));
        this.config = config;
        this.tileCache = tileCache;
        this.waypointManager = waypointManager;
        this.serverId = serverId == null ? "default" : serverId;
        this.activeDimension = "overworld";
    }

    @Override
    protected void init() {
        if (this.client != null && this.client.player != null && this.client.world != null && centerX == 0.0 && centerZ == 0.0) {
            this.centerX = this.client.player.getX();
            this.centerZ = this.client.player.getZ();
            this.activeDimension = MapStorage.normalizeDimensionId(
                    this.client.world.getRegistryKey().getValue().toString());
        }

        int y = 4;
        int x = 6;
        addDrawableChild(ButtonWidget.builder(Text.translatable("screen.ottermap.map.dim.overworld"), btn -> {
            activeDimension = "overworld";
        }).dimensions(x, y, 62, 20).build());
        x += 65;

        addDrawableChild(ButtonWidget.builder(Text.translatable("screen.ottermap.map.dim.nether"), btn -> {
            activeDimension = "the_nether";
        }).dimensions(x, y, 48, 20).build());
        x += 51;

        addDrawableChild(ButtonWidget.builder(Text.translatable("screen.ottermap.map.dim.end"), btn -> {
            activeDimension = "the_end";
        }).dimensions(x, y, 36, 20).build());
        x += 42;

        modeButton = addDrawableChild(ButtonWidget.builder(modeLabel(), btn -> {
            config.rendering.surfaceMode = !config.rendering.surfaceMode;
            btn.setMessage(modeLabel());
            OtterMapClient.applyAndSaveConfig();
        }).dimensions(x, y, 52, 20).build());
        x += 55;

        addDrawableChild(ButtonWidget.builder(Text.translatable("screen.ottermap.map.center"), btn -> centerOnPlayer())
                .dimensions(x, y, 46, 20).build());

        // Right-aligned coordinate search and config button
        int configW = 44;
        int goW = 28;
        int searchW = 92;
        int rightEdge = this.width - 6;

        addDrawableChild(ButtonWidget.builder(Text.translatable("screen.ottermap.map.config"), btn -> {
            if (this.client != null) {
                this.client.setScreen(new ConfigScreen(this));
            }
        }).dimensions(rightEdge - configW, y, configW, 20).build());

        int goX = rightEdge - configW - 4 - goW;
        addDrawableChild(ButtonWidget.builder(Text.translatable("screen.ottermap.map.go"), btn -> applySearch())
                .dimensions(goX, y, goW, 20).build());

        int searchX = goX - 4 - searchW;
        searchField = new TextFieldWidget(this.textRenderer, searchX, y + 1, searchW, 18,
                Text.translatable("screen.ottermap.map.search_placeholder"));
        searchField.setPlaceholder(Text.translatable("screen.ottermap.map.search_placeholder"));
        searchField.setMaxLength(48);
        addDrawableChild(searchField);
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // Intentionally empty to render a crisp flat backdrop without triggering a 1.21.4 double-blur pass.
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        tileCache.processPendingGpuOps(8);

        int viewTop = TOP_BAR_HEIGHT;
        int viewBottom = this.height - BOTTOM_BAR_HEIGHT;
        int viewHeight = Math.max(1, viewBottom - viewTop);
        double screenCenterX = this.width / 2.0;
        double screenCenterY = viewTop + viewHeight / 2.0;

        // Map background
        context.fill(0, viewTop, this.width, viewBottom, 0xFF0B1120);

        context.enableScissor(0, viewTop, this.width, viewBottom);
        renderTiles(context, screenCenterX, screenCenterY, viewHeight);
        renderWaypoints(context, screenCenterX, screenCenterY);
        renderPlayerMarker(context, screenCenterX, screenCenterY);
        context.disableScissor();

        // Top & bottom bars
        context.fill(0, 0, this.width, TOP_BAR_HEIGHT, 0xEE0F172A);
        context.fill(0, TOP_BAR_HEIGHT - 1, this.width, TOP_BAR_HEIGHT, 0xFF334155);
        context.fill(0, viewBottom, this.width, this.height, 0xEE0F172A);
        context.fill(0, viewBottom, this.width, viewBottom + 1, 0xFF334155);

        // Status bar text
        int cursorWorldX = (int) Math.floor(centerX + (mouseX - screenCenterX) / zoom);
        int cursorWorldZ = (int) Math.floor(centerZ + (mouseY - screenCenterY) / zoom);
        String leftInfo = String.format(Locale.ROOT, "Cursor: %d, %d  |  Dim: %s  |  Zoom: %.2fx",
                cursorWorldX, cursorWorldZ, activeDimension, zoom);
        context.drawTextWithShadow(this.textRenderer, leftInfo, 8, viewBottom + 6, 0xFFE2E8F0);
        String rightHint = "Drag to pan • Scroll to zoom • M/ESC close";
        int hintW = this.textRenderer.getWidth(rightHint);
        context.drawTextWithShadow(this.textRenderer, rightHint, this.width - hintW - 8, viewBottom + 6, 0xFF94A3B8);

        super.render(context, mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && mouseY > TOP_BAR_HEIGHT && mouseY < this.height - BOTTOM_BAR_HEIGHT) {
            dragging = true;
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (dragging && button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            centerX -= deltaX / zoom;
            centerZ -= deltaY / zoom;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && dragging) {
            dragging = false;
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (verticalAmount == 0.0) {
            return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
        }
        int viewTop = TOP_BAR_HEIGHT;
        int viewBottom = this.height - BOTTOM_BAR_HEIGHT;
        double screenCenterX = this.width / 2.0;
        double screenCenterY = viewTop + Math.max(1, viewBottom - viewTop) / 2.0;

        double beforeX = centerX + (mouseX - screenCenterX) / zoom;
        double beforeZ = centerZ + (mouseY - screenCenterY) / zoom;
        double factor = verticalAmount > 0 ? 1.25 : 0.8;
        zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom * factor));
        centerX = beforeX - (mouseX - screenCenterX) / zoom;
        centerZ = beforeZ - (mouseY - screenCenterY) / zoom;
        return true;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (searchField != null && searchField.isFocused()) {
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                applySearch();
                searchField.setFocused(false);
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                searchField.setFocused(false);
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        if (KeyBindings.OPEN_MAP != null && KeyBindings.OPEN_MAP.matchesKey(keyCode, scanCode)) {
            close();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private void renderTiles(DrawContext context, double screenCenterX, double screenCenterY, int viewHeight) {
        int tilePixels = TileRenderer.TILE_PIXELS;
        double halfWorldW = (this.width / 2.0) / zoom;
        double halfWorldH = (viewHeight / 2.0) / zoom;

        int minTileX = Math.floorDiv((int) Math.floor(centerX - halfWorldW), tilePixels);
        int maxTileX = Math.floorDiv((int) Math.ceil(centerX + halfWorldW), tilePixels);
        int minTileZ = Math.floorDiv((int) Math.floor(centerZ - halfWorldH), tilePixels);
        int maxTileZ = Math.floorDiv((int) Math.ceil(centerZ + halfWorldH), tilePixels);

        boolean surfaceMode = config.rendering.surfaceMode;

        context.getMatrices().push();
        context.getMatrices().translate(screenCenterX, screenCenterY, 0.0);
        context.getMatrices().scale((float) zoom, (float) zoom, 1.0f);
        context.getMatrices().translate(-centerX, -centerZ, 0.0);

        for (int tz = minTileZ; tz <= maxTileZ; tz++) {
            for (int tx = minTileX; tx <= maxTileX; tx++) {
                int worldX = tx * tilePixels;
                int worldZ = tz * tilePixels;
                Identifier tileId = tileCache.getTileTexture(serverId, activeDimension, tx, tz, surfaceMode);
                if (tileId != null) {
                    context.drawTexture(
                            RenderLayer::getGuiTextured,
                            tileId,
                            worldX, worldZ,
                            0.0f, 0.0f,
                            tilePixels, tilePixels,
                            tilePixels, tilePixels
                    );
                } else {
                    context.drawBorder(worldX, worldZ, tilePixels, tilePixels, 0x22334155);
                }
            }
        }
        context.getMatrices().pop();
    }

    private void renderWaypoints(DrawContext context, double screenCenterX, double screenCenterY) {
        List<Waypoint> waypoints = waypointManager.listWaypoints(serverId, activeDimension);
        for (Waypoint wp : waypoints) {
            if (!wp.visible()) {
                continue;
            }
            int sx = (int) Math.round(screenCenterX + (wp.x() + 0.5 - centerX) * zoom);
            int sy = (int) Math.round(screenCenterY + (wp.z() + 0.5 - centerZ) * zoom);
            if (sx < -32 || sx > this.width + 32 || sy < TOP_BAR_HEIGHT - 16 || sy > this.height - BOTTOM_BAR_HEIGHT + 16) {
                continue;
            }
            context.fill(sx - 3, sy - 3, sx + 3, sy + 3, 0xFF000000);
            context.fill(sx - 2, sy - 2, sx + 2, sy + 2, wp.color() | 0xFF000000);
            context.drawTextWithShadow(this.textRenderer, wp.name(), sx + 5, sy - 4, 0xFFFFFFFF);
        }
    }

    private void renderPlayerMarker(DrawContext context, double screenCenterX, double screenCenterY) {
        if (this.client == null || this.client.player == null || this.client.world == null) {
            return;
        }
        String playerDim = MapStorage.normalizeDimensionId(
                this.client.world.getRegistryKey().getValue().toString());
        if (!playerDim.equals(activeDimension)) {
            return;
        }
        int sx = (int) Math.round(screenCenterX + (this.client.player.getX() - centerX) * zoom);
        int sy = (int) Math.round(screenCenterY + (this.client.player.getZ() - centerZ) * zoom);
        context.getMatrices().push();
        context.getMatrices().translate(sx, sy, 20.0f);
        context.getMatrices().multiply(RotationAxis.POSITIVE_Z.rotationDegrees(this.client.player.getYaw() - 180.0f));
        context.fill(-1, -5, 1, -2, 0xFF000000);
        context.fill(-3, -2, 3, 3, 0xFF000000);
        context.fill(0, -4, 1, -2, 0xFFFFFFFF);
        context.fill(-2, -1, 2, 2, 0xFF38BDF8);
        context.getMatrices().pop();
    }

    private void centerOnPlayer() {
        if (this.client != null && this.client.player != null && this.client.world != null) {
            this.centerX = this.client.player.getX();
            this.centerZ = this.client.player.getZ();
            this.activeDimension = MapStorage.normalizeDimensionId(
                    this.client.world.getRegistryKey().getValue().toString());
        }
    }

    private void applySearch() {
        if (searchField == null) {
            return;
        }
        String raw = searchField.getText().trim();
        if (raw.isEmpty()) {
            return;
        }
        String[] parts = raw.replace(',', ' ').trim().split("\\s+");
        if (parts.length < 2) {
            return;
        }
        try {
            double targetX = Double.parseDouble(parts[0]);
            double targetZ = Double.parseDouble(parts[parts.length == 2 ? 1 : 2]);
            centerX = targetX;
            centerZ = targetZ;
        } catch (NumberFormatException ignored) {
            // Leave view unchanged on malformed coordinate input.
        }
    }

    private Text modeLabel() {
        return Text.translatable(config.rendering.surfaceMode
                ? "screen.ottermap.map.surface"
                : "screen.ottermap.map.cave");
    }
}

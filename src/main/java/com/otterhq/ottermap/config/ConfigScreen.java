package com.otterhq.ottermap.config;

import com.otterhq.ottermap.OtterMapClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

/**
 * In-game configuration screen for OtterMap, accessible from the fullscreen map or Mod Menu.
 */
public class ConfigScreen extends Screen {
    private final Screen parent;
    private final OtterMapConfig config;
    private final Runnable onSave;

    public ConfigScreen(Screen parent) {
        this(parent, OtterMapClient.getConfig(), OtterMapClient::applyAndSaveConfig);
    }

    public ConfigScreen(Screen parent, OtterMapConfig config, Runnable onSave) {
        super(Text.translatable("screen.ottermap.config.title"));
        this.parent = parent;
        this.config = config;
        this.onSave = onSave;
    }

    @Override
    protected void init() {
        int btnW = 152;
        int btnH = 20;
        int gapX = 12;
        int gapY = 24;
        int leftX = this.width / 2 - btnW - gapX / 2;
        int rightX = this.width / 2 + gapX / 2;
        int startY = 44;

        // Column 1: Minimap & Rendering
        addDrawableChild(ButtonWidget.builder(labelMinimapEnabled(), btn -> {
            config.minimap.enabled = !config.minimap.enabled;
            btn.setMessage(labelMinimapEnabled());
        }).dimensions(leftX, startY, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelShape(), btn -> {
            config.cycleShape();
            btn.setMessage(labelShape());
        }).dimensions(leftX, startY + gapY, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelPosition(), btn -> {
            config.cyclePosition();
            btn.setMessage(labelPosition());
        }).dimensions(leftX, startY + gapY * 2, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelSize(), btn -> {
            config.cycleSize();
            btn.setMessage(labelSize());
        }).dimensions(leftX, startY + gapY * 3, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelZoom(), btn -> {
            double prev = config.minimap.zoom;
            double next = config.zoomIn();
            if (next == prev) {
                config.minimap.zoom = OtterMapConfig.ZOOM_LEVELS[0];
            }
            btn.setMessage(labelZoom());
        }).dimensions(leftX, startY + gapY * 4, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelRenderMode(), btn -> {
            config.rendering.surfaceMode = !config.rendering.surfaceMode;
            btn.setMessage(labelRenderMode());
        }).dimensions(leftX, startY + gapY * 5, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelHistory(), btn -> {
            config.storage.historyEnabled = !config.storage.historyEnabled;
            btn.setMessage(labelHistory());
        }).dimensions(leftX, startY + gapY * 6, btnW, btnH).build());

        // Column 2: Combat Radar & Sharing
        addDrawableChild(ButtonWidget.builder(labelRadarEnabled(), btn -> {
            config.radar.enabled = !config.radar.enabled;
            btn.setMessage(labelRadarEnabled());
        }).dimensions(rightX, startY, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelRadarRange(), btn -> {
            config.cycleRadarRange();
            btn.setMessage(labelRadarRange());
        }).dimensions(rightX, startY + gapY, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelShowPlayers(), btn -> {
            config.radar.showPlayers = !config.radar.showPlayers;
            btn.setMessage(labelShowPlayers());
        }).dimensions(rightX, startY + gapY * 2, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelShowHostile(), btn -> {
            config.radar.showHostile = !config.radar.showHostile;
            btn.setMessage(labelShowHostile());
        }).dimensions(rightX, startY + gapY * 3, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelShowPassive(), btn -> {
            config.radar.showPassive = !config.radar.showPassive;
            btn.setMessage(labelShowPassive());
        }).dimensions(rightX, startY + gapY * 4, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelShowItems(), btn -> {
            config.radar.showItems = !config.radar.showItems;
            btn.setMessage(labelShowItems());
        }).dimensions(rightX, startY + gapY * 5, btnW, btnH).build());

        addDrawableChild(ButtonWidget.builder(labelAutoAccept(), btn -> {
            config.sharing.autoAccept = !config.sharing.autoAccept;
            btn.setMessage(labelAutoAccept());
        }).dimensions(rightX, startY + gapY * 6, btnW, btnH).build());

        // Save & Done
        int doneY = Math.min(this.height - 32, startY + gapY * 7 + 12);
        addDrawableChild(ButtonWidget.builder(Text.literal("Save & Done"), btn -> {
            if (onSave != null) {
                onSave.run();
            }
            close();
        }).dimensions(this.width / 2 - 100, doneY, 200, 20).build());
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(this.textRenderer, this.title, this.width / 2, 16, 0xFFFFFF);
        context.drawCenteredTextWithShadow(
                this.textRenderer, Text.literal("Minimap & Storage"), this.width / 2 - 82, 32, 0xA0B4C8);
        context.drawCenteredTextWithShadow(
                this.textRenderer, Text.literal("Radar & Sharing"), this.width / 2 + 82, 32, 0xA0B4C8);
    }

    @Override
    public void close() {
        if (this.client != null) {
            this.client.setScreen(this.parent);
        }
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private Text labelMinimapEnabled() {
        return Text.literal("Minimap: " + onOff(config.minimap.enabled));
    }

    private Text labelShape() {
        return Text.literal("Shape: " + config.minimap.shape);
    }

    private Text labelPosition() {
        return Text.literal("Position: " + config.minimap.position);
    }

    private Text labelSize() {
        return Text.literal("Size: " + config.minimap.size + "px");
    }

    private Text labelZoom() {
        return Text.literal("Zoom: " + config.minimap.zoom + "x");
    }

    private Text labelRenderMode() {
        return Text.literal("Mode: " + (config.rendering.surfaceMode ? "Surface" : "Cave"));
    }

    private Text labelHistory() {
        return Text.literal("History: " + onOff(config.storage.historyEnabled));
    }

    private Text labelRadarEnabled() {
        return Text.literal("Radar: " + onOff(config.radar.enabled));
    }

    private Text labelRadarRange() {
        return Text.literal("Range: " + config.radar.range + "m");
    }

    private Text labelShowPlayers() {
        return Text.literal("Players: " + onOff(config.radar.showPlayers));
    }

    private Text labelShowHostile() {
        return Text.literal("Hostile: " + onOff(config.radar.showHostile));
    }

    private Text labelShowPassive() {
        return Text.literal("Passive: " + onOff(config.radar.showPassive));
    }

    private Text labelShowItems() {
        return Text.literal("Items: " + onOff(config.radar.showItems));
    }

    private Text labelAutoAccept() {
        return Text.literal("Auto-Accept Share: " + onOff(config.sharing.autoAccept));
    }

    private static String onOff(boolean enabled) {
        return enabled ? "ON" : "OFF";
    }
}

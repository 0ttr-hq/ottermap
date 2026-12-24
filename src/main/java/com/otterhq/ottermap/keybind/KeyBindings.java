package com.otterhq.ottermap.keybind;

import com.otterhq.ottermap.OtterMapClient;
import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.render.FullscreenMapScreen;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

/**
 * Registers configurable Fabric key bindings and handles toggle/zoom actions on client ticks.
 */
public final class KeyBindings {
    private static final String CATEGORY = "category.ottermap.general";

    public static KeyBinding OPEN_MAP;
    public static KeyBinding TOGGLE_MINIMAP;
    public static KeyBinding ZOOM_IN;
    public static KeyBinding ZOOM_OUT;
    public static KeyBinding TOGGLE_RADAR;

    private KeyBindings() {
    }

    public static void register() {
        OPEN_MAP = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.ottermap.open_map", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_M, CATEGORY));
        TOGGLE_MINIMAP = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.ottermap.toggle_minimap", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_N, CATEGORY));
        ZOOM_IN = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.ottermap.zoom_in", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_Z, CATEGORY));
        ZOOM_OUT = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.ottermap.zoom_out", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_X, CATEGORY));
        TOGGLE_RADAR = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.ottermap.toggle_radar", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, CATEGORY));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            OtterMapConfig config = OtterMapClient.getConfig();
            if (config == null) {
                return;
            }
            while (OPEN_MAP.wasPressed()) {
                if (client.currentScreen instanceof FullscreenMapScreen) {
                    client.setScreen(null);
                } else if (client.currentScreen == null && client.player != null) {
                    client.setScreen(new FullscreenMapScreen());
                }
            }
            while (TOGGLE_MINIMAP.wasPressed()) {
                config.minimap.enabled = !config.minimap.enabled;
                OtterMapClient.applyAndSaveConfig();
                if (client.player != null) {
                    client.player.sendMessage(Text.literal(
                            "§b[OtterMap] §7Minimap " + (config.minimap.enabled ? "§aON" : "§cOFF")), true);
                }
            }
            while (ZOOM_IN.wasPressed()) {
                double z = config.zoomIn();
                OtterMapClient.applyAndSaveConfig();
                if (client.player != null) {
                    client.player.sendMessage(Text.literal("§b[OtterMap] §7Zoom: §f" + z + "x"), true);
                }
            }
            while (ZOOM_OUT.wasPressed()) {
                double z = config.zoomOut();
                OtterMapClient.applyAndSaveConfig();
                if (client.player != null) {
                    client.player.sendMessage(Text.literal("§b[OtterMap] §7Zoom: §f" + z + "x"), true);
                }
            }
            while (TOGGLE_RADAR.wasPressed()) {
                config.radar.enabled = !config.radar.enabled;
                OtterMapClient.applyAndSaveConfig();
                if (client.player != null) {
                    client.player.sendMessage(Text.literal(
                            "§b[OtterMap] §7Radar " + (config.radar.enabled ? "§aON" : "§cOFF")), true);
                }
            }
        });
    }
}

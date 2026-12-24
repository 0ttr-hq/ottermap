package com.otterhq.ottermap.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.otterhq.ottermap.OtterMapClient;
import com.otterhq.ottermap.importer.MapImporter;
import com.otterhq.ottermap.sharing.ExportImport;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;
import com.otterhq.ottermap.waypoint.Waypoint;
import com.otterhq.ottermap.waypoint.WaypointManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.text.Text;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Registers client-side {@code /ottermap} commands for sharing, export/import, clearing, and waypoints.
 */
public final class OtterMapCommands {
    private static final SuggestionProvider<FabricClientCommandSource> IMPORTER_SUGGESTIONS = (context, builder) -> {
        for (String id : OtterMapClient.getImporters().keySet()) {
            builder.suggest(id);
        }
        return builder.buildFuture();
    };

    private OtterMapCommands() {
    }

    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("ottermap")
                        .executes(OtterMapCommands::showHelp)
                        .then(ClientCommandManager.literal("share")
                                .then(ClientCommandManager.argument("player", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String player = StringArgumentType.getString(ctx, "player");
                                            OtterMapClient.getSharingManager().initiateShare(ctx.getSource().getClient(), player);
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("accept")
                                .then(ClientCommandManager.argument("player", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String player = StringArgumentType.getString(ctx, "player");
                                            OtterMapClient.getSharingManager().acceptShare(ctx.getSource().getClient(), player);
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("deny")
                                .then(ClientCommandManager.argument("player", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String player = StringArgumentType.getString(ctx, "player");
                                            OtterMapClient.getSharingManager().denyShare(ctx.getSource().getClient(), player);
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("export")
                                .executes(ctx -> exportMap(ctx, null))
                                .then(ClientCommandManager.argument("region", StringArgumentType.greedyString())
                                        .executes(ctx -> exportMap(ctx, StringArgumentType.getString(ctx, "region").trim()))))
                        .then(ClientCommandManager.literal("import")
                                .then(ClientCommandManager.argument("file", StringArgumentType.greedyString())
                                        .executes(ctx -> importFile(ctx, StringArgumentType.getString(ctx, "file")))))
                        .then(ClientCommandManager.literal("import-from")
                                .then(ClientCommandManager.argument("mod", StringArgumentType.word())
                                        .suggests(IMPORTER_SUGGESTIONS)
                                        .executes(ctx -> importFromMod(ctx, StringArgumentType.getString(ctx, "mod")))))
                        .then(ClientCommandManager.literal("clear")
                                .executes(ctx -> clearDimension(ctx, null))
                                .then(ClientCommandManager.argument("dimension", StringArgumentType.word())
                                        .executes(ctx -> clearDimension(ctx, StringArgumentType.getString(ctx, "dimension")))))
                        .then(ClientCommandManager.literal("waypoint")
                                .then(ClientCommandManager.literal("add")
                                        .then(ClientCommandManager.argument("name", StringArgumentType.word())
                                                .executes(ctx -> addWaypointAtPlayer(ctx, StringArgumentType.getString(ctx, "name")))
                                                .then(ClientCommandManager.argument("x", IntegerArgumentType.integer())
                                                        .then(ClientCommandManager.argument("y", IntegerArgumentType.integer())
                                                                .then(ClientCommandManager.argument("z", IntegerArgumentType.integer())
                                                                        .executes(ctx -> addWaypointAtCoords(
                                                                                ctx,
                                                                                StringArgumentType.getString(ctx, "name"),
                                                                                IntegerArgumentType.getInteger(ctx, "x"),
                                                                                IntegerArgumentType.getInteger(ctx, "y"),
                                                                                IntegerArgumentType.getInteger(ctx, "z")
                                                                        )))))))
                                .then(ClientCommandManager.literal("list")
                                        .executes(OtterMapCommands::listWaypoints))
                                .then(ClientCommandManager.literal("remove")
                                        .then(ClientCommandManager.argument("name", StringArgumentType.word())
                                                .executes(ctx -> removeWaypoint(ctx, StringArgumentType.getString(ctx, "name"))))))
                ));
    }

    private static int showHelp(CommandContext<FabricClientCommandSource> ctx) {
        FabricClientCommandSource src = ctx.getSource();
        src.sendFeedback(Text.literal("§b=== OtterMap Commands ==="));
        src.sendFeedback(Text.literal("§f/ottermap share <player> §7- Request P2P map sync"));
        src.sendFeedback(Text.literal("§f/ottermap accept|deny <player> §7- Respond to share request"));
        src.sendFeedback(Text.literal("§f/ottermap export [region] §7- Export dimension or rx,rz / rx1,rz1:rx2,rz2"));
        src.sendFeedback(Text.literal("§f/ottermap import <file> §7- Import .ottermap-export archive"));
        src.sendFeedback(Text.literal("§f/ottermap import-from <xaeros|journeymap|civmodern|voxelmap>"));
        src.sendFeedback(Text.literal("§f/ottermap clear [dimension] §7- Clear stored map data"));
        src.sendFeedback(Text.literal("§f/ottermap waypoint add <name> [x y z] §7- Add waypoint"));
        src.sendFeedback(Text.literal("§f/ottermap waypoint list | remove <name>"));
        return 1;
    }

    private static int exportMap(CommandContext<FabricClientCommandSource> ctx, String regionArg) {
        FabricClientCommandSource src = ctx.getSource();
        String serverId = OtterMapClient.getCurrentServerId();
        String dimension = activeDimension(src);
        MapStorage storage = OtterMapClient.getStorage();

        String suffix = regionArg == null ? "full" : regionArg.replace(':', '_').replace(',', '.');
        String fileName = serverId + "-" + dimension + "-" + suffix + "-" + System.currentTimeMillis()
                + ExportImport.EXTENSION;
        Path exportFile = OtterMapClient.getGameDir().resolve("ottermap").resolve("exports").resolve(fileName);

        int[] bounds = regionArg == null ? null : parseRegionBounds(regionArg);
        if (regionArg != null && bounds == null) {
            src.sendError(Text.literal("Invalid region syntax. Use rx,rz or minRx,minRz:maxRx,maxRz."));
            return 0;
        }

        CompletableFuture.runAsync(() -> {
            try {
                int count = bounds == null
                        ? ExportImport.exportDimension(storage, serverId, dimension, exportFile)
                        : ExportImport.exportRegions(storage, serverId, dimension,
                                bounds[0], bounds[1], bounds[2], bounds[3], exportFile);
                src.getClient().execute(() -> src.sendFeedback(Text.literal(
                        "§aExported " + count + " chunk(s) to §f" + exportFile.getFileName())));
            } catch (IOException ex) {
                src.getClient().execute(() -> src.sendError(Text.literal("Export failed: " + ex.getMessage())));
            }
        });
        src.sendFeedback(Text.literal("§7Exporting map data in background..."));
        return 1;
    }

    private static int importFile(CommandContext<FabricClientCommandSource> ctx, String fileArg) {
        FabricClientCommandSource src = ctx.getSource();
        String trimmed = fileArg.trim();
        Path path = Path.of(trimmed);
        if (!path.isAbsolute() && !Files.exists(path)) {
            Path exportsCandidate = OtterMapClient.getGameDir().resolve("ottermap").resolve("exports").resolve(trimmed);
            path = Files.exists(exportsCandidate) ? exportsCandidate : OtterMapClient.getGameDir().resolve(trimmed);
        }
        if (!Files.exists(path)) {
            src.sendError(Text.literal("Export file not found: " + path));
            return 0;
        }

        Path finalPath = path;
        String serverId = OtterMapClient.getCurrentServerId();
        MapStorage storage = OtterMapClient.getStorage();
        CompletableFuture.runAsync(() -> {
            try {
                MergeEngine.MergeResult res = ExportImport.importFile(storage, serverId, null, finalPath);
                src.getClient().execute(() -> src.sendFeedback(Text.literal(String.format(
                        Locale.ROOT,
                        "§aImport complete: +%d added, %d updated, %d older skipped, %d failed.",
                        res.added(), res.updated(), res.skippedOlder(), res.failed()))));
            } catch (IOException ex) {
                src.getClient().execute(() -> src.sendError(Text.literal("Import failed: " + ex.getMessage())));
            }
        });
        src.sendFeedback(Text.literal("§7Importing §f" + finalPath.getFileName() + "§7..."));
        return 1;
    }

    private static int importFromMod(CommandContext<FabricClientCommandSource> ctx, String modId) {
        FabricClientCommandSource src = ctx.getSource();
        String key = modId.toLowerCase(Locale.ROOT);
        MapImporter importer = OtterMapClient.getImporters().get(key);
        if (importer == null) {
            src.sendError(Text.literal("Unknown importer: " + modId + ". Choose xaeros, journeymap, civmodern, or voxelmap."));
            return 0;
        }

        Optional<Path> detected = importer.detectDataDirectory(OtterMapClient.getGameDir());
        if (detected.isEmpty()) {
            src.sendError(Text.literal("Could not find " + importer.getDisplayName() + " data directory."));
            return 0;
        }

        String serverId = OtterMapClient.getCurrentServerId();
        String dimension = activeDimension(src);
        src.sendFeedback(Text.literal("§7Starting " + importer.getDisplayName() + " import from §f" + detected.get() + "§7..."));
        importer.importAsync(
                detected.get(),
                OtterMapClient.getStorage(),
                serverId,
                dimension,
                (completed, total, message) -> {
                    if (completed == total || completed == 1 || completed % 25 == 0) {
                        src.getClient().execute(() -> src.sendFeedback(
                                Text.literal("§7[" + importer.getId() + " " + completed + "/" + total + "] " + message)));
                    }
                }
        ).thenAccept(result -> src.getClient().execute(() ->
                src.sendFeedback(Text.literal("§a" + result.summary()))));
        return 1;
    }

    private static int clearDimension(CommandContext<FabricClientCommandSource> ctx, String dimArg) {
        FabricClientCommandSource src = ctx.getSource();
        String serverId = OtterMapClient.getCurrentServerId();
        String dim = dimArg == null ? activeDimension(src) : MapStorage.normalizeDimensionId(dimArg);
        try {
            OtterMapClient.getStorage().clearDimension(serverId, dim);
            OtterMapClient.getTileCache().clear(serverId, dim);
            src.sendFeedback(Text.literal("§aCleared OtterMap data for dimension §f" + dim + "§a."));
            return 1;
        } catch (IOException ex) {
            src.sendError(Text.literal("Failed clearing dimension data: " + ex.getMessage()));
            return 0;
        }
    }

    private static int addWaypointAtPlayer(CommandContext<FabricClientCommandSource> ctx, String name) {
        FabricClientCommandSource src = ctx.getSource();
        return addWaypointAtCoords(
                ctx, name,
                src.getPlayer().getBlockX(),
                src.getPlayer().getBlockY(),
                src.getPlayer().getBlockZ()
        );
    }

    private static int addWaypointAtCoords(CommandContext<FabricClientCommandSource> ctx, String name, int x, int y, int z) {
        FabricClientCommandSource src = ctx.getSource();
        String serverId = OtterMapClient.getCurrentServerId();
        String dim = activeDimension(src);
        Waypoint waypoint = Waypoint.create(name, x, y, z, dim);
        try {
            OtterMapClient.getWaypointManager().addWaypoint(serverId, waypoint);
            src.sendFeedback(Text.literal("§aAdded waypoint §f" + waypoint.name()
                    + "§a at (" + x + ", " + y + ", " + z + ") in " + dim + "."));
            return 1;
        } catch (IOException ex) {
            src.sendError(Text.literal("Failed saving waypoint: " + ex.getMessage()));
            return 0;
        }
    }

    private static int listWaypoints(CommandContext<FabricClientCommandSource> ctx) {
        FabricClientCommandSource src = ctx.getSource();
        String serverId = OtterMapClient.getCurrentServerId();
        String dim = activeDimension(src);
        WaypointManager manager = OtterMapClient.getWaypointManager();
        List<Waypoint> waypoints = manager.listWaypoints(serverId, dim);
        if (waypoints.isEmpty()) {
            src.sendFeedback(Text.literal("§7No waypoints in " + dim + "."));
            return 1;
        }
        src.sendFeedback(Text.literal("§bWaypoints in " + dim + ":"));
        for (Waypoint wp : waypoints) {
            src.sendFeedback(Text.literal("§f- " + wp.name() + " §7(" + wp.x() + ", " + wp.y() + ", " + wp.z() + ")"));
        }
        return 1;
    }

    private static int removeWaypoint(CommandContext<FabricClientCommandSource> ctx, String name) {
        FabricClientCommandSource src = ctx.getSource();
        String serverId = OtterMapClient.getCurrentServerId();
        String dim = activeDimension(src);
        try {
            boolean removed = OtterMapClient.getWaypointManager().removeWaypoint(serverId, dim, name);
            if (removed) {
                src.sendFeedback(Text.literal("§aRemoved waypoint §f" + name + "§a."));
                return 1;
            }
            src.sendError(Text.literal("Waypoint not found: " + name));
            return 0;
        } catch (IOException ex) {
            src.sendError(Text.literal("Failed removing waypoint: " + ex.getMessage()));
            return 0;
        }
    }

    private static String activeDimension(FabricClientCommandSource src) {
        if (src.getWorld() != null) {
            return MapStorage.normalizeDimensionId(src.getWorld().getRegistryKey().getValue().toString());
        }
        return "overworld";
    }

    private static int[] parseRegionBounds(String raw) {
        try {
            if (raw.contains(":")) {
                String[] halves = raw.split(":");
                if (halves.length != 2) {
                    return null;
                }
                int[] a = parsePair(halves[0]);
                int[] b = parsePair(halves[1]);
                if (a == null || b == null) {
                    return null;
                }
                return new int[]{a[0], a[1], b[0], b[1]};
            }
            int[] single = parsePair(raw);
            if (single == null) {
                return null;
            }
            return new int[]{single[0], single[1], single[0], single[1]};
        } catch (Exception ex) {
            return null;
        }
    }

    private static int[] parsePair(String token) {
        String[] parts = token.contains(",") ? token.split(",") : token.split("_");
        if (parts.length != 2) {
            return null;
        }
        return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
    }
}

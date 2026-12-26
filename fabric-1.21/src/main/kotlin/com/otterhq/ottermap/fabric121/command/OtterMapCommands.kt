package com.otterhq.ottermap.fabric121.command

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.suggestion.SuggestionProvider
import com.otterhq.ottermap.core.command.CommandModel
import com.otterhq.ottermap.core.importer.ImportResult
import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.model.Waypoint
import com.otterhq.ottermap.core.sharing.ExportImport
import com.otterhq.ottermap.fabric121.OtterMapClient
import com.otterhq.ottermap.fabric121.render.ConfigScreen
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.network.chat.Component
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import kotlin.io.path.exists
import kotlin.io.path.name

object OtterMapCommands {
    private val importerSuggestions = SuggestionProvider<FabricClientCommandSource> { _, builder ->
        for (id in OtterMapClient.backend.importers.keys) {
            builder.suggest(id)
        }
        builder.buildFuture()
    }

    fun register() {
        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            dispatcher.register(
                ClientCommandManager.literal("stitchmap")
                    .executes { ctx ->
                        CommandModel.helpLines().forEach { ctx.source.sendFeedback(Component.literal(it)) }
                        1
                    }
                    .then(ClientCommandManager.literal("config").executes { ctx ->
                        val client = ctx.source.client
                        client.execute { client.setScreen(ConfigScreen(client.screen)) }
                        1
                    })
                    .then(
                        ClientCommandManager.literal("share")
                            .then(
                                ClientCommandManager.argument("player", StringArgumentType.word()).executes { ctx ->
                                    OtterMapClient.backend.shareController.initiateShare(
                                        StringArgumentType.getString(ctx, "player")
                                    )
                                    1
                                }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("accept")
                            .then(
                                ClientCommandManager.argument("player", StringArgumentType.word()).executes { ctx ->
                                    OtterMapClient.backend.shareController.acceptShare(
                                        StringArgumentType.getString(ctx, "player")
                                    )
                                    1
                                }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("deny")
                            .then(
                                ClientCommandManager.argument("player", StringArgumentType.word()).executes { ctx ->
                                    OtterMapClient.backend.shareController.denyShare(
                                        StringArgumentType.getString(ctx, "player")
                                    )
                                    1
                                }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("export")
                            .executes { ctx -> exportMap(ctx, null) }
                            .then(
                                ClientCommandManager.argument("region", StringArgumentType.greedyString()).executes { ctx ->
                                    exportMap(ctx, StringArgumentType.getString(ctx, "region").trim())
                                }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("import")
                            .then(
                                ClientCommandManager.argument("file", StringArgumentType.greedyString()).executes { ctx ->
                                    importFile(ctx, StringArgumentType.getString(ctx, "file"))
                                }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("import-from")
                            .then(
                                ClientCommandManager.argument("mod", StringArgumentType.word())
                                    .suggests(importerSuggestions)
                                    .executes { ctx -> importFromMod(ctx, StringArgumentType.getString(ctx, "mod")) }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("clear")
                            .executes { ctx -> clearDimension(ctx, null) }
                            .then(
                                ClientCommandManager.argument("dimension", StringArgumentType.word()).executes { ctx ->
                                    clearDimension(ctx, StringArgumentType.getString(ctx, "dimension"))
                                }
                            )
                    )
                    .then(
                        ClientCommandManager.literal("waypoint")
                            .then(
                                ClientCommandManager.literal("add")
                                    .then(
                                        ClientCommandManager.argument("name", StringArgumentType.word())
                                            .executes { ctx ->
                                                val p = ctx.source.player.blockPosition()
                                                addWaypoint(ctx, StringArgumentType.getString(ctx, "name"), p.x, p.y, p.z)
                                            }
                                            .then(
                                                ClientCommandManager.argument("x", IntegerArgumentType.integer())
                                                    .then(
                                                        ClientCommandManager.argument("y", IntegerArgumentType.integer())
                                                            .then(
                                                                ClientCommandManager.argument("z", IntegerArgumentType.integer())
                                                                    .executes { ctx ->
                                                                        addWaypoint(
                                                                            ctx,
                                                                            StringArgumentType.getString(ctx, "name"),
                                                                            IntegerArgumentType.getInteger(ctx, "x"),
                                                                            IntegerArgumentType.getInteger(ctx, "y"),
                                                                            IntegerArgumentType.getInteger(ctx, "z")
                                                                        )
                                                                    }
                                                            )
                                                    )
                                            )
                                    )
                            )
                            .then(ClientCommandManager.literal("list").executes(::listWaypoints))
                            .then(
                                ClientCommandManager.literal("remove")
                                    .then(
                                        ClientCommandManager.argument("name", StringArgumentType.word()).executes { ctx ->
                                            removeWaypoint(ctx, StringArgumentType.getString(ctx, "name"))
                                        }
                                    )
                            )
                    )
            )
        }
    }

    private fun exportMap(ctx: CommandContext<FabricClientCommandSource>, regionArg: String?): Int {
        val src = ctx.source
        val backend = OtterMapClient.backend
        val serverId = OtterMapClient.activeServerId
        val dim = activeDimension(src)
        val bounds = regionArg?.let {
            CommandModel.parseRegionBounds(it) ?: run {
                src.sendError(Component.literal("Invalid region syntax. Use rx,rz or minRx,minRz:maxRx,maxRz."))
                return 0
            }
        }
        val exportFile = CommandModel.resolveExportPath(backend.host.gameDir, serverId, dim, regionArg)
        CompletableFuture.runAsync {
            try {
                val count = if (bounds == null) {
                    ExportImport.exportDimension(backend.storage, serverId, dim, exportFile)
                } else {
                    ExportImport.exportRegions(
                        backend.storage, serverId, dim,
                        bounds.minRx, bounds.minRz, bounds.maxRx, bounds.maxRz, exportFile
                    )
                }
                src.client.execute {
                    src.sendFeedback(Component.literal("§aExported $count chunk(s) to §f${exportFile.name}"))
                }
            } catch (ex: IOException) {
                src.client.execute { src.sendError(Component.literal("Export failed: ${ex.message}")) }
            }
        }
        src.sendFeedback(Component.literal("§7Exporting map data in background..."))
        return 1
    }

    private fun importFile(ctx: CommandContext<FabricClientCommandSource>, fileArg: String): Int {
        val src = ctx.source
        val backend = OtterMapClient.backend
        val path = CommandModel.resolveImportPath(backend.host.gameDir, fileArg)
        if (!path.exists()) {
            src.sendError(Component.literal("Export file not found: $path"))
            return 0
        }
        val serverId = OtterMapClient.activeServerId
        CompletableFuture.runAsync {
            try {
                val res = ExportImport.importFile(backend.storage, serverId, null, path)
                src.client.execute {
                    src.sendFeedback(
                        Component.literal(
                            "§aImport complete: +${res.added} added, ${res.updated} updated, " +
                                "${res.skippedOlder} older skipped, ${res.failed} failed."
                        )
                    )
                }
            } catch (ex: IOException) {
                src.client.execute { src.sendError(Component.literal("Import failed: ${ex.message}")) }
            }
        }
        src.sendFeedback(Component.literal("§7Importing §f${path.name}§7..."))
        return 1
    }

    private fun importFromMod(ctx: CommandContext<FabricClientCommandSource>, modId: String): Int {
        val src = ctx.source
        val backend = OtterMapClient.backend
        val importer = backend.importers[modId.lowercase(Locale.ROOT)] ?: run {
            src.sendError(
                Component.literal("Unknown importer: $modId. Choose xaeros, journeymap, civmodern, or voxelmap.")
            )
            return 0
        }
        val detected = importer.detectDataDirectory(backend.host.gameDir) ?: run {
            src.sendError(Component.literal("Could not find ${importer.displayName} data directory."))
            return 0
        }
        val serverId = OtterMapClient.activeServerId
        val dim = activeDimension(src)
        src.sendFeedback(Component.literal("§7Starting ${importer.displayName} import from §f$detected§7..."))
        importer.importAsync(detected, backend.storage, serverId, dim) { completed, total, message ->
            if (completed == total || completed == 1 || completed % 25 == 0) {
                src.client.execute {
                    src.sendFeedback(Component.literal("§7[${importer.id} $completed/$total] $message"))
                }
            }
        }.thenAccept { result ->
            src.client.execute {
                when (result) {
                    is ImportResult.Success -> src.sendFeedback(Component.literal("§a${result.summary}"))
                    is ImportResult.Unsupported -> src.sendError(Component.literal(result.summary))
                    is ImportResult.Failure -> src.sendError(Component.literal(result.summary))
                    null -> src.sendError(Component.literal("Import returned no result."))
                }
            }
        }
        return 1
    }

    private fun clearDimension(ctx: CommandContext<FabricClientCommandSource>, dimArg: String?): Int {
        val src = ctx.source
        val serverId = OtterMapClient.activeServerId
        val dim = if (dimArg == null) activeDimension(src) else DimensionId.normalize(dimArg)
        return try {
            OtterMapClient.backend.storage.clearDimension(serverId, dim)
            OtterMapClient.backend.tileCache.clear(serverId, dim)
            src.sendFeedback(Component.literal("§aCleared Stitchmap data for dimension §f${dim.value}§a."))
            1
        } catch (ex: IOException) {
            src.sendError(Component.literal("Failed clearing dimension data: ${ex.message}"))
            0
        }
    }

    private fun addWaypoint(ctx: CommandContext<FabricClientCommandSource>, name: String, x: Int, y: Int, z: Int): Int {
        val src = ctx.source
        val serverId = OtterMapClient.activeServerId
        val dim = activeDimension(src)
        val waypoint = Waypoint.create(name, x, y, z, dim)
        return try {
            OtterMapClient.backend.waypointManager.addWaypoint(serverId, waypoint)
            src.sendFeedback(
                Component.literal("§aAdded waypoint §f${waypoint.name}§a at ($x, $y, $z) in ${dim.value}.")
            )
            1
        } catch (ex: IOException) {
            src.sendError(Component.literal("Failed saving waypoint: ${ex.message}"))
            0
        }
    }

    private fun listWaypoints(ctx: CommandContext<FabricClientCommandSource>): Int {
        val src = ctx.source
        val dim = activeDimension(src)
        val waypoints = OtterMapClient.backend.waypointManager.listWaypoints(OtterMapClient.activeServerId, dim)
        if (waypoints.isEmpty()) {
            src.sendFeedback(Component.literal("§7No waypoints in ${dim.value}."))
            return 1
        }
        src.sendFeedback(Component.literal("§bWaypoints in ${dim.value}:"))
        for (wp in waypoints) {
            src.sendFeedback(Component.literal("§f- ${wp.name} §7(${wp.x}, ${wp.y}, ${wp.z})"))
        }
        return 1
    }

    private fun removeWaypoint(ctx: CommandContext<FabricClientCommandSource>, name: String): Int {
        val src = ctx.source
        val dim = activeDimension(src)
        return try {
            val removed = OtterMapClient.backend.waypointManager.removeWaypoint(OtterMapClient.activeServerId, dim, name)
            if (removed) {
                src.sendFeedback(Component.literal("§aRemoved waypoint §f$name§a."))
                1
            } else {
                src.sendError(Component.literal("Waypoint not found: $name"))
                0
            }
        } catch (ex: IOException) {
            src.sendError(Component.literal("Failed removing waypoint: ${ex.message}"))
            0
        }
    }

    private fun activeDimension(src: FabricClientCommandSource): DimensionId =
        DimensionId.normalize(src.world.dimension().location().toString())
}

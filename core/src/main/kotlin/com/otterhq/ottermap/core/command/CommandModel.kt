package com.otterhq.ottermap.core.command

import com.otterhq.ottermap.core.model.DimensionId
import com.otterhq.ottermap.core.sharing.ExportImport
import java.nio.file.Path
import kotlin.io.path.exists

data class RegionBox(val minRx: Int, val minRz: Int, val maxRx: Int, val maxRz: Int)

object CommandModel {
    fun helpLines(): List<String> = listOf(
        "§b=== Stitchmap Commands ===",
        "§f/stitchmap config §7- Open Stitchmap configuration screen",
        "§f/stitchmap share <player> §7- Request P2P map sync",
        "§f/stitchmap accept|deny <player> §7- Respond to share request",
        "§f/stitchmap export [region] §7- Export dimension or rx,rz / rx1,rz1:rx2,rz2",
        "§f/stitchmap import <file> §7- Import .stitchmap-export archive",
        "§f/stitchmap import-from <xaeros|journeymap|civmodern|voxelmap>",
        "§f/stitchmap clear [dimension] §7- Clear stored map data",
        "§f/stitchmap waypoint add <name> [x y z] §7- Add waypoint",
        "§f/stitchmap waypoint list | remove <name>"
    )

    fun parseRegionBounds(raw: String): RegionBox? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (':' in trimmed) {
            val halves = trimmed.split(':')
            if (halves.size != 2) return null
            val a = parsePair(halves[0]) ?: return null
            val b = parsePair(halves[1]) ?: return null
            RegionBox(a.first, a.second, b.first, b.second)
        } else {
            val single = parsePair(trimmed) ?: return null
            RegionBox(single.first, single.second, single.first, single.second)
        }
    }

    fun resolveExportPath(
        gameDir: Path,
        serverId: String,
        dimension: DimensionId,
        regionArg: String?,
        timestampMs: Long = System.currentTimeMillis()
    ): Path {
        val suffix = regionArg?.trim()?.replace(':', '_')?.replace(',', '.') ?: "full"
        val fileName = "$serverId-${dimension.value}-$suffix-$timestampMs${ExportImport.EXTENSION}"
        return gameDir.resolve("stitchmap").resolve("exports").resolve(fileName)
    }

    fun resolveImportPath(gameDir: Path, fileArg: String): Path {
        val trimmed = fileArg.trim()
        val direct = Path.of(trimmed)
        if (direct.isAbsolute || direct.exists()) return direct
        val exportsCandidate = gameDir.resolve("stitchmap").resolve("exports").resolve(trimmed)
        return if (exportsCandidate.exists()) exportsCandidate else gameDir.resolve(trimmed)
    }

    private fun parsePair(token: String): Pair<Int, Int>? {
        val parts = if (',' in token) token.split(',') else token.split('_')
        if (parts.size != 2) return null
        val x = parts[0].trim().toIntOrNull() ?: return null
        val z = parts[1].trim().toIntOrNull() ?: return null
        return x to z
    }
}

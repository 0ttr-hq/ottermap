# OtterMap

Lightweight, mergeable Minecraft map mod for Fabric 1.21.4 with a CivModern-style combat radar, delta chunk history, multi-mod importers, and peer-to-peer map sharing.

## Features

- **Mergeable binary storage (`OMAP` v1)**: 32x32-chunk region files with LZ4-compressed snapshots, per-chunk timestamps, block palettes, heightmaps, 4x4 biome grids, block light levels, and CRC32 integrity verification.
- **Automatic chunk history (`OHST` v1)**: Chained LZ4 backward delta snapshots in `history/` with configurable per-chunk count and max age retention plus automatic pruning.
- **Asynchronous chunk capture**: Hooks Fabric chunk load/unload events, throttles per-chunk recaptures, handles open-sky and ceiling dimensions (including the Nether), and persists off the render thread.
- **Minimap HUD**: Circular or square shape, configurable corner position and size, biome-accurate colors, 0.5x–4x zoom, north indicator, player heading arrow, waypoint markers, and coordinates display.
- **Fullscreen interactive map**: Drag to pan, scroll to zoom toward the cursor, switch between Overworld/Nether/End tabs, toggle surface/cave mode, jump to coordinates, and view waypoints.
- **Combat radar**: CivModern-style entity overlay with color coding (red hostile, green passive, cyan players, yellow items, white misc), armored player highlight rings, player name labels, optional health bars, smooth interpolation, and out-of-range edge indicators.
- **Waypoints**: Per-server, per-dimension waypoints persisted as JSON and rendered on both minimap and fullscreen map.
- **Map mod importers**: Async import framework with progress reporting for Xaero's World Map, JourneyMap, CivModern, and VoxelMap.
- **Peer-to-peer sharing**: Direct in-game sync over Fabric custom payload packets with manifest diffing, LZ4 compression, and rate limiting, plus offline `.ottermap-export` full or partial-region archives.
- **Configuration screen**: JSON configuration at `config/ottermap.json` with an in-game screen and optional Mod Menu integration.

## Installation

1. Install **Minecraft 1.21.4** with **Fabric Loader 0.16.x** or newer.
2. Install **Fabric API** for Minecraft 1.21.4.
3. Optional: install **Mod Menu 13.x** to open OtterMap's config screen from the mods list.
4. Drop the built `ottermap-*.jar` into your `.minecraft/mods/` folder and launch the game.

## Key Bindings

All bindings are configurable in **Options → Controls → Key Binds → OtterMap**:

| Key | Action |
| --- | --- |
| `M` | Toggle fullscreen map |
| `N` | Toggle minimap visibility |
| `Z` | Zoom minimap in |
| `X` | Zoom minimap out |
| `R` | Toggle combat radar |

## Commands

| Command | Description |
| --- | --- |
| `/ottermap` | Show command help |
| `/ottermap share <player>` | Request direct P2P map sync with an online player |
| `/ottermap accept <player>` | Accept an incoming share request |
| `/ottermap deny <player>` | Deny an incoming share request |
| `/ottermap export` | Export the current dimension to `.ottermap-export` |
| `/ottermap export <region>` | Export a region (`rx,rz`) or box (`minRx,minRz:maxRx,maxRz`) |
| `/ottermap import <file>` | Import and merge an `.ottermap-export` file |
| `/ottermap import-from <mod>` | Import from `xaeros`, `journeymap`, `civmodern`, or `voxelmap` |
| `/ottermap clear [dimension]` | Clear stored map data for the active or specified dimension |
| `/ottermap waypoint add <name> [x y z]` | Add a waypoint at your position or given coordinates |
| `/ottermap waypoint list` | List waypoints in the current dimension |
| `/ottermap waypoint remove <name>` | Remove a waypoint by name |

## Configuration

OtterMap writes `config/ottermap.json` on first run:

```json
{
  "minimap": {
    "enabled": true,
    "size": 128,
    "shape": "circle",
    "position": "top-right",
    "zoom": 1.0
  },
  "radar": {
    "enabled": true,
    "range": 64,
    "showPlayers": true,
    "showHostile": true,
    "showPassive": false,
    "showItems": false,
    "showMisc": false,
    "showHealthBars": true,
    "highlightArmoredPlayers": true
  },
  "capture": {
    "interval": 1000,
    "backgroundThread": true
  },
  "storage": {
    "historyEnabled": true,
    "maxHistoryPerChunk": 10,
    "maxHistoryAgeDays": 30
  },
  "sharing": {
    "autoAccept": false,
    "maxTransferRate": 1048576
  },
  "rendering": {
    "tileCacheSize": 512,
    "surfaceMode": true
  }
}
```

### Storage Layout

```text
ottermap/
  <server-id>/
    waypoints.json
    <dimension>/
      metadata.json
      regions/
        r.<rx>.<rz>.ottermap
      history/
        h.<rx>.<rz>.ottermap-hist
  exports/
    <server>-<dimension>-<scope>-<timestamp>.ottermap-export
```

Merge conflicts are resolved per chunk using **most recent capture wins**: incoming chunks replace stored chunks only when their timestamp is strictly newer.

## Importing from Other Map Mods

Run `/ottermap import-from <mod>` while connected to the target server/world:

- **`xaeros`**: Scans `.minecraft/XaeroWorldMap/` for `<rx>_<rz>.zip` region archives and extracts recognized tile image data using file modification timestamps.
- **`journeymap`**: Scans `.minecraft/journeymap/data/` for `<rx>,<rz>.png` tiles and optional sibling JSON metadata files.
- **`civmodern`**: Detects `.minecraft/civmodern/` or `.minecraft/config/civmodern/` and reports discovered files (decoder stub ready for extension).
- **`voxelmap`**: Detects `.minecraft/voxelmap/cache/` and scans `<rx>,<rz>.zip` archives (binary decoder stub ready for extension).

All imports run asynchronously with progress updates in chat and merge through the standard timestamp-based merge engine.

## Sharing Map Data

### Direct P2P Sync (same server with OtterMap installed)

1. Run `/ottermap share <player>` to request a sync for the active dimension.
2. The recipient accepts with `/ottermap accept <player>` (or automatically if `sharing.autoAccept` is `true`).
3. Both peers exchange LZ4-compressed chunk manifests (`position + timestamp`).
4. Only chunks where the sender holds strictly newer data are streamed in LZ4-compressed batches, rate-limited by `sharing.maxTransferRate` (bytes/sec).
5. Received chunks merge using the newest-timestamp-wins rule and update `lastSyncTimestamps` in `metadata.json`.

### Out-of-Band Export / Import

- Export an entire dimension: `/ottermap export`
- Export one region: `/ottermap export 0,0`
- Export a region rectangle: `/ottermap export -1,-1:1,1`
- Share the generated `.ottermap-export` file from `ottermap/exports/` and import it with `/ottermap import <file>`.

## Building from Source

Requirements: **Java 21** and **Gradle 8.11+**.

If `gradle/wrapper/gradle-wrapper.jar` is not yet present in your checkout, generate it once with Gradle installed:

```bash
gradle wrapper --gradle-version 8.11.1
```

Then build and run the unit test suite:

```bash
./gradlew test build
```

Compiled jars are written to `build/libs/`.

## Author

0ttr — [https://github.com/0ttr-hq/ottermap](https://github.com/0ttr-hq/ottermap)

## License

MIT — see [LICENSE](LICENSE).

![Stitchmap](docs/brand/banner.png)

# Stitchmap

One map from many. Minimap and world map that merges: share, import, and keep history for every chunk.

Written in idiomatic Kotlin for **Minecraft 26.4** and **Minecraft 1.21.4** (Fabric). Ships two slim mod jars (< 600 KB each) with zero mixins and zero bundled native JNI libraries.

## Architecture

Multi-module Gradle 9.9.3 build (Kotlin 2.5.0, Fabric Loom 1.19.7, Fabric Loader 0.20.1, Fabric Language Kotlin 1.14.4+kotlin.2.5.0):

- **`core/`** — Pure Kotlin (JVM 21), zero `net.minecraft` / `net.fabricmc` imports:
  - Value-class models (`ChunkCoord`, `RegionCoord`, `Argb`, `DimensionId`), `ChunkSnapshot`, `Waypoint`
  - Pure Kotlin LZ4 codec, `OMAP` v1 region files, `OHST` v1 backward delta history, newest-timestamp-wins `MergeEngine`, LRU `MapStorage`
  - `OtterMapConfig` + `ConfigStore` (`kotlinx.serialization.json`), `WaypointManager`
  - Async `TileRenderer`, concurrency-safe `TileCache`, `RadarModel`, `StitchmapPalette`, `MinimapPresenter`, `FullscreenMapPresenter`, sealed `DrawCmd`
  - `ExportImport` (`OMEX` v1), sealed `ShareMessage`, `ShareCodec`, `Fragmenter`, `ShareSessionController`
  - Sealed `MapImporter` & `ImportResult` for Xaero's, JourneyMap, VoxelMap, and slim CivModern (checks optional runtime `sqlite-jdbc` + `zstd-jni`)
  - `CommandModel`, `PlatformHost`, `RenderBridge`, `MapBackend`
- **`fabric-26/`** — Thin MC 26.4 adapter (Java 25, unobfuscated `net.fabricmc.fabric-loom`) producing `stitchmap-0.2.0+mc26.4.jar`, plus Fabric Client GameTest (`gametest` source set).
- **`fabric-1.21/`** — Thin MC 1.21.4 adapter (Java 21, `net.fabricmc.fabric-loom-remap`, official Mojang mappings) producing `stitchmap-0.2.0+mc1.21.4.jar`.

## Features

- **Mergeable binary storage (`OMAP` v1)**: 32x32-chunk region files with LZ4-compressed snapshots, per-chunk timestamps, block palettes, heightmaps, 4x4 biome grids, block light levels, and CRC32 integrity verification.
- **Automatic chunk history (`OHST` v1)**: Chained LZ4 backward delta snapshots in `history/` with configurable per-chunk count and max age retention plus automatic pruning.
- **Asynchronous chunk capture**: Hooks Fabric chunk load/unload events, throttles per-chunk recaptures, handles open-sky and ceiling dimensions (including the Nether), and persists off the render thread.
- **Minimap HUD**: Circular or square shape, configurable corner position and size, biome-accurate colors, 0.5x–4x zoom, north indicator, player heading arrow, waypoint markers, and coordinates display.
- **Fullscreen interactive map**: Drag to pan, scroll to zoom toward the cursor, switch between Overworld/Nether/End tabs, toggle surface/cave mode, jump to coordinates, view waypoints, and open configuration.
- **Entity radar**: CivModern-style entity overlay with color coding (red hostile, green passive, cyan players, yellow items, white misc), armored player highlight rings, player name labels, optional health bars, smooth interpolation, and rim edge indicators.
- **Waypoints**: Per-server, per-dimension waypoints persisted as JSON and rendered on both minimap and fullscreen map.
- **Map mod importers**: Async importers for Xaero's World Map, JourneyMap, VoxelMap, and CivModern (returns a clear unsupported status if optional `sqlite-jdbc` / `zstd-jni` libraries are not on the runtime classpath).
- **Peer-to-peer sharing**: Direct in-game sync over Fabric custom payload packets with manifest diffing, LZ4 compression, and rate limiting, plus offline `.stitchmap-export` full or partial-region archives.
- **Configuration screen**: JSON configuration at `config/stitchmap.json`, accessible from the fullscreen map's **Config** button or `/stitchmap config`.

## Installation

1. Install **Fabric Loader 0.20.1+** and **Fabric Language Kotlin 1.14.4+kotlin.2.5.0+**.
2. Install the matching **Fabric API** (`0.169.4+26.4` for MC 26.4, or `0.119.2+1.21.4` for MC 1.21.4).
3. Drop the matching jar into `.minecraft/mods/`:
   - Minecraft 26.4 (Java 25): `stitchmap-0.2.0+mc26.4.jar`
   - Minecraft 1.21.4 (Java 21): `stitchmap-0.2.0+mc1.21.4.jar`

## Key Bindings

All bindings are configurable in **Options → Controls → Key Binds → Stitchmap** (zero overlap with `keylook` defaults `H, J, K, L, C, LeftCtrl, U, I`):

| Key | Action |
| --- | --- |
| `M` | Toggle fullscreen map |
| `N` | Toggle minimap visibility |
| `Z` | Zoom minimap in |
| `X` | Zoom minimap out |
| `R` | Toggle entity radar |

## Commands

| Command | Description |
| --- | --- |
| `/stitchmap` | Show command help |
| `/stitchmap config` | Open the Stitchmap configuration screen |
| `/stitchmap share <player>` | Request direct P2P map sync with an online player |
| `/stitchmap accept <player>` | Accept an incoming share request |
| `/stitchmap deny <player>` | Deny an incoming share request |
| `/stitchmap export` | Export the current dimension to `.stitchmap-export` |
| `/stitchmap export <region>` | Export a region (`rx,rz`) or box (`minRx,minRz:maxRx,maxRz`) |
| `/stitchmap import <file>` | Import and merge an `.stitchmap-export` file |
| `/stitchmap import-from <mod>` | Import from `xaeros`, `journeymap`, `civmodern`, or `voxelmap` |
| `/stitchmap clear [dimension]` | Clear stored map data for the active or specified dimension |
| `/stitchmap waypoint add <name> [x y z]` | Add a waypoint at your position or given coordinates |
| `/stitchmap waypoint list` | List waypoints in the current dimension |
| `/stitchmap waypoint remove <name>` | Remove a waypoint by name |

## Configuration

Stitchmap writes `config/stitchmap.json` on first run:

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
stitchmap/
  <server-id>/
    waypoints.json
    <dimension>/
      metadata.json
      regions/
        r.<rx>.<rz>.stitchmap
      history/
        h.<rx>.<rz>.stitchmap-hist
  exports/
    <server>-<dimension>-<scope>-<timestamp>.stitchmap-export
```

## Importing from Other Map Mods

Run `/stitchmap import-from <mod>` while connected to the target server/world:

- **`xaeros`**: Scans `.minecraft/XaeroWorldMap/` for `<rx>_<rz>.zip` archives and decodes `region.xaero` binary data (with PNG fallback).
- **`journeymap`**: Scans `.minecraft/journeymap/data/` (`mp`/`sp`, preferring the `day` layer) for `<rx>,<rz>.png` tiles and optional sibling JSON biome metadata.
- **`voxelmap`**: Scans `.minecraft/voxelmap/cache/` for `<rx>,<rz>.zip` archives and decodes the 17-byte binary column format.
- **`civmodern`**: Detects `.minecraft/civmodern/` or `.minecraft/config/civmodern/`. Because Stitchmap ships slim jars without `sqlite-jdbc` or `zstd-jni` natives, CivModern import runs when those libraries are supplied on the runtime classpath and otherwise returns a clear unsupported message.

## Building & Testing

Requirements: **JDK 25** (to run Gradle 9.9.3 and build `:fabric-26`) and **JDK 21** (toolchain for `:core` and `:fabric-1.21`).

```bash
./gradlew :core:test :fabric-26:build :fabric-26:compileGametestKotlin :fabric-1.21:build
```

Outputs:
- `fabric-26/build/libs/stitchmap-0.2.0+mc26.4.jar`
- `fabric-1.21/build/libs/stitchmap-0.2.0+mc1.21.4.jar`

Optional Fabric Client GameTest for MC 26.4 (requires a graphical display or `xvfb-run`; pass `-PkeylookJar=/path/to/keylook.jar` to verify zero keybinding conflicts with `keylook`):

```bash
xvfb-run ./gradlew :fabric-26:runClientGameTest
```

## Author

0ttr — [https://github.com/0ttr-hq/ottermap](https://github.com/0ttr-hq/ottermap)

## License

MIT — see [LICENSE](LICENSE).

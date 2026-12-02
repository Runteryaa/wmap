# WorldMap

A vanilla-friendly world map for Minecraft with waypoints, shared waypoints and
layered (Nether/cave) views. Built for Fabric.

- **Modrinth:** https://modrinth.com/mod/wmap
- **Source:** https://github.com/Runteryaa/wmap
- **License:** CC0-1.0

## Features

- **Server-shared map data.** The server stores explored chunks, so a map keeps
  growing and other players see what has already been explored. Colors are
  resolved on the client with vanilla block and biome tint sources.
- **Layered dimensions.** Nether and cave dimensions map in 16-block slices
  with a layer selector, including per-dimension ceilings for dimensions with a
  bedrock roof. See [docs/layered-dimension-compatibility.md](docs/layered-dimension-compatibility.md).
- **Waypoints.** Local and shared waypoints with icons, colors, categories and
  notes. Private waypoints stay on your client; shared waypoints are stored on
  the server and can be edited by anyone on it.
- **Player markers.** Other players are drawn on the map using the same colors
  as the vanilla locator bar.
- **Exploration statistics.** Per-player explored area and chunk counts.
- **Hotwire support.** The mod can be turned off and on at runtime without
  restarting the game. See [docs/hotwire-compatibility.md](docs/hotwire-compatibility.md).

## Requirements

| Dependency | Version |
|---|---|
| Minecraft | 26.1.2 up to 26.3 |
| Fabric Loader | 0.16.0 or newer |
| Fabric API | any version for the matching Minecraft release |
| Java | 25 or newer |

Minecraft **26.3 is the primary development target**; 26.1.2 and 26.2 are still
built and published for as long as the code keeps compiling for them.

[Mod Menu](https://modrinth.com/mod/modmenu) is optional and only used to expose
the settings screen. The mod can also be reloaded live with Hotwire, but Hotwire
is not a declared dependency: it is neither required nor suggested by the mod.

## Installation

1. Install Fabric Loader for your Minecraft version.
2. Put Fabric API and the matching `worldmap-<version>-mc<minecraft>.jar` in
   your `mods` folder.
3. The map works in singleplayer and on multiplayer servers that have the mod
   installed. Without the server side the mod still runs, but map data is only
   local.

## Building

The project uses Gradle with the Fabric Loom plugin and Java 25.

```bash
# Default target (currently Minecraft 26.3)
./gradlew build

# Build for a specific supported version
./gradlew build \
  -Pminecraft_version=26.1.2 \
  -Pfabric_api_version=0.151.0+26.1.2 \
  -Ploom_version=1.16.3 \
  -Pmodmenu_version=18.0.1
```

Output jars are written to `build/libs/`. The release workflow renames them to
`worldmap-<mod_version>-mc<minecraft_version>.jar`.

Version numbers live in `gradle.properties` (`mod_version` and the default
dependency versions). Releases are produced by
`.github/workflows/release.yml` for every push to `main`, building one jar per
supported Minecraft version. Published releases are mirrored to Modrinth by
`.github/workflows/modrinth-publish.yml`, and
`.github/workflows/server-smoke-test.yml` starts a real dedicated server to make
sure the mod still loads without a client.

## Configuration

Client settings live in `config/worldmap.json` and in the map's settings screen.
Besides the map filters and markers, `lowMemoryMode` lowers the client cache
limits (region textures and the chunk color cache) for machines with little
memory. Evicted tiles are read back from the local map files as you pan.

Map data sent over the network is run length encoded, and live chunk updates are
only broadcast to players within 2048 blocks; everything else is loaded from the
server's saved map data when a player joins.

Servers read their own settings from the same `config/worldmap.json` as the
client: whether map data and waypoints are shared, who may edit shared
waypoints, and how much is sent on join. Any of those can be overridden per
dimension, modded dimensions included. `/wmap status`, `/wmap stats` and
`/wmap reload` are available to operators.
See [docs/server-configuration.md](docs/server-configuration.md).

## Documentation

- [docs/README.md](docs/README.md) — documentation index
- [docs/hotwire-compatibility.md](docs/hotwire-compatibility.md) — live reload support
- [docs/layered-dimension-compatibility.md](docs/layered-dimension-compatibility.md) — adding a modded layered dimension
- [docs/server-configuration.md](docs/server-configuration.md) — server settings, per-dimension overrides and `/wmap` commands
- [CHANGELOG.md](CHANGELOG.md) — release history

## Contributing

- Build and test locally with Java 25 before pushing.
- Changelogs and commit messages are written in English.
- Increment the patch version in `gradle.properties` for every user-visible
  change; the release workflow takes the tag from it.

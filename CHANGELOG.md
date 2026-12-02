# Changelog

All notable changes to WorldMap. Versions follow `mod_version` in
`gradle.properties`; each release is published as one jar per supported
Minecraft version.

## 1.5.0

### Server configuration
- Servers now read their settings from the existing `config/worldmap.json`. They
  are server-wide (one policy for every world), every key is optional, and a
  server without the keys behaves exactly like earlier versions. Client settings
  in the same file are preserved.
- `shareMap` and `shareWaypoints` can be switched off, `waypointEditPolicy`
  chooses between `ANYONE`, `CREATOR_ONLY` and `OPERATORS_ONLY`, and the join
  sync radius, live update distance, per-player rate limits and the maximum
  number of shared waypoints are configurable.
- Every map and waypoint setting can be overridden per dimension under
  `dimensions`, keyed by dimension id, so dimensions added by other mods work
  too. A layered map key such as `minecraft:the_nether#worldmap:nether_cave_y_40_v1`
  is treated as its game dimension.
- Out-of-range numbers are clamped and wrong types fall back to the defaults
  with a warning, so a typo cannot silently disable a limit.

### Security
- Color reports are only accepted for chunks the reporting player can currently
  see. The server cannot compute biome tints itself, so before this check a
  modified client could paint arbitrary chunks onto every other player's map.
- Shared waypoint edits are authorized on the server for every packet, not only
  in the map screen.
- The client now receives the server policy on join and after `/wmap reload`, so
  Edit/Remove are hidden on waypoints the player may not change and the Public
  toggle disappears when sharing is off.
- Live map updates now also reach layered dimensions. The old check compared the
  player's game dimension with the storage key, which never matched a cave layer.

### Added
- `/wmap status`, `/wmap stats` and `/wmap reload`, available to operators and
  the console.
- `ServerPolicyPayload` (`worldmap:server_policy`) to carry the resolved policy
  to the client.

### Tests
- Nine tests for the server config: defaults, per-dimension inheritance, modded
  and storage dimension keys, clamping, rejected types and policies.
- Four tests for the per-player rate limiter (limit, window reset, separate
  players, zero meaning reject everything).
- Three tests for the waypoint edit policies, including old waypoints without a
  recorded creator.
- A round trip test for the new policy payload.

## 1.4.20-beta

### CI
- Releases now also publish to Modrinth automatically. The release job creates
  the GitHub release with `GITHUB_TOKEN`, and events caused by that token do not
  start other workflows, so `release: published` never fired the Modrinth job.
  The release job now dispatches `modrinth-publish.yml` explicitly with the
  version from `gradle.properties` (a workflow dispatch is one of the event
  types that still creates a run).
- The manual dispatch path remains available for re-publishing an existing
  release.

## 1.4.19-beta

### CI
- The dedicated server smoke test retries a server start that fails while Maven
  Central answers 429 for the buildscript dependencies, which made the check
  fail even though the mod itself was fine. The check still fails if three
  attempts cannot start the server or the mod does not load.

## 1.4.18-beta

### Performance
- Joining a world is much faster, both on servers and in single player. The
  client used to read and decode every saved region of the archive, and every
  payload created a full 512x512 region texture, even for areas nowhere near the
  player or the screen. On join it now only marks the archive as available,
  reads the regions around the player (a 32 chunk radius) and lets the map
  screen read the rest on demand.
- Chunk colors are extracted on a per-tick time budget (3 ms) instead of a fixed
  two chunks per tick. A full view distance used to take minutes to map; it now
  follows the world as it loads without starving the render thread.
- Neighbour re-extraction no longer multiplies the join work. A chunk is only
  re-extracted for a newly arrived neighbour once its own colors exist, which
  used to queue every chunk up to nine times while a world streamed in.
- The client no longer re-uploads every loaded chunk to the server on join. A
  chunk is reported when its colors changed or when the server does not know
  this player was there yet.
- Region textures are only painted when they exist. Bulk restores and server
  syncs used to allocate a 512x512 texture and a GPU copy per touched region.
- The server only pushes explored chunks within 512 chunks of the player on
  join instead of its whole archive.

### Added
- The map screen now requests regions it is missing from the server
  (`worldmap:region_request`), so panning across a server map fills in as it
  scrolls while the join stays cheap. Requests are rate limited per player and
  bounded in size.
- Parsed `explorers.dat` files are cached per dimension until the file changes,
  so reading a region on demand no longer re-reads the whole file.
- `MapStorage.getRegionChunkPositions` and its tests.

## 1.4.17-beta

### Performance
- The client no longer keeps the entire shared map in memory. Chunk colors are a
  bounded LRU cache (32768 chunks) over the copies already saved on disk; when a
  region is rebuilt and a chunk is missing, the whole region is read back in the
  background and applied on the client thread within the existing per-tick
  budget.
- Switching the map layer no longer builds a texture for every chunk the client
  has ever seen. Only the textures are dropped, and the next frame rebuilds just
  the viewport.
- Waypoint lookups are cached until the waypoint lists or the active world
  change. The map screen and the tick handler call this several times per frame,
  and each call used to copy and filter the whole list.
- Waypoint labels above the world update every 10 ticks instead of every tick,
  and their text components are cached by name.
- Map colors are run length encoded on the wire. A typical chunk is a handful of
  colors instead of 256 raw ints, with a lossless raw fallback for noisy
  terrain. This covers both the server update and the client color report.
- Live chunk updates are only sent to players within 128 chunks (2048 blocks) in
  the same dimension. Everything else is already on disk and arrives on join.

### Added
- `lowMemoryMode` setting (also a toggle in the map settings screen). It lowers
  the region texture and chunk cache limits, trading a little disk re-reading
  for a much smaller footprint.
- `explorers.dat` compaction: the append-only file is rewritten without
  duplicate records once it has grown to at least 50000 records and doubled
  since the last compaction. Applied on both the server and the client.
- Packet codec round trip tests, color encoding tests and explorer compaction
  tests.
- A dedicated server smoke test workflow. It starts a real server with
  `gradlew runServer`, waits for the server to finish starting and fails if the
  mod cannot load there.
- Modrinth publishing now runs automatically for every published GitHub
  release, with the version and `version-type` taken from the release. The
  manual workflows remain for re-publishing.

### Fixed
- `worldmap.json` is written atomically, so a crash during a save cannot leave
  a truncated config behind.
- Exploration statistics now scan region files sequentially instead of seeking twice
  per chunk.

## 1.4.16-beta

### Performance
- The server no longer keeps every explorer UUID set in memory. Explorer sets are
  a bounded 16384 chunk LRU cache and are read back from `explorers.dat` on a
  miss, including records that are still waiting for the next flush.
- Joining no longer re-scans `explorers.dat` into a full in-memory map. The
  per-dimension chunk index is parsed once and reused while the file size is
  unchanged, and it stores positions only, not explorer UUID sets.
- The client explorer dedupe index used when appending to `explorers.dat` is
  bounded too. A dropped entry only costs a duplicate record, which reads back
  as the same set.

### Changed
- Hotwire is no longer listed under `suggests` in `fabric.mod.json`. Live reload
  still works when Hotwire is installed, but the mod declares no relationship
  with it.

## 1.4.15-beta

This release includes everything from 1.4.13 and 1.4.14; those versions were
not published separately.

### Added
- Unit tests for the saved-data code paths (atomic writes, chunk and explorer
  storage, the layered dimension key format), run by `gradlew build` for every
  supported Minecraft version.
- `README.md`, `CHANGELOG.md` and a documentation index.

### Performance
- Region textures are a bounded LRU cache (128 textures) instead of growing for
  the whole session. Evicted regions are rebuilt from received chunk data when
  they scroll back into view.
- Server chunk color caches and the client report history are bounded too, with
  a fallback to the stored map data.
- Zoomed-out views no longer rebuild thousands of region textures at once.

### Waypoint sharing
- Shared waypoints stay collaborative: any player on the server can edit or
  remove them, and the context menu always offers Edit and Remove.
- Private waypoints are local only. They are never sent to the server, so the
  server never stores them and never rate limits them.

### Validation
- Waypoint names, categories and notes are trimmed and clamped to 64, 32 and
  256 characters before being stored or broadcast, so a modified client cannot
  store unbounded strings.
- Waypoints with a blank name, an empty or oversized dimension id, or
  coordinates outside the world limits are ignored.
- Packets from players that have not completed the mod handshake are ignored.

### Limits
- Edits to the shared waypoint list are limited to 60 per minute per player,
  which only bounds flooding of the server list.
- Map chunk color reports are limited to 200 per second per player (a client
  produces about 40 per second while streaming chunks).
- Chunk reports with out-of-range chunk coordinates are rejected.

### Cleanup
- Remove the unused debug classes and development scratch files that were being
  packaged into release jars.
- Tests no longer write log files into the project directory.

## 1.4.12-beta

### Fixed
- Saving waypoints no longer truncates the file if the game crashes mid-write;
  client and server waypoint files are written to a temporary file and moved
  into place.
- A half-written `explorers.dat` is repaired on load instead of being read as
  garbage data.

### Changed
- Waypoint files are read and written as UTF-8.
- File errors are reported through the mod logger instead of raw stack traces.

### Build
- Release builds cache Gradle dependencies and retry on Maven Central rate
  limits, which previously failed the 26.1.2 build.
- The 26.1.2 build pins Fabric Loom 1.16.3 instead of a snapshot.

## 1.4.11-beta

### Changed
- Minecraft 26.3 is now the primary development target, with Fabric API
  `0.161.0+26.3` and Mod Menu 21.0.0.
- Minecraft 26.1.2 remains supported and is still built for every release.

## 1.4.10-beta

### Added
- Hotwire live reload support: the mod can be disabled and enabled at runtime
  without restarting the game. See
  [docs/hotwire-compatibility.md](docs/hotwire-compatibility.md).

### Fixed
- Key bindings are created by matching the `KeyMapping` constructor by
  parameter name, which fixes a crash on 26.3 where the input type constant was
  renamed from `KEYSYM` to `KEYBOARD`.
- Key binding registration is no longer fatal: if it fails, the map still opens
  from the GUI.
- Session start/stop is idempotent on both sides, so replayed lifecycle events
  no longer replace map storage under live players.
- Waypoint label entities and map screens are cleaned up when the mod stops.
- Region textures are released from the texture manager instead of leaving a
  registration pointing at a closed texture.

## Earlier releases

See the GitHub releases page for versions before 1.4.10-beta:
https://github.com/Runteryaa/wmap/releases

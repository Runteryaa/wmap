# Changelog

All notable changes to WorldMap. Versions follow `mod_version` in
`gradle.properties`; each release is published as one jar per supported
Minecraft version.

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

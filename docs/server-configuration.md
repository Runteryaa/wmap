# Server configuration

WorldMap reads its server settings from `config/worldmap.json` in the server's
Fabric config directory, next to the client settings in the same file. The file
is server-wide: every world hosted by that server uses the same policy, and an
admin can change it without editing a world save. The client keeps its own keys
when it saves, and the server keeps its keys when it creates the file, so the two
never overwrite each other.

On a server that does not have the file yet, it is created with the defaults.
Every key is optional, and the defaults are exactly the behaviour of earlier
versions, so upgrading a server changes nothing until a value is written.

```json
{
  "shareMap": true,
  "shareWaypoints": true,
  "waypointEditPolicy": "ANYONE",
  "joinSyncRadiusChunks": 512,
  "liveUpdateDistanceChunks": 128,
  "maxChunkReportsPerSecond": 200,
  "maxWaypointEditsPerMinute": 60,
  "maxRegionRequestsPerSecond": 8,
  "maxGlobalWaypoints": 100000,
  "dimensions": {
    "minecraft:the_nether": { "joinSyncRadiusChunks": 256 },
    "some_mod:custom_dimension": { "shareWaypoints": false }
  }
}
```

## Keys

| Key | Default | Meaning |
|---|---|---|
| `shareMap` | `true` | Store explored chunks and send them to other players. When off, the server ignores reports, does not sync on join and does not answer region requests. Existing data stays on disk. |
| `shareWaypoints` | `true` | Share waypoints between players. When off for a dimension, its waypoints are hidden from every client but stay in `global_waypoints.json`. |
| `waypointEditPolicy` | `ANYONE` | Who may edit or delete shared waypoints: `ANYONE`, `CREATOR_ONLY` or `OPERATORS_ONLY`. |
| `joinSyncRadiusChunks` | `512` | Chunks around the player that are sent on join. Everything else is fetched as the map scrolls. |
| `liveUpdateDistanceChunks` | `128` | Chunks around the player that receive live map updates. |
| `maxChunkReportsPerSecond` | `200` | Per-player limit for color reports. |
| `maxWaypointEditsPerMinute` | `60` | Per-player limit for waypoint edits. |
| `maxRegionRequestsPerSecond` | `8` | Per-player limit for map region requests. |
| `maxGlobalWaypoints` | `100000` | Total number of shared waypoints the server stores. The default is high enough to match the old uncapped behaviour in practice. |

Out-of-range numbers are clamped instead of disabling a limit, and a wrong type
is reported in the log while the defaults stay active. A mistyped value therefore
never silently weakens a policy.

## Per-dimension overrides

`dimensions` maps a dimension id to the values that differ there. Only the keys
that are present are overridden; everything else inherits the server-wide value,
so a single entry stays short. Any dimension id works, including dimensions added
by other mods.

```json
"dimensions": {
  "minecraft:the_nether": { "joinSyncRadiusChunks": 256 },
  "minecraft:the_end": { "shareMap": false },
  "twilightforest:twilight_forest": { "waypointEditPolicy": "OPERATORS_ONLY" }
}
```

Layered map keys such as `minecraft:the_nether#worldmap:nether_cave_y_40_v1`
are also accepted and treated as their game dimension, so a single entry covers
every cave layer of that dimension.

The rate limits are deliberately global. They protect the server from a broken
or modified client, and letting them differ per dimension would only move the
flood somewhere else.

## Commands

All commands require command level 2 (gamemaster) and work from the console too.

| Command | What it does |
|---|---|
| `/wmap status` | Shows the server-wide settings and the ones that apply where you stand. |
| `/wmap stats` | Discovered chunks, disk usage and shared waypoint count. |
| `/wmap reload` | Re-reads the config file and pushes the new policy to every connected client. |

## Client behaviour

The server sends its resolved policy to each client on join (and again after
`/wmap reload`), so the map screen hides Edit and Remove on shared waypoints that
the player may not change, and hides the Public toggle when sharing is off. The
server enforces the same rules on every packet; the UI only avoids offering an
action that would be dropped.

## Map integrity

The server cannot compute biome and grass tints itself, so chunk colors come
from clients. A color report is only accepted for a chunk the reporting player
can currently see (their chunk tracking view, with a two chunk margin). This
stops a modified client from painting arbitrary chunks onto everyone else's map.

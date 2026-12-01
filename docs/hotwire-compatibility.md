# Hotwire live reload compatibility

WMap can be turned off and back on at runtime by
[Hotwire](https://github.com/dearIrene/hotwire-public) without restarting the
game. Turning the mod off unloads its classes and unregisters its resources;
turning it back on runs the entrypoints again in the same running client.

This document describes what WMap does to survive that cycle safely.

## Why a live start is different from a normal start

A normal launch runs every entrypoint exactly once, before a world exists.
Hotwire instead runs the entrypoints *while the game is already running*:

- event callbacks that already fired (client started, singleplayer server
  started, world joined) are replayed, and
- classes reachable through reflection can be equal in name but not identical
  to the copies WMap was compiled against, because the mod's classes are
  loaded again.

Both points are handled explicitly instead of relying on the normal launch
order.

## Client

- **Key bindings are optional.** `ClientPlatform.createKeyMapping` matches the
  `KeyMapping` constructor by parameter *name* and prefers the
  `(String, int, Category)` shape. If no shape can be built, the failure is
  logged and the map still opens from the GUI buttons. This is what previously
  crashed with
  `No enum constant com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM`
  on 26.3, where that constant is called `KEYBOARD`.
- **Key category is lazy.** `KeyMapping.Category` is registered on first use
  instead of in a static initializer, so a failed registration cannot make the
  whole client entrypoint unusable.
- **Session join/leave are separate and idempotent.** `joinSession` is safe to
  call twice for the same world (Hotwire can replay `CLIENT_STARTED` and
  `JOIN`); `leaveSession` drops map state and closes WMap screens.
- **Late start catches up.** A `CLIENT_STARTED` listener starts the map and
  joins the current world if one is already open. On a normal launch this runs
  before any world exists and does nothing.
- **Waypoint labels are cleaned up.** Waypoint labels are client-side
  `TextDisplay` entities; when the mod stops they are discarded so they do not
  stay frozen in the world.
- **Textures are released.** `RegionTexture.close()` calls
  `TextureManager.release(...)` before closing the texture, so a stopped mod
  leaves no registration pointing at a closed texture.

## Server (integrated server)

- `WorldMapServer.startSession(MinecraftServer)` and `stopSession()` are the
  single lifecycle entry points and both are idempotent. A replayed
  `SERVER_STARTING` will not replace storage under live players, and a repeated
  stop is a no-op.
- `stopSession()` clears every static reference (storage, session server,
  player/chunk tracking, waypoint cache) and flushes pending writes. Late
  callbacks compare against the cleared storage and become no-ops.
- Packet types are registered through `WorldMapMod.registerPayloads()`. Fabric
  rejects a duplicate id, so an already-registered type is skipped and the
  existing codec is kept.

## Scope and limits

- Hotwire declares `"environment": "client"`, so WMap can only be toggled live
  in a client environment. On a real dedicated server there is no Hotwire, and
  the mod keeps the normal single-start lifecycle.
- A world that is already open is picked up by the `CLIENT_STARTED` listener.
  Changing worlds while the mod is stopped works as usual: the next `JOIN`
  starts the session.
- WMap does not declare Hotwire in `fabric.mod.json` at all, so it is neither
  required nor suggested; live reload simply works when Hotwire is present.

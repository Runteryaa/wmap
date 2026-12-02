package com.runterya.worldmap;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import com.runterya.worldmap.network.HandshakePayload;
import com.runterya.worldmap.network.MapUpdatePayload;
import com.runterya.worldmap.network.PlayerPosPayload;
import com.runterya.worldmap.client.ClientMapManager;
import com.runterya.worldmap.client.ClientMapStorage;
import com.runterya.worldmap.client.waypoint.Waypoint;
import com.runterya.worldmap.client.waypoint.WaypointManager;
import com.runterya.worldmap.client.waypoint.WaypointBeaconBeamRenderer;
import com.runterya.worldmap.client.ClientPlatform;
import net.minecraft.resources.Identifier;

public class WorldMapClient implements ClientModInitializer {
    private static KeyMapping mapKeyBinding;
    private static KeyMapping waypointKeyBinding;
    private static KeyMapping.Category category;
    private static boolean wasDead = false;
    private static boolean sessionJoined = false;
    /** Ticks between waypoint label refreshes; labels do not need per-tick updates. */
    private static final int WAYPOINT_LABEL_UPDATE_INTERVAL = 10;
    private static int waypointLabelTick;
    /** Cached label components, keyed by waypoint name, so the text is built once per name. */
    private static final java.util.Map<String, net.minecraft.network.chat.Component> waypointLabels =
        new java.util.HashMap<>();

    private static net.minecraft.network.chat.Component waypointLabelComponent(String name) {
        net.minecraft.network.chat.Component cached = waypointLabels.get(name);
        if (cached != null) return cached;
        if (waypointLabels.size() > 256) waypointLabels.clear();
        net.minecraft.network.chat.Component label = net.minecraft.network.chat.Component.literal(name)
            .withStyle(net.minecraft.ChatFormatting.GOLD);
        waypointLabels.put(name, label);
        return label;
    }

    /**
     * The key category is created lazily: a static initializer that throws would leave the whole
     * client entrypoint unusable, and categories can only be registered once the client is up.
     */
    private static KeyMapping.Category category() {
        if (category == null) {
            category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(WorldMapMod.MOD_ID, "category_keys")
            );
        }
        return category;
    }

    @Override
    public void onInitializeClient() {
        WorldMapMod.LOGGER.info("WorldMap Client initializing...");

        WorldMapConfig.load();

        // A key binding is a convenience: if this game version cannot build one, the map itself must
        // still work (the buttons in the GUI do the same thing).
        try {
            mapKeyBinding = ClientPlatform.createKeyMapping("key.worldmap.open", true, category());
            waypointKeyBinding = ClientPlatform.createKeyMapping("key.worldmap.add_waypoint", false, category());
        } catch (RuntimeException e) {
            WorldMapMod.LOGGER.warn("WorldMap could not register its key bindings; use the map screen instead", e);
        }

        WaypointManager.load();
        WaypointBeaconBeamRenderer.initialize();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ClientMapStorage.processLoadedChunks();
            ClientMapManager.processPendingChunks(64);

            if (mapKeyBinding != null) {
                while (mapKeyBinding.consumeClick()) {
                    if (client.player != null) {
                        if (ClientPlatform.isScreen(client, com.runterya.worldmap.gui.WorldMapScreen.class)) {
                            ClientPlatform.setScreen(client, null);
                        } else {
                            ClientPlatform.setScreen(client, new com.runterya.worldmap.gui.WorldMapScreen());
                        }
                    }
                }
            }
            if (waypointKeyBinding != null) {
                while (waypointKeyBinding.consumeClick()) {
                    if (client.player != null && client.level != null) {
                        Waypoint lookedAtWaypoint = WorldMapConfig.openWaypointActionsOnLook()
                            ? findLookedAtWaypoint(client)
                            : null;
                        if (lookedAtWaypoint != null) {
                            ClientPlatform.setScreen(client, new com.runterya.worldmap.gui.WaypointContextMenuScreen(null, lookedAtWaypoint));
                        } else {
                            int x = client.player.getBlockX();
                            int y = client.player.getBlockY();
                            int z = client.player.getBlockZ();
                            String dim = client.level.dimension().identifier().toString();
                            ClientPlatform.setScreen(client, new com.runterya.worldmap.gui.WaypointAddScreen(null, x, y, z, dim));
                        }
                    }
                }
            }

            // Death Waypoint Logic
            if (client.player != null && client.level != null) {
                boolean isDead = client.player.isDeadOrDying();
                if (isDead && !wasDead) {
                    // Player just died
                    int x = client.player.getBlockX();
                    int y = client.player.getBlockY();
                    int z = client.player.getBlockZ();
                    String dim = client.level.dimension().identifier().toString();
                    
                    Waypoint deathWp = new Waypoint(com.runterya.worldmap.gui.Localization.text("waypoint.death_point"), x, y, z, 0xFFFF0000, dim, false);
                    WaypointManager.addWaypoint(deathWp);
                    client.player.sendSystemMessage(com.runterya.worldmap.gui.Localization.component("waypoint.death_added", x, y, z).withStyle(net.minecraft.ChatFormatting.RED));
                }
                wasDead = isDead;
            }
        });

        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> ClientMapManager.onChunkLoad(chunk));
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> ClientMapManager.unloadChunk(chunk));

        // 3D Waypoint Text
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level == null || client.player == null) return;
            // Labels only need to follow the player at a human pace. Scanning every rendered
            // entity and rebuilding their names twenty times a second is pure overhead.
            if (waypointLabelTick++ % WAYPOINT_LABEL_UPDATE_INTERVAL != 0) return;

            String currentDim = client.level.dimension().identifier().toString();
            java.util.Set<Integer> activeWpIds = new java.util.HashSet<>();

            for (Waypoint wp : WaypointManager.getWaypoints()) {
                if (!wp.getDimension().equals(currentDim)) continue;
                
                // Keep waypoint labels readable without filling the entire view.
                double distSq = client.player.distanceToSqr(wp.getX() + 0.5, client.player.getY(), wp.getZ() + 0.5);
                if (distSq > 256 * 256) continue;
                
                int wpId = -1000 - Math.abs(java.util.Objects.hash(wp.getX(), wp.getY(), wp.getZ()) % 100000000);
                activeWpIds.add(wpId);
                
                double yPos = client.player.getY();
                net.minecraft.network.chat.Component label = waypointLabelComponent(wp.getName());
                
                net.minecraft.world.entity.Entity entity = client.level.getEntity(wpId);
                if (entity instanceof net.minecraft.world.entity.Display.TextDisplay textDisplay) {
                    textDisplay.setPos(wp.getX() + 0.5, yPos + 1.0, wp.getZ() + 0.5);
                    if (!label.equals(textDisplay.getCustomName())) {
                        textDisplay.setCustomName(label);
                    }
                } else {
                    net.minecraft.world.entity.EntityType<?> textDisplayType = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getValue(
                        Identifier.fromNamespaceAndPath("minecraft", "text_display")
                    );
                    net.minecraft.world.entity.Display.TextDisplay newDisplay = new net.minecraft.world.entity.Display.TextDisplay(textDisplayType, client.level);
                    newDisplay.setId(wpId);
                    newDisplay.setPos(wp.getX() + 0.5, yPos + 1.0, wp.getZ() + 0.5);
                    newDisplay.setCustomName(label);
                    newDisplay.setCustomNameVisible(true);
                    
                    // Required for TextDisplay specifically:
                    newDisplay.setBillboardConstraints(net.minecraft.world.entity.Display.BillboardConstraints.CENTER);
                    
                    client.level.addEntity(newDisplay);
                }
            }
            
            // Clean up deleted or out-of-range waypoints
            for (net.minecraft.world.entity.Entity entity : client.level.entitiesForRendering()) {
                if (entity instanceof net.minecraft.world.entity.Display.TextDisplay && entity.getId() <= -1000) {
                    if (!activeWpIds.contains(entity.getId())) {
                        entity.discard();
                    }
                }
            }
        });

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.JOIN.register((handler, sender, cl) ->
            joinSession(cl));

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((handler, cl) ->
            leaveSession(cl));

        // Hotwire can start a mod in the middle of a session (a mod added live, or turned back on
        // after its registrations came back) without firing SERVER_STARTING or JOIN again. This
        // listener is replayed for those starts, so it catches the session up when the mod is
        // started while a world is already open.
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STARTED.register(
            WorldMapClient::bootstrapRunningSession);

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(com.runterya.worldmap.network.SyncGlobalWaypointsPayload.ID, (payload, ctx) -> {
            ctx.client().execute(() -> {
                java.util.List<Waypoint> syncedWaypoints = new java.util.ArrayList<>();
                for (com.runterya.worldmap.network.SyncGlobalWaypointsPayload.GlobalWaypoint wp : payload.waypoints()) {
                    Waypoint waypoint = new Waypoint(wp.name(), wp.x(), wp.y(), wp.z(), wp.color(), wp.dimension(),
                        true, "", wp.icon(), wp.category(), wp.note());
                    waypoint.setGlobalId(wp.id());
                    waypoint.setCreatorUuid(wp.creatorUuid());
                    waypoint.setCreatorName(wp.creatorName());
                    syncedWaypoints.add(waypoint);
                }
                WaypointManager.replaceGlobalWaypoints(syncedWaypoints);
            });
        });

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(
            com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.ID, (payload, ctx) ->
                ctx.client().execute(() -> WaypointManager.applyGlobalWaypointOwners(payload.owners()))
        );

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(
            com.runterya.worldmap.network.ServerPolicyPayload.ID, (payload, ctx) ->
                ctx.client().execute(() -> {
                    WaypointManager.applyServerPolicy(payload);
                    com.runterya.worldmap.client.ClientMapManager.onServerPolicyChanged();
                })
        );

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(MapUpdatePayload.ID, (payload, ctx) -> {
            ctx.client().execute(() -> {
                ClientMapManager.UpdateResult result = ClientMapManager.receiveServerUpdate(
                    payload.dimension(), payload.chunkX(), payload.chunkZ(), payload.colors(),
                    new java.util.HashSet<>(payload.explorers())
                );
                int[] effectiveColors = result.serverColorsApplied() ? payload.colors()
                    : ClientMapManager.getChunkColors(payload.dimension(), payload.chunkX(), payload.chunkZ());
                if (effectiveColors == null) effectiveColors = payload.colors();
                ClientMapStorage.saveChunk(payload.dimension(), payload.chunkX(), payload.chunkZ(), effectiveColors,
                    ClientMapManager.getExplorers(payload.dimension(), payload.chunkX(), payload.chunkZ()),
                    result.colorsChanged(), result.explorersChanged());
            });
        });

        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(PlayerPosPayload.ID, (payload, ctx) -> {
            ctx.client().execute(() -> {
                ClientMapManager.updatePlayerPositions(payload.positions());
            });
        });
    }

    private static void joinSession(net.minecraft.client.Minecraft client) {
        // Hotwire can replay both CLIENT_STARTED and JOIN when a mod starts late, so this may run
        // twice for the same world. Only the first call does the work.
        if (sessionJoined && ClientMapStorage.getCurrentServerId() != null) {
            return;
        }
        sessionJoined = true;
        ClientMapStorage.setCurrentServer();
        WaypointManager.bindLegacyWaypointsToCurrentWorld();
        WaypointManager.clearGlobalWaypoints();
        WaypointManager.setServerWaypointSharingAvailable(
            ClientPlayNetworking.canSend(com.runterya.worldmap.network.AddGlobalWaypointPayload.ID)
        );
        client.execute(() -> {
            ClientMapManager.clear();
            ClientMapManager.queueLoadedChunks();
            ClientMapStorage.loadAllIntoManager();
        });
        if (ClientPlayNetworking.canSend(HandshakePayload.ID)) {
            ClientPlayNetworking.send(new HandshakePayload());
        }
    }

    private static void leaveSession(net.minecraft.client.Minecraft client) {
        sessionJoined = false;
        ClientMapManager.clear();
        ClientMapManager.forgetLoadedChunks();
        ClientMapStorage.clearCurrentServer();
        WaypointManager.clearGlobalWaypoints();
        WaypointManager.setServerWaypointSharingAvailable(false);
        WaypointManager.clearServerPolicy();
        wasDead = false;

        // Waypoint labels are client-side entities this mod adds to the level. Once the map is not
        // running nothing updates them, so they would stay frozen in the world.
        discardWaypointDisplays(client);
        closeOwnScreen(client);
    }

    /**
     * Catches a start that happens while a world is already open. Normal launches reach this
     * before any world exists, so it does nothing then; the JOIN and SERVER_STARTING listeners
     * handle the regular path.
     */
    private static void bootstrapRunningSession(net.minecraft.client.Minecraft client) {
        net.minecraft.server.MinecraftServer server = client.getSingleplayerServer();
        if (server != null && server.isRunning()) {
            com.runterya.worldmap.backend.WorldMapServer.startSession(server);
        }
        if (client.level != null && client.getConnection() != null) {
            joinSession(client);
        }
    }

    private static void discardWaypointDisplays(net.minecraft.client.Minecraft client) {
        if (client.level == null) return;
        for (net.minecraft.world.entity.Entity entity : client.level.entitiesForRendering()) {
            if (entity instanceof net.minecraft.world.entity.Display.TextDisplay && entity.getId() <= -1000) {
                entity.discard();
            }
        }
    }

    private static void closeOwnScreen(net.minecraft.client.Minecraft client) {
        if (ClientPlatform.isScreen(client, com.runterya.worldmap.gui.WorldMapScreen.class)
            || ClientPlatform.isScreen(client, com.runterya.worldmap.gui.WorldMapConfigScreen.class)
            || ClientPlatform.isScreen(client, com.runterya.worldmap.gui.WaypointAddScreen.class)
            || ClientPlatform.isScreen(client, com.runterya.worldmap.gui.WaypointContextMenuScreen.class)
            || ClientPlatform.isScreen(client, com.runterya.worldmap.gui.NetherLayerSelectionScreen.class)
            || ClientPlatform.isScreen(client, com.runterya.worldmap.gui.MapLayersScreen.class)
            || ClientPlatform.isScreen(client, com.runterya.worldmap.gui.PlayerContextMenuScreen.class)) {
            ClientPlatform.setScreen(client, null);
        }
    }

    private static Waypoint findLookedAtWaypoint(net.minecraft.client.Minecraft client) {
        if (client.player == null || client.level == null) return null;

        final double maxDistance = 512.0;
        Vec3 start = client.player.getEyePosition();
        Vec3 end = start.add(client.player.getViewVector(1.0F).scale(maxDistance));

        var blockHit = client.level.clip(new ClipContext(
            start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, client.player
        ));
        double nearestDistanceSquared = blockHit.getType() == HitResult.Type.BLOCK
            ? start.distanceToSqr(blockHit.getLocation())
            : maxDistance * maxDistance;

        String dimension = client.level.dimension().identifier().toString();
        Waypoint nearest = null;
        for (Waypoint waypoint : WaypointManager.getWaypoints()) {
            if (!waypoint.getDimension().equals(dimension)) continue;

            AABB beamBounds = new AABB(
                waypoint.getX(), -128.0, waypoint.getZ(),
                waypoint.getX() + 1.0, client.level.getMaxY(), waypoint.getZ() + 1.0
            );
            var intersection = beamBounds.clip(start, end);
            if (intersection.isEmpty()) continue;

            double distanceSquared = start.distanceToSqr(intersection.get());
            if (distanceSquared < nearestDistanceSquared) {
                nearestDistanceSquared = distanceSquared;
                nearest = waypoint;
            }
        }
        return nearest;
    }
}

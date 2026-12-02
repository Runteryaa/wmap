package com.runterya.worldmap.backend;

import com.runterya.worldmap.network.MapUpdatePayload;
import com.runterya.worldmap.network.MapColorReportPayload;
import com.runterya.worldmap.network.PlayerPosPayload;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerPlayer;

import java.io.File;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Type;
import com.runterya.worldmap.WorldMapMod;
import com.runterya.worldmap.network.AddGlobalWaypointPayload;
import com.runterya.worldmap.network.SyncGlobalWaypointsPayload;
import com.runterya.worldmap.util.SafeFiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class WorldMapServer {
    public static final Set<UUID> MODDED_PLAYERS = ConcurrentHashMap.newKeySet();
    public static MapStorage storage;
    private static int tickCount = 0;
    
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static File globalWaypointsFile;
    private static MinecraftServer sessionServer;
    private static final List<SyncGlobalWaypointsPayload.GlobalWaypoint> globalWaypoints = new ArrayList<>();

    /** Background thread for disk I/O so it doesn't block the server thread. */
    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "worldmap-io");
        t.setDaemon(true);
        return t;
    });

    /** Track the previous ChunkTrackingView for each player to detect newly added chunks. */
    private static final java.util.Map<UUID, ChunkTrackingView> lastChunkView = new ConcurrentHashMap<>();
    private static final java.util.Map<UUID, String> lastPlayerDimension = new ConcurrentHashMap<>();

    /** Latest client-resolved colors; also serves joins while disk persistence is pending. */
    private record DimensionChunkKey(String dimension, long chunkKey) {}
    /**
     * Latest client-tinted colors for chunks seen this session. It is a cache in front of the
     * world storage, so it is bounded: evicted entries fall back to {@link MapStorage}.
     */
    private static final int MAX_CLIENT_TINTED_CHUNKS = 32768;
    private static final java.util.Map<DimensionChunkKey, int[]> clientTintedChunks =
        java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<DimensionChunkKey, int[]> eldest) {
                return size() > MAX_CLIENT_TINTED_CHUNKS;
            }
        });

    // Limits for data a client can push into the server. Without them, one modded client can
    // flood the log, the disk and every other player with arbitrary packets.
    private static final int MAX_WAYPOINT_NAME = 64;
    private static final int MAX_WAYPOINT_CATEGORY = 32;
    private static final int MAX_WAYPOINT_NOTE = 256;
    private static final int MAX_DIMENSION_ID = 128;
    private static final int MAX_BLOCK_COORDINATE = 30_000_000;
    private static final int MIN_BLOCK_Y = -2048;
    private static final int MAX_BLOCK_Y = 4096;
    private static final long WAYPOINT_WINDOW_MILLIS = 60_000L;
    private static final long CHUNK_REPORT_WINDOW_MILLIS = 1_000L;
    private static final Map<UUID, RateLimiter.Window> waypointEditRates = new ConcurrentHashMap<>();
    private static final Map<UUID, RateLimiter.Window> chunkReportRates = new ConcurrentHashMap<>();
    private static final Map<UUID, RateLimiter.Window> regionRequestRates = new ConcurrentHashMap<>();

    private static boolean allow(Map<UUID, RateLimiter.Window> windows, UUID player, int limit,
            long windowMillis) {
        return RateLimiter.allow(windows, player, limit, windowMillis);
    }

    /** Trims and shortens free text from a packet so a client cannot store unbounded strings. */
    private static String clampText(String value, int maxLength) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }

    private static boolean isValidWaypointPosition(int x, int y, int z) {
        return Math.abs(x) <= MAX_BLOCK_COORDINATE && Math.abs(z) <= MAX_BLOCK_COORDINATE
            && y >= MIN_BLOCK_Y && y <= MAX_BLOCK_Y;
    }

    private static boolean isValidDimensionId(String dimension) {
        return dimension != null && !dimension.isEmpty() && dimension.length() <= MAX_DIMENSION_ID;
    }

    private static boolean isOperator(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return false;
        var nameAndId = new net.minecraft.server.players.NameAndId(
            player.getUUID(), player.getName().getString());
        return server.getProfilePermissions(nameAndId)
            .hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
    }

    /** Tells the sender why a shared waypoint change was dropped, once per rejected packet. */
    private static void rejectWaypointEdit(ServerPlayer sender) {
        sender.sendSystemMessage(Component.translatable("worldmap.waypoint.rejected"));
    }

    /**
     * Whether this player may change a shared waypoint. The policy is enforced here and not only in
     * the client UI, because a modified client can always send the packet itself.
     */
    private static boolean mayEditSharedWaypoint(ServerPlayer sender,
            WorldMapServerConfig.WaypointEditPolicy policy, String creatorUuid) {
        return mayEditSharedWaypoint(policy, sender.getUUID().toString(), creatorUuid, isOperator(sender));
    }

    /** Policy decision without a live player, so every branch can be tested directly. */
    static boolean mayEditSharedWaypoint(WorldMapServerConfig.WaypointEditPolicy policy,
            String senderUuid, String creatorUuid, boolean operator) {
        return switch (policy) {
            case ANYONE -> true;
            case CREATOR_ONLY -> creatorUuid == null || creatorUuid.isEmpty()
                || creatorUuid.equals(senderUuid);
            case OPERATORS_ONLY -> operator;
        };
    }

    /**
     * The server cannot derive biome tints itself, so colors come from clients. That makes the
     * sender the only check: a report is only accepted for a chunk the player can actually see.
     * The small margin covers a report that arrives a tick after the chunk left the tracking view.
     */
    private static boolean isChunkVisibleTo(ServerPlayer player, MinecraftServer server,
            int chunkX, int chunkZ) {
        if (player.getChunkTrackingView().contains(chunkX, chunkZ)) return true;
        int viewDistance = server.getPlayerList().getViewDistance() + 2;
        return squaredDistance(chunkX, chunkZ, player.chunkPosition().x(), player.chunkPosition().z())
            <= (long) viewDistance * viewDistance;
    }

    private static final java.util.Map<UUID, MapSyncTransfer> mapTransfers = new ConcurrentHashMap<>();

    private record SyncChunk(String dimension, int chunkX, int chunkZ) {}

    /** Metadata queue stays small; chunk colors are loaded in small asynchronous batches. */
    private static final class MapSyncTransfer {
        private final ArrayDeque<SyncChunk> pending = new ArrayDeque<>();
        private final Set<DimensionChunkKey> queued = new HashSet<>();
        private final Set<DimensionChunkKey> inFlight = new HashSet<>();
        private final Map<DimensionChunkKey, MapUpdatePayload> updatesWhileLoading = new java.util.HashMap<>();
        private final ArrayDeque<MapUpdatePayload> ready = new ArrayDeque<>();
        private boolean loading;

        synchronized void addFirst(List<SyncChunk> chunks) {
            for (int i = chunks.size() - 1; i >= 0; i--) add(chunks.get(i), true);
        }

        synchronized void addLast(List<SyncChunk> chunks) {
            for (SyncChunk chunk : chunks) add(chunk, false);
        }

        private void add(SyncChunk chunk, boolean first) {
            DimensionChunkKey key = new DimensionChunkKey(chunk.dimension(), chunkKey(chunk.chunkX(), chunk.chunkZ()));
            if (!queued.add(key)) return;
            if (first) pending.addFirst(chunk);
            else pending.addLast(chunk);
        }

        synchronized List<SyncChunk> takeBatch(int maxCount) {
            if (loading || pending.isEmpty() || ready.size() >= 64) return List.of();
            loading = true;
            List<SyncChunk> batch = new ArrayList<>(Math.min(maxCount, pending.size()));
            while (batch.size() < maxCount && !pending.isEmpty()) {
                SyncChunk chunk = pending.removeFirst();
                batch.add(chunk);
                inFlight.add(new DimensionChunkKey(chunk.dimension(), chunkKey(chunk.chunkX(), chunk.chunkZ())));
            }
            return batch;
        }

        synchronized void completeBatch(List<SyncChunk> requested, List<MapUpdatePayload> payloads) {
            Map<DimensionChunkKey, MapUpdatePayload> loaded = new java.util.HashMap<>();
            for (MapUpdatePayload payload : payloads) {
                DimensionChunkKey key = new DimensionChunkKey(payload.dimension(), chunkKey(payload.chunkX(), payload.chunkZ()));
                loaded.put(key, payload);
            }
            for (SyncChunk chunk : requested) {
                DimensionChunkKey key = new DimensionChunkKey(chunk.dimension(), chunkKey(chunk.chunkX(), chunk.chunkZ()));
                inFlight.remove(key);
                MapUpdatePayload newest = updatesWhileLoading.remove(key);
                MapUpdatePayload result = newest != null ? newest : loaded.get(key);
                if (result != null) ready.addLast(result);
            }
            loading = false;
        }

        synchronized boolean promoteUpdate(MapUpdatePayload payload) {
            DimensionChunkKey key = new DimensionChunkKey(payload.dimension(), chunkKey(payload.chunkX(), payload.chunkZ()));
            if (!queued.contains(key)) return false;
            boolean removed = pending.removeIf(chunk -> chunk.dimension().equals(key.dimension())
                && chunkKey(chunk.chunkX(), chunk.chunkZ()) == key.chunkKey());
            if (removed) {
                ready.addFirst(payload);
                return true;
            }
            boolean replaced = false;
            for (var iterator = ready.iterator(); iterator.hasNext();) {
                MapUpdatePayload queuedPayload = iterator.next();
                if (queuedPayload.dimension().equals(key.dimension())
                    && chunkKey(queuedPayload.chunkX(), queuedPayload.chunkZ()) == key.chunkKey()) {
                    iterator.remove();
                    replaced = true;
                    break;
                }
            }
            if (replaced) {
                ready.addFirst(payload);
                return true;
            }
            if (inFlight.contains(key)) {
                updatesWhileLoading.put(key, payload);
                return true;
            }
            return false;
        }

        synchronized List<MapUpdatePayload> drain(int maxCount) {
            List<MapUpdatePayload> batch = new ArrayList<>(Math.min(maxCount, ready.size()));
            while (batch.size() < maxCount && !ready.isEmpty()) batch.add(ready.removeFirst());
            return batch;
        }
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
    }



    public static void init() {
        // Server-wide settings: one file for every world, with optional per-dimension overrides.
        WorldMapServerConfig.load();

        ServerPlayNetworking.registerGlobalReceiver(MapColorReportPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                if (!MODDED_PLAYERS.contains(context.player().getUUID()) || payload.colors().length != 256) {
                    return;
                }
                if (!isValidDimensionId(payload.dimension())
                    || Math.abs((long) payload.chunkX()) * 16 > MAX_BLOCK_COORDINATE
                    || Math.abs((long) payload.chunkZ()) * 16 > MAX_BLOCK_COORDINATE) {
                    return;
                }
                // Map sharing can be switched off for the whole server or for one dimension.
                if (!WorldMapServerConfig.settingsFor(payload.dimension()).shareMap()) {
                    return;
                }
                if (!allow(chunkReportRates, context.player().getUUID(),
                        WorldMapServerConfig.get().maxChunkReportsPerSecond(),
                        CHUNK_REPORT_WINDOW_MILLIS)) {
                    return;
                }
                // A modified client could otherwise paint any chunk it likes onto every other
                // player's map. Only chunks the sender can see are accepted.
                if (!isChunkVisibleTo(context.player(), context.server(),
                        payload.chunkX(), payload.chunkZ())) {
                    return;
                }
                // Client biome color resources are authoritative for map tinting;
                // persist and share the vanilla-resolved colors it reports.
                String playerDimension = context.player().level().dimension().identifier().toString();
                String mapDimension = payload.dimension();
                if (!playerDimension.equals(NetherMapView.gameDimension(mapDimension))) return;
                if (NetherMapView.isCaveLayerDimension(mapDimension)) {
                    int layerY = NetherMapView.getCaveLayerY(mapDimension);
                    int minY = context.player().level().getMinY();
                    int maxY = context.player().level().getMaxY();
                    if (!LayeredDimensions.contains(context.player().level())
                        || layerY < minY || layerY >= maxY
                        || layerY > LayeredDimensions.getMaxLayerY(playerDimension, minY, maxY)
                        || Math.floorMod(layerY, NetherMapView.CAVE_LAYER_STEP) != 0) {
                        return;
                    }
                }
                MinecraftServer server = context.server();
                UUID playerId = context.player().getUUID();
                MapStorage activeStorage = storage;
                DimensionChunkKey key = new DimensionChunkKey(payload.dimension(),
                    chunkKey(payload.chunkX(), payload.chunkZ()));
                ioExecutor.submit(() -> {
                    int[] oldColors = activeStorage == null ? clientTintedChunks.get(key)
                        : activeStorage.getChunk(payload.dimension(), payload.chunkX(), payload.chunkZ());
                    boolean colorsChanged = oldColors == null || !Arrays.equals(oldColors, payload.colors());
                    Set<UUID> oldExplorers = activeStorage == null ? Set.of()
                        : activeStorage.getExplorers(payload.dimension(), payload.chunkX(), payload.chunkZ());
                    Set<UUID> explorers = activeStorage == null ? Set.of(playerId)
                        : activeStorage.addExplorer(payload.dimension(), payload.chunkX(), payload.chunkZ(), playerId);
                    boolean explorersChanged = !oldExplorers.contains(playerId);
                    if (colorsChanged && activeStorage != null) {
                        activeStorage.updateChunk(payload.dimension(), payload.chunkX(), payload.chunkZ(), payload.colors());
                    }
                    final int[] effectiveColors = oldColors == null || colorsChanged
                        ? payload.colors().clone() : oldColors;
                    server.execute(() -> {
                        if (activeStorage != storage) return;
                        clientTintedChunks.put(key, effectiveColors);
                        if (colorsChanged || explorersChanged) {
                            broadcastMapUpdate(server, payload.dimension(), payload.chunkX(), payload.chunkZ(),
                                effectiveColors, explorers);
                        }
                    });
                });
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(com.runterya.worldmap.network.HandshakePayload.ID, (payload, context) -> {
            MinecraftServer server = context.server();
            server.execute(() -> {
                MODDED_PLAYERS.add(context.player().getUUID());
                ServerPlayer player = context.player();

                // Tell the client what this server allows before any shared data arrives, so the
                // map screen never offers an action the server would silently reject.
                sendServerPolicy(player);

                // Restore all discovered shared chunks first, then fill any older
                // map-only chunks that have no ownership record from the current view.
                enqueuePlayerView(player, ChunkTrackingView.EMPTY, player.getChunkTrackingView());
                sendDiscoveredMaps(server, player);
                lastChunkView.put(player.getUUID(), player.getChunkTrackingView());
                lastPlayerDimension.put(player.getUUID(), player.level().dimension().identifier().toString());

                // Sync global waypoints
                sendGlobalWaypoints(player, new SyncGlobalWaypointsPayload(globalWaypoints));
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(AddGlobalWaypointPayload.ID, (payload, context) -> {
            ServerPlayer sender = context.player();
            context.server().execute(() -> {
                if (!MODDED_PLAYERS.contains(sender.getUUID())) return;
                WorldMapServerConfig serverConfig = WorldMapServerConfig.get();
                if (!allow(waypointEditRates, sender.getUUID(),
                        serverConfig.maxWaypointEditsPerMinute(), WAYPOINT_WINDOW_MILLIS)) {
                    return;
                }

                // Everything below is attacker-controlled input: trim and bound it before storing.
                String name = clampText(payload.name(), MAX_WAYPOINT_NAME);
                String category = clampText(payload.category(), MAX_WAYPOINT_CATEGORY);
                String note = clampText(payload.note(), MAX_WAYPOINT_NOTE);
                String dimension = clampText(payload.dimension(), MAX_DIMENSION_ID);
                String icon = payload.icon();
                WorldMapServerConfig.DimensionSettings settings =
                    WorldMapServerConfig.settingsFor(dimension);

                boolean changed = switch (payload.action()) {
                    case ADD -> {
                        if (!settings.shareWaypoints()
                            || !mayEditSharedWaypoint(sender, settings.waypointEditPolicy(), "")) {
                            rejectWaypointEdit(sender);
                            yield false;
                        }
                        if (name.isEmpty() || !isValidDimensionId(dimension)
                            || !isValidWaypointPosition(payload.x(), payload.y(), payload.z())) {
                            yield false;
                        }
                        if (globalWaypoints.size() >= serverConfig.maxGlobalWaypoints()) yield false;
                        globalWaypoints.add(new SyncGlobalWaypointsPayload.GlobalWaypoint(
                            UUID.randomUUID().toString(), name, payload.x(), payload.y(), payload.z(),
                            payload.color(), dimension, icon, category, note,
                            sender.getUUID().toString(), sender.getName().getString()
                        ));
                        yield true;
                    }
                    case UPDATE -> {
                        int index = findGlobalWaypoint(payload.id());
                        if (index < 0) yield false;
                        SyncGlobalWaypointsPayload.GlobalWaypoint old = globalWaypoints.get(index);
                        // The policy of the waypoint's own dimension applies, not the one the
                        // client claims to be editing into.
                        WorldMapServerConfig.DimensionSettings oldSettings =
                            WorldMapServerConfig.settingsFor(old.dimension());
                        if (!oldSettings.shareWaypoints() || !settings.shareWaypoints()
                            || !mayEditSharedWaypoint(sender, oldSettings.waypointEditPolicy(), old.creatorUuid())) {
                            rejectWaypointEdit(sender);
                            yield false;
                        }
                        if (name.isEmpty() || !isValidDimensionId(dimension)
                            || !isValidWaypointPosition(payload.x(), payload.y(), payload.z())) {
                            yield false;
                        }
                        globalWaypoints.set(index, new SyncGlobalWaypointsPayload.GlobalWaypoint(
                            payload.id(), name, payload.x(), payload.y(), payload.z(), payload.color(),
                            dimension, icon, category, note,
                            old.creatorUuid(), old.creatorName()
                        ));
                        yield true;
                    }
                    case REMOVE -> {
                        int index = findGlobalWaypoint(payload.id());
                        if (index < 0) yield false;
                        SyncGlobalWaypointsPayload.GlobalWaypoint old = globalWaypoints.get(index);
                        WorldMapServerConfig.DimensionSettings oldSettings =
                            WorldMapServerConfig.settingsFor(old.dimension());
                        if (!mayEditSharedWaypoint(sender, oldSettings.waypointEditPolicy(), old.creatorUuid())) {
                            rejectWaypointEdit(sender);
                            yield false;
                        }
                        globalWaypoints.remove(index);
                        yield true;
                    }
                    case DELETE_OWNED -> globalWaypoints.removeIf(wp -> sender.getUUID().toString().equals(wp.creatorUuid()));
                };
                if (!changed) return;
                saveGlobalWaypoints();
                SyncGlobalWaypointsPayload syncPayload = new SyncGlobalWaypointsPayload(new ArrayList<>(globalWaypoints));
                for (ServerPlayer player : context.server().getPlayerList().getPlayers()) {
                    if (MODDED_PLAYERS.contains(player.getUUID())) {
                        // Each client only receives the waypoints of dimensions this server shares,
                        // so turning sharing off for one dimension hides its waypoints everywhere.
                        sendGlobalWaypoints(player, syncPayload);
                    }
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(com.runterya.worldmap.network.RegionRequestPayload.ID,
            (payload, context) -> {
                ServerPlayer player = context.player();
                MinecraftServer server = context.server();
                server.execute(() -> {
                    if (!MODDED_PLAYERS.contains(player.getUUID())) return;
                    if (storage == null) return;
                    if (payload.regions().isEmpty()
                        || payload.regions().size() > com.runterya.worldmap.network.RegionRequestPayload.MAX_REGIONS) {
                        return;
                    }
                    if (!isValidDimensionId(payload.dimension())) return;
                    if (!WorldMapServerConfig.settingsFor(payload.dimension()).shareMap()) return;
                    if (!allow(regionRequestRates, player.getUUID(),
                            WorldMapServerConfig.get().maxRegionRequestsPerSecond(),
                            CHUNK_REPORT_WINDOW_MILLIS)) {
                        return;
                    }
                    for (var region : payload.regions()) {
                        if (Math.abs((long) region.regionX()) > (MAX_BLOCK_COORDINATE >> 9)
                            || Math.abs((long) region.regionZ()) > (MAX_BLOCK_COORDINATE >> 9)) {
                            return;
                        }
                    }
                    MapSyncTransfer transfer = mapTransfers.computeIfAbsent(player.getUUID(),
                        ignored -> new MapSyncTransfer());
                    MapStorage activeStorage = storage;
                    List<com.runterya.worldmap.network.RegionRequestPayload.Region> requested =
                        List.copyOf(payload.regions());
                    String dimension = payload.dimension();
                    ioExecutor.submit(() -> {
                        List<SyncChunk> chunks = new ArrayList<>();
                        for (var region : requested) {
                            for (MapStorage.ChunkPosition position :
                                    activeStorage.getRegionChunkPositions(dimension, region.regionX(), region.regionZ())) {
                                chunks.add(new SyncChunk(dimension, position.chunkX(), position.chunkZ()));
                            }
                        }
                        server.execute(() -> {
                            if (storage == activeStorage && MODDED_PLAYERS.contains(player.getUUID())) {
                                transfer.addLast(chunks);
                            }
                        });
                    });
                });
            });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            MODDED_PLAYERS.remove(handler.getPlayer().getUUID());
            mapTransfers.remove(handler.getPlayer().getUUID());
            lastChunkView.remove(handler.getPlayer().getUUID());
            lastPlayerDimension.remove(handler.getPlayer().getUUID());
            waypointEditRates.remove(handler.getPlayer().getUUID());
            chunkReportRates.remove(handler.getPlayer().getUUID());
            regionRequestRates.remove(handler.getPlayer().getUUID());
        });

        ServerLifecycleEvents.SERVER_STARTING.register(WorldMapServer::startSession);

        ServerTickEvents.END_SERVER_TICK.register(WorldMapServer::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stopSession());
    }

    /**
     * Opens the map session for this world.
     *
     * <p>Also called when the mod starts late (a mod added live, or turned back on), where the
     * {@code SERVER_STARTING} event is never fired again. Repeating it for a running session is a
     * no-op so a replayed event cannot replace the storage under live players.
     */
    public static void startSession(MinecraftServer server) {
        if (storage != null && sessionServer == server) {
            return;
        }
        clientTintedChunks.clear();
        lastChunkView.clear();
        lastPlayerDimension.clear();
        tickCount = 0;
        Path worldDir = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        storage = new MapStorage(worldDir.resolve("worldmap").resolve("global"));

        globalWaypointsFile = worldDir.resolve("worldmap").resolve("global_waypoints.json").toFile();
        globalWaypoints.clear();
        loadGlobalWaypoints();
        sessionServer = server;
    }

    /**
     * Drops every reference this session holds to the world so turning the mod off leaves nothing
     * behind, and flushes what is still queued. Late callbacks compare against {@code storage},
     * which is cleared here, so they become no-ops.
     */
    public static void stopSession() {
        MapStorage activeStorage = storage;
        storage = null;
        sessionServer = null;

        if (activeStorage != null) {
            try {
                ioExecutor.submit(() -> {
                    for (int batch = 0; batch < 32 && activeStorage.hasPendingWrites(); batch++) {
                        activeStorage.flushPending();
                    }
                }).get(5, TimeUnit.SECONDS);
            } catch (Exception exception) {
                WorldMapMod.LOGGER.warn("Timed out flushing world map data during server shutdown", exception);
            }
        }

        MODDED_PLAYERS.clear();
        mapTransfers.clear();
        lastChunkView.clear();
        lastPlayerDimension.clear();
        clientTintedChunks.clear();
        waypointEditRates.clear();
        chunkReportRates.clear();
        globalWaypoints.clear();
        globalWaypointsFile = null;
        tickCount = 0;
    }

    /** Whether a world session is currently open for this mod. */
    public static boolean hasSession() {
        return storage != null;
    }

    /** Runs a disk task off the server thread; used by the stats command. */
    public static void submitIo(Runnable task) {
        // A virtual thread keeps a slow diagnostic scan from blocking the map's own write queue.
        Thread.ofVirtual().name("worldmap-diagnostics").start(task);
    }

    public static int globalWaypointCount() {
        return globalWaypoints.size();
    }

    private static int findGlobalWaypoint(String id) {
        if (id == null || id.isEmpty()) return -1;
        for (int i = 0; i < globalWaypoints.size(); i++) {
            if (id.equals(globalWaypoints.get(i).id())) return i;
        }
        return -1;
    }

    private static void sendGlobalWaypoints(ServerPlayer player, SyncGlobalWaypointsPayload payload) {
        // Sharing can be switched off for one dimension without deleting its waypoints, so the
        // client only ever sees the dimensions this server currently shares.
        List<SyncGlobalWaypointsPayload.GlobalWaypoint> visible = payload.waypoints().stream()
            .filter(waypoint -> WorldMapServerConfig.settingsFor(waypoint.dimension()).shareWaypoints())
            .toList();
        SyncGlobalWaypointsPayload filtered = new SyncGlobalWaypointsPayload(new ArrayList<>(visible));
        ServerPlayNetworking.send(player, filtered);
        if (ServerPlayNetworking.canSend(player, com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.ID)) {
            List<com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.WaypointOwner> owners =
                filtered.waypoints().stream()
                    .map(wp -> new com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.WaypointOwner(
                        wp.id(), wp.creatorUuid(), wp.creatorName()))
                    .toList();
            ServerPlayNetworking.send(player,
                new com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload(owners));
        }
    }

    /** Sends the server's current policy to one player, resolved for that player. */
    private static void sendServerPolicy(ServerPlayer player) {
        if (!ServerPlayNetworking.canSend(player, com.runterya.worldmap.network.ServerPolicyPayload.ID)) {
            return;
        }
        WorldMapServerConfig config = WorldMapServerConfig.get();
        WorldMapServerConfig.DimensionSettings fallback = config.resolve("");
        boolean operator = isOperator(player);
        List<com.runterya.worldmap.network.ServerPolicyPayload.DimensionPolicy> dimensions =
            config.overriddenDimensions().entrySet().stream()
                .map(entry -> new com.runterya.worldmap.network.ServerPolicyPayload.DimensionPolicy(
                    entry.getKey(),
                    entry.getValue().shareMap(),
                    entry.getValue().shareWaypoints(),
                    entry.getValue().waypointEditPolicy()))
                .toList();
        ServerPlayNetworking.send(player, new com.runterya.worldmap.network.ServerPolicyPayload(
            fallback.shareMap(), fallback.shareWaypoints(), operator,
            fallback.waypointEditPolicy(), dimensions));
    }

    /** Re-sends the policy to everyone, used after {@code /wmap reload}. */
    public static void refreshServerPolicies(MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!MODDED_PLAYERS.contains(player.getUUID())) continue;
            sendServerPolicy(player);
            sendGlobalWaypoints(player, new SyncGlobalWaypointsPayload(new ArrayList<>(globalWaypoints)));
        }
    }

    /**
     * Send already known map data for newly visible chunks. Clients report freshly
     * loaded chunks after extracting them with their vanilla client resources.
     */
    private static void enqueuePlayerView(ServerPlayer player, ChunkTrackingView oldView, ChunkTrackingView newView) {
        if (!WorldMapServerConfig.settingsFor(player.level().dimension().identifier().toString()).shareMap()) {
            return;
        }
        MapSyncTransfer transfer = mapTransfers.computeIfAbsent(player.getUUID(), ignored -> new MapSyncTransfer());
        List<SyncChunk> nearby = new ArrayList<>();
        ChunkTrackingView.difference(oldView, newView,
            chunkPos -> {
                int cx = chunkPos.getMinBlockX() >> 4;
                int cz = chunkPos.getMinBlockZ() >> 4;
                String dimension = player.level().dimension().identifier().toString();
                java.util.List<String> mapDimensions;
                if (LayeredDimensions.contains(player.level())) {
                    int centerLayerY = NetherMapView.getPlayerLayerY(dimension, player.blockPosition().getY(),
                        player.level().getMinY(), player.level().getMaxY());
                    java.util.LinkedHashSet<String> nearbyLayerDimensions = new java.util.LinkedHashSet<>();
                    nearbyLayerDimensions.add(NetherMapView.BEDROCK_SURFACE.storageDimension(dimension));
                    for (int offset : new int[] {0, -1, 1, -2, 2, -3, 3}) {
                        int layerY = NetherMapView.getNearbyPlayerLayerY(dimension, centerLayerY, offset,
                            player.level().getMinY(), player.level().getMaxY());
                        nearbyLayerDimensions.add(NetherMapView.CAVE_LAYER.storageDimension(dimension, layerY));
                    }
                    mapDimensions = java.util.List.copyOf(nearbyLayerDimensions);
                } else {
                    mapDimensions = java.util.List.of(NetherMapView.BEDROCK_SURFACE.storageDimension(dimension));
                }
                for (String mapDimension : mapDimensions) {
                    nearby.add(new SyncChunk(mapDimension, cx, cz));
                }

            },
            chunkPos -> {}
        );
        nearby.sort(Comparator.<SyncChunk>comparingInt(chunk -> mapDimensionPriority(chunk.dimension(),
                player.level().dimension().identifier().toString(),
                NetherMapView.getPlayerLayerY(player.level().dimension().identifier().toString(),
                    player.blockPosition().getY(), player.level().getMinY(), player.level().getMaxY())))
            .thenComparingLong(chunk -> squaredDistance(chunk.chunkX(), chunk.chunkZ(),
                player.chunkPosition().x(), player.chunkPosition().z())));
        transfer.addFirst(nearby);
    }

    private static int mapDimensionPriority(String mapDimension, String currentDimension, int playerLayerY) {
        if (!currentDimension.equals(NetherMapView.gameDimension(mapDimension))) return 1;
        int layerY = NetherMapView.getCaveLayerY(mapDimension);
        if (layerY == playerLayerY) return 0;
        if (layerY == Integer.MIN_VALUE) return 1;
        return 2 + Math.abs(layerY - playerLayerY) / NetherMapView.CAVE_LAYER_STEP;
    }

    private static long squaredDistance(int chunkX, int chunkZ, int playerChunkX, int playerChunkZ) {
        long dx = (long) chunkX - playerChunkX;
        long dz = (long) chunkZ - playerChunkZ;
        return dx * dx + dz * dz;
    }

    private static void sendDiscoveredMaps(MinecraftServer server, ServerPlayer player) {
        MapStorage activeStorage = storage;
        if (activeStorage == null) return;
        MapSyncTransfer transfer = mapTransfers.computeIfAbsent(player.getUUID(), ignored -> new MapSyncTransfer());
        String dimension = player.level().dimension().identifier().toString();
        int playerChunkX = player.chunkPosition().x();
        int playerChunkZ = player.chunkPosition().z();
        int playerLayerY = LayeredDimensions.contains(player.level())
            ? NetherMapView.getPlayerLayerY(dimension, player.blockPosition().getY(),
                player.level().getMinY(), player.level().getMaxY())
            : Integer.MIN_VALUE;
        // Only the area around the player is pushed on join; the rest is asked for as the map
        // scrolls. The radius and sharing flag come from the server config and can differ per
        // dimension, so each chunk is measured against its own dimension's radius.
        ioExecutor.submit(() -> {
            List<SyncChunk> discovered = activeStorage.getDiscoveredChunkPositions().stream()
                .map(chunk -> new SyncChunk(chunk.dimension(), chunk.chunkX(), chunk.chunkZ()))
                .filter(chunk -> {
                    WorldMapServerConfig.DimensionSettings chunkSettings =
                        WorldMapServerConfig.settingsFor(chunk.dimension());
                    if (!chunkSettings.shareMap()) return false;
                    long radius = chunkSettings.joinSyncRadiusChunks();
                    return squaredDistance(chunk.chunkX(), chunk.chunkZ(),
                        playerChunkX, playerChunkZ) <= radius * radius;
                })
                .sorted(Comparator.comparingInt((SyncChunk chunk) -> mapDimensionPriority(
                        chunk.dimension(), dimension, playerLayerY))
                    .thenComparingLong(chunk -> squaredDistance(chunk.chunkX(), chunk.chunkZ(), playerChunkX, playerChunkZ)))
                .toList();
            server.execute(() -> {
                if (storage == activeStorage && MODDED_PLAYERS.contains(player.getUUID())) {
                    transfer.addLast(discovered);
                }
            });
        });
    }

    private static void processMapTransfers(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!MODDED_PLAYERS.contains(player.getUUID())) continue;
            MapSyncTransfer transfer = mapTransfers.get(player.getUUID());
            if (transfer == null) continue;
            // Keep the join-time backlog moving while nearby chunks remain at
            // the front of the transfer queue.
            for (MapUpdatePayload payload : transfer.drain(32)) {
                ServerPlayNetworking.send(player, payload);
            }
            List<SyncChunk> batch = transfer.takeBatch(64);
            if (batch.isEmpty()) continue;
            MapStorage activeStorage = storage;
            ioExecutor.submit(() -> {
                List<MapUpdatePayload> payloads = new ArrayList<>(batch.size());
                for (SyncChunk chunk : batch) {
                    DimensionChunkKey key = new DimensionChunkKey(chunk.dimension(), chunkKey(chunk.chunkX(), chunk.chunkZ()));
                    int[] colors = clientTintedChunks.get(key);
                    if (colors == null && activeStorage != null) {
                        colors = activeStorage.getChunk(chunk.dimension(), chunk.chunkX(), chunk.chunkZ());
                    }
                    if (colors == null) continue;
                    Set<UUID> explorers = activeStorage == null ? Set.of()
                        : activeStorage.getExplorers(chunk.dimension(), chunk.chunkX(), chunk.chunkZ());
                    payloads.add(new MapUpdatePayload(chunk.dimension(), chunk.chunkX(), chunk.chunkZ(),
                        colors.clone(), List.copyOf(explorers)));
                }
                server.execute(() -> {
                    if (storage == activeStorage && MODDED_PLAYERS.contains(player.getUUID())) {
                        transfer.completeBatch(batch, payloads);
                    } else {
                        transfer.completeBatch(batch, List.of());
                    }
                });
            });
        }
    }

    private static void loadGlobalWaypoints() {
        if (globalWaypointsFile != null && globalWaypointsFile.exists()) {
            try {
                Type listType = new TypeToken<ArrayList<SyncGlobalWaypointsPayload.GlobalWaypoint>>(){}.getType();
                List<SyncGlobalWaypointsPayload.GlobalWaypoint> loaded = GSON.fromJson(
                    Files.readString(globalWaypointsFile.toPath(), StandardCharsets.UTF_8), listType);
                if (loaded != null) {
                    globalWaypoints.clear();
                    boolean migrated = false;
                    for (SyncGlobalWaypointsPayload.GlobalWaypoint wp : loaded) {
                        String id = wp.id();
                        if (id == null || id.isEmpty()) {
                            id = UUID.randomUUID().toString();
                            migrated = true;
                        }
                        if (wp.category() == null || wp.note() == null) migrated = true;
                        globalWaypoints.add(new SyncGlobalWaypointsPayload.GlobalWaypoint(
                            id, wp.name(), wp.x(), wp.y(), wp.z(), wp.color(), wp.dimension(), wp.icon(),
                            wp.category(), wp.note(), wp.creatorUuid(), wp.creatorName()
                        ));
                    }
                    if (migrated) saveGlobalWaypoints();
                }
            } catch (Exception e) {
                WorldMapMod.LOGGER.warn("Could not read server global waypoints from {}", globalWaypointsFile, e);
            }
        }
    }

    private static void saveGlobalWaypoints() {
        if (globalWaypointsFile == null) return;
        try {
            SafeFiles.writeStringAtomically(globalWaypointsFile.toPath(), GSON.toJson(globalWaypoints));
        } catch (Exception e) {
            WorldMapMod.LOGGER.warn("Could not save server global waypoints to {}", globalWaypointsFile, e);
        }
    }

    private static void tick(MinecraftServer server) {
        processMapTransfers(server);
        if (++tickCount >= 20) {
            tickCount = 0;
            MapStorage activeStorage = storage;
            if (activeStorage != null) ioExecutor.submit(activeStorage::flushPending);
            if (MODDED_PLAYERS.isEmpty()) return;

            List<PlayerPosPayload.PlayerPos> positions = new ArrayList<>();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (MODDED_PLAYERS.contains(player.getUUID())) {
                    positions.add(new PlayerPosPayload.PlayerPos(
                        player.getUUID(), player.getX(), player.getZ(), player.getYRot(), player.getName().getString(),
                        player.level().dimension().identifier().toString()
                    ));
                }
            }

            if (!positions.isEmpty()) {
                PlayerPosPayload payload = new PlayerPosPayload(positions);
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (!MODDED_PLAYERS.contains(player.getUUID())) continue;

                    ServerPlayNetworking.send(player, payload);

                    // Detect chunk view change and enqueue new chunks
                    ChunkTrackingView currentView = player.getChunkTrackingView();
                    ChunkTrackingView previousView = lastChunkView.getOrDefault(player.getUUID(), ChunkTrackingView.EMPTY);
                    String currentDimension = player.level().dimension().identifier().toString();
                    String previousDimension = lastPlayerDimension.get(player.getUUID());
                    if (!currentDimension.equals(previousDimension)) {
                        enqueuePlayerView(player, ChunkTrackingView.EMPTY, currentView);
                    } else if (currentView != previousView) {
                        enqueuePlayerView(player, previousView, currentView);
                    }
                    if (currentView != previousView || !currentDimension.equals(previousDimension)) {
                        lastChunkView.put(player.getUUID(), currentView);
                        lastPlayerDimension.put(player.getUUID(), currentDimension);
                    }
                }
            }
        }
    }

    public static void broadcastMapUpdate(MinecraftServer server, String dimension, int chunkX, int chunkZ, int[] colors,
                                          Set<UUID> explorers) {
        if (MODDED_PLAYERS.isEmpty()) return;
        if (!WorldMapServerConfig.settingsFor(dimension).shareMap()) return;
        MapUpdatePayload payload = new MapUpdatePayload(dimension, chunkX, chunkZ, colors, List.copyOf(explorers));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!MODDED_PLAYERS.contains(player.getUUID())) continue;
            // Only live-stream changes near a player. Everything else is already on disk and the
            // player receives it when they next join, so a busy server does not fan every chunk
            // out to every player, including ones in another dimension.
            if (!isNearby(player, dimension, chunkX, chunkZ)) continue;
            MapSyncTransfer transfer = mapTransfers.get(player.getUUID());
            if (transfer == null || !transfer.promoteUpdate(payload)) {
                ServerPlayNetworking.send(player, payload);
            }
        }
    }

    private static boolean isNearby(ServerPlayer player, String dimension, int chunkX, int chunkZ) {
        String playerDimension = player.level().dimension().identifier().toString();
        // Layered dimensions are stored under keys such as "minecraft:the_nether#worldmap:...",
        // so compare the game dimension or a cave layer would never receive live updates.
        if (!playerDimension.equals(NetherMapView.gameDimension(dimension))) return false;
        int maxDistance = WorldMapServerConfig.settingsFor(dimension).liveUpdateDistanceChunks();
        long dx = (long) player.chunkPosition().x() - chunkX;
        long dz = (long) player.chunkPosition().z() - chunkZ;
        return dx * dx + dz * dz <= (long) maxDistance * maxDistance;
    }
}

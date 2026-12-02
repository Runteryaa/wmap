package com.runterya.worldmap.client;

import com.runterya.worldmap.WorldMapConfig;
import com.runterya.worldmap.backend.NetherMapView;
import com.runterya.worldmap.backend.LayeredDimensions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import com.mojang.blaze3d.platform.NativeImage;
import java.util.Map;
import com.runterya.worldmap.network.PlayerPosPayload.PlayerPos;
import java.util.List;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.Arrays;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import com.runterya.worldmap.network.MapColorReportPayload;

public class ClientMapManager {
    private static final Map<String, Map<ChunkPos, RegionTexture>> regionsByDimension = new ConcurrentHashMap<>();
    /** Regions that have map data, even while their texture is evicted. */
    private static final Set<DimensionRegionKey> regionsWithData = ConcurrentHashMap.newKeySet();
    /**
     * Region textures are a cache over the received map data. The limit comes from
     * {@link ClientMemoryBudget}; each texture holds a 512x512 image plus its GPU copy.
     */
    private static long regionUseClock = 0L;
    /** Viewport that region textures were last built for, and whether new data invalidated it. */
    private static String lastViewportKey;
    /** Written by the loader thread when it only marks regions, so it must be visible. */
    private static volatile boolean regionsDirty = true;
    private static List<PlayerPos> otherPlayers = Collections.emptyList();
    private static final Queue<LevelChunk> pendingChunks = new ConcurrentLinkedQueue<>();
    private static final Set<LevelChunk> pendingChunkSet = ConcurrentHashMap.newKeySet();
    /** Chunks that loaded before the server handshake can be re-reported on join. */
    private static final Map<Long, LevelChunk> loadedChunks = new ConcurrentHashMap<>();
    /** Chunks resolved from this client's actual loaded world and tint resources. */
    private static final Set<DimensionChunkKey> locallyResolvedChunks = ConcurrentHashMap.newKeySet();
    /**
     * Chunks that already have colors extracted this session, keyed by position only.
     * A chunk that is still waiting in the extraction queue has no colors yet, so there is
     * nothing for its neighbours to correct: skipping it avoids extracting every chunk up to
     * nine times while a world streams in.
     */
    private static final Set<Long> extractedChunkKeys = ConcurrentHashMap.newKeySet();
    /**
     * Regions already asked from the server. The server answers with the chunks it has, so asking
     * again for the same region is pointless; a region that has no shared data just stays empty.
     */
    private static final Set<DimensionRegionKey> serverRequestedRegions = ConcurrentHashMap.newKeySet();
    private static long lastServerRegionRequestMillis;
    private static final int MAX_REGIONS_PER_REQUEST = 24;
    private static final long SERVER_REGION_REQUEST_INTERVAL_MILLIS = 250L;
    /**
     * Map colors per chunk. This is a bounded cache over the data on disk: an evicted chunk is
     * requested from {@link ClientMapStorage} again when a region that contains it is rebuilt.
     */
    private static final Map<DimensionChunkKey, ChunkData> chunkData =
        new java.util.LinkedHashMap<>(4096, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<DimensionChunkKey, ChunkData> eldest) {
                if (size() <= ClientMemoryBudget.maxCachedChunks()) return false;
                // Keep the "locally resolved" marker in sync so it cannot grow forever either.
                locallyResolvedChunks.remove(eldest.getKey());
                return true;
            }
        };
    /**
     * Last colors sent to the server. Only used to suppress duplicate reports, so the oldest
     * entries can be dropped; a dropped chunk is simply reported again if it changes.
     */
    private static final int MAX_REPORT_HISTORY = 8192;
    private static final Map<DimensionChunkKey, int[]> lastReportedColors =
        new java.util.LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<DimensionChunkKey, int[]> eldest) {
                return size() > MAX_REPORT_HISTORY;
            }
        };
    private static int lastNetherLayerY = Integer.MIN_VALUE;

    private record DimensionChunkKey(String dimension, long chunkKey) {}
    private record DimensionRegionKey(String dimension, long regionKey) {}
    private record ChunkData(int[] colors, Set<UUID> explorers) {}
    public record UpdateResult(boolean colorsChanged, boolean explorersChanged, boolean serverColorsApplied) {}

    /** Clear all in-memory map data (call on world disconnect). */
    public static void clear() {
        regionsByDimension.values().forEach(regions -> regions.values().forEach(RegionTexture::close));
        regionsByDimension.clear();
        regionsWithData.clear();
        regionUseClock = 0L;
        otherPlayers = Collections.emptyList();
        pendingChunks.clear();
        pendingChunkSet.clear();
        locallyResolvedChunks.clear();
        extractedChunkKeys.clear();
        serverRequestedRegions.clear();
        lastServerRegionRequestMillis = 0L;
        chunkData.clear();
        lastReportedColors.clear();
        lastNetherLayerY = Integer.MIN_VALUE;
        lastViewportKey = null;
        regionsDirty = true;
    }

    /** Applies a new memory limit right away instead of waiting for the next eviction. */
    public static void applyMemoryBudget() {
        evictIdleRegions();
        while (chunkData.size() > ClientMemoryBudget.maxCachedChunks()) {
            java.util.Iterator<Map.Entry<DimensionChunkKey, ChunkData>> iterator = chunkData.entrySet().iterator();
            if (!iterator.hasNext()) break;
            locallyResolvedChunks.remove(iterator.next().getKey());
            iterator.remove();
        }
        regionsDirty = true;
    }

    /** Queue a client-loaded chunk for vanilla-tinted map extraction. */
    public static void queueChunk(LevelChunk chunk) {
        loadedChunks.put(chunkKey(chunk.getPos().x(), chunk.getPos().z()), chunk);
        if (pendingChunkSet.add(chunk)) {
            pendingChunks.offer(chunk);
        }
    }

    /**
     * Biome tint sources sample neighboring positions. When a new chunk arrives,
     * re-extract loaded neighbors too so their edge colors no longer use the
     * temporary fallback tint from before this chunk was available.
     *
     * <p>Only neighbors whose colors were already extracted are queued. During a join every
     * loaded chunk is extracted once; without this check each chunk would be queued again by
     * its eight neighbors, multiplying the work by up to nine.
     */
    public static void onChunkLoad(LevelChunk chunk) {
        queueChunk(chunk);
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                long neighborKey = chunkKey(chunkX + dx, chunkZ + dz);
                if (!extractedChunkKeys.contains(neighborKey)) continue;
                LevelChunk neighbor = loadedChunks.get(neighborKey);
                if (neighbor != null && neighbor.getLevel() == chunk.getLevel()) {
                    queueChunk(neighbor);
                }
            }
        }
    }

    /** Remove chunks that leave the client cache. */
    public static void unloadChunk(LevelChunk chunk) {
        loadedChunks.remove(chunkKey(chunk.getPos().x(), chunk.getPos().z()), chunk);
        pendingChunkSet.remove(chunk);
        pendingChunks.remove(chunk);
    }

    /** Re-extract chunks that were already loaded when the server handshake completed. */
    public static void queueLoadedChunks() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) return;
        loadedChunks.entrySet().removeIf(entry -> entry.getValue().getLevel() != minecraft.level);
        for (LevelChunk chunk : loadedChunks.values()) {
            queueChunk(chunk);
        }
    }

    /** Drop tracked chunk references when leaving a world. */
    public static void forgetLoadedChunks() {
        loadedChunks.clear();
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
    }

    /** Time the client may spend extracting map colors per tick before yielding to rendering. */
    private static final long PENDING_EXTRACT_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(3);

    /** Process a small number per tick to avoid freezing while chunks stream in. */
    public static void processPendingChunks(int limit) {
        Minecraft minecraft = Minecraft.getInstance();
        int currentNetherLayerY = minecraft.level != null && minecraft.player != null
            && LayeredDimensions.contains(minecraft.level)
                ? NetherMapView.getPlayerLayerY(minecraft.level.dimension().identifier().toString(),
                    minecraft.player.blockPosition().getY(),
                    minecraft.level.getMinY(), minecraft.level.getMaxY())
                : Integer.MIN_VALUE;
        if (currentNetherLayerY != Integer.MIN_VALUE && lastNetherLayerY != currentNetherLayerY) {
            lastNetherLayerY = currentNetherLayerY;
            // Re-map currently loaded chunks into the newly selected persistent Y layer.
            queueLoadedChunks();
        }
        long deadline = System.nanoTime() + PENDING_EXTRACT_BUDGET_NANOS;
        for (int processed = 0; processed < limit; processed++) {
            LevelChunk chunk = pendingChunks.poll();
            if (chunk == null) return;
            pendingChunkSet.remove(chunk);

            if (minecraft.level == null || chunk.getLevel() != minecraft.level) continue;

            int chunkX = chunk.getPos().x();
            int chunkZ = chunk.getPos().z();
            String dimension = minecraft.level.dimension().identifier().toString();
            boolean inNether = LayeredDimensions.contains(minecraft.level);
            int centerLayerY = inNether && minecraft.player != null
                ? NetherMapView.getPlayerLayerY(dimension, minecraft.player.blockPosition().getY(),
                    minecraft.level.getMinY(), minecraft.level.getMaxY())
                : 40;
            saveChunkView(chunk, NetherMapView.BEDROCK_SURFACE, dimension, 0);
            if (inNether) {
                java.util.Set<Integer> nearbyLayers = new java.util.LinkedHashSet<>();
                for (int offset = -3; offset <= 3; offset++) {
                    nearbyLayers.add(NetherMapView.getNearbyPlayerLayerY(dimension, centerLayerY, offset,
                        minecraft.level.getMinY(), minecraft.level.getMaxY()));
                }
                if (WorldMapConfig.netherMapView() == NetherMapView.CAVE_LAYER) {
                    nearbyLayers.add(WorldMapConfig.selectedNetherLayerY(dimension,
                        minecraft.level.getMinY(), minecraft.level.getMaxY(), centerLayerY));
                }
                for (int layerY : nearbyLayers) {
                    saveChunkView(chunk, NetherMapView.CAVE_LAYER, dimension, layerY);
                }
            }
            if (System.nanoTime() >= deadline) return;
        }
    }

    private static void saveChunkView(LevelChunk chunk, NetherMapView view, String dimension, int layerY) {
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();
        String mapDimension = view == NetherMapView.CAVE_LAYER
            ? view.storageDimension(dimension, layerY)
            : view.storageDimension(dimension);
        extractedChunkKeys.add(chunkKey(chunkX, chunkZ));
        Set<UUID> knownExplorers = getExplorers(mapDimension, chunkX, chunkZ);
        boolean playerKnown = Minecraft.getInstance().player != null
            && knownExplorers.contains(Minecraft.getInstance().player.getUUID());
        int[] colors = ClientMapColorExtractor.extract(chunk, view, layerY);
        UpdateResult result = receiveLocalUpdate(mapDimension, chunkX, chunkZ, colors);
        ClientMapStorage.saveChunk(mapDimension, chunkX, chunkZ, colors,
            getExplorers(mapDimension, chunkX, chunkZ), result.colorsChanged(), result.explorersChanged());

        if (ClientPlayNetworking.canSend(MapColorReportPayload.ID)
            && com.runterya.worldmap.client.waypoint.WaypointManager.sharesMapIn(mapDimension)) {
            DimensionChunkKey key = new DimensionChunkKey(mapDimension, chunkKey(chunkX, chunkZ));
            int[] previousReport = lastReportedColors.put(key, colors.clone());
            // Re-extraction happens whenever a neighbour arrives. Only send the chunk again
            // when its colors really changed, or when the server may not know this player was
            // here yet. Re-uploading every loaded chunk on join used to make joining a server
            // expensive for both sides.
            boolean needsReport = result.colorsChanged() || !playerKnown;
            if (needsReport && (previousReport == null || !Arrays.equals(previousReport, colors))) {
                ClientPlayNetworking.send(new MapColorReportPayload(mapDimension, chunkX, chunkZ, colors));
            }
        }
    }

    public static UpdateResult receiveUpdate(String dimension, int chunkX, int chunkZ, int[] colors, Set<UUID> explorers) {
        DimensionChunkKey key = new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ));
        ChunkData previous = chunkData.get(key);
        ChunkData data = new ChunkData(colors.clone(), Set.copyOf(explorers));
        chunkData.put(key, data);
        boolean colorsChanged = previous == null || !Arrays.equals(previous.colors(), data.colors());
        boolean explorersChanged = previous == null || !previous.explorers().equals(data.explorers());
        boolean wasVisible = previous != null && isVisible(previous.explorers());
        boolean visible = isVisible(data.explorers());
        if (colorsChanged || wasVisible != visible) {
            if (visible) {
                renderChunk(dimension, chunkX, chunkZ, data.colors());
            } else if (wasVisible) {
                renderChunk(dimension, chunkX, chunkZ, new int[256]);
            }
        }
        return new UpdateResult(colorsChanged, explorersChanged, false);
    }

    private static void renderChunk(String dimension, int chunkX, int chunkZ, int[] colors) {
        int regionX = chunkX >> 5;
        int regionZ = chunkZ >> 5;
        ChunkPos regionPos = new ChunkPos(regionX, regionZ);
        regionsWithData.add(new DimensionRegionKey(dimension, regionKey(regionX, regionZ)));

        // Bulk restores and server syncs touch thousands of chunks while the map is closed.
        // Allocating a 512x512 texture for every region they mention would cost a lot of memory
        // and GC time for no visible benefit. The viewport builder creates the tiles that are
        // actually looked at from chunkData, so only paint into a texture that already exists.
        Map<ChunkPos, RegionTexture> regions = regionsByDimension.get(dimension);
        RegionTexture region = regions == null ? null : regions.get(regionPos);
        if (region == null) {
            regionsDirty = true;
            return;
        }
        region.updateChunk(chunkX & 31, chunkZ & 31, colors);
        region.lastUsed = ++regionUseClock;
        regionsDirty = true;
    }

    private static long regionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xffffffffL);
    }

    /**
     * Creates textures for the map regions inside the viewport that have data but were evicted.
     * Region textures are only a cache; {@code chunkData} (and, on a miss, the disk) is the
     * source they are rebuilt from.
     *
     * <p>Called every frame, so the work is skipped while the viewport and the data are
     * unchanged. Scrolling across the map rebuilds only the tiles that scrolled in.
     */
    public static void ensureRegionsForViewport(String dimension, int minRegionX, int maxRegionX,
                                                int minRegionZ, int maxRegionZ) {
        if (!WorldMapConfig.showExploredAreas()) return;
        long columns = (long) maxRegionX - minRegionX + 1;
        long rows = (long) maxRegionZ - minRegionZ + 1;
        // A zoomed-out map can span thousands of regions. Rebuilding all of them at once would
        // spike memory, so only the tiles that already exist are drawn in that case.
        if (columns <= 0 || rows <= 0 || columns * rows > 4096) return;
        String viewportKey = dimension + '|' + minRegionX + '|' + maxRegionX + '|' + minRegionZ + '|' + maxRegionZ;
        if (!regionsDirty && viewportKey.equals(lastViewportKey)) return;
        lastViewportKey = viewportKey;
        regionsDirty = false;

        Map<ChunkPos, RegionTexture> regions = regionsByDimension.get(dimension);
        List<com.runterya.worldmap.network.RegionRequestPayload.Region> missing = null;
        if (serverRequestedRegions.size() > 65536) {
            // A long session panning across a very large server map would keep every region key.
            // Dropping the history only costs a possible duplicate request later on.
            serverRequestedRegions.clear();
        }
        for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
            for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                ChunkPos regionPos = new ChunkPos(regionX, regionZ);
                if (regions != null && regions.containsKey(regionPos)) continue;
                DimensionRegionKey key = new DimensionRegionKey(dimension, regionKey(regionX, regionZ));
                if (!regionsWithData.contains(key)) {
                    // The client has no archive of this area. If the server shares its map, ask
                    // for exactly these regions instead of forcing a full archive transfer.
                    if (missing == null) missing = new java.util.ArrayList<>();
                    if (missing.size() < MAX_REGIONS_PER_REQUEST && serverRequestedRegions.add(key)) {
                        missing.add(new com.runterya.worldmap.network.RegionRequestPayload.Region(regionX, regionZ));
                    }
                    continue;
                }
                createRegionFromData(dimension, regionX, regionZ);
            }
        }
        if (missing != null && !missing.isEmpty()) requestRegionsFromServer(dimension, missing);
    }

    /** Resets per-session request bookkeeping after the server sends a new policy. */
    public static void onServerPolicyChanged() {
        serverRequestedRegions.clear();
        regionsDirty = true;
    }

    /** Sends one throttled region request so panning the map fills in from the server. */
    private static void requestRegionsFromServer(String dimension,
            List<com.runterya.worldmap.network.RegionRequestPayload.Region> regions) {
        // The server shares no map data for this dimension, so asking would only be dropped. The
        // regions stay unmarked so a later /wmap reload can still fill them in.
        if (!com.runterya.worldmap.client.waypoint.WaypointManager.sharesMapIn(dimension)) {
            regions.forEach(region -> serverRequestedRegions.remove(
                new DimensionRegionKey(dimension, regionKey(region.regionX(), region.regionZ()))));
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastServerRegionRequestMillis < SERVER_REGION_REQUEST_INTERVAL_MILLIS) {
            // Dropped: the regions stay unmarked so the next frame asks again.
            regions.forEach(region -> serverRequestedRegions.remove(
                new DimensionRegionKey(dimension, regionKey(region.regionX(), region.regionZ()))));
            return;
        }
        if (!ClientPlayNetworking.canSend(com.runterya.worldmap.network.RegionRequestPayload.ID)) {
            regions.forEach(region -> serverRequestedRegions.remove(
                new DimensionRegionKey(dimension, regionKey(region.regionX(), region.regionZ()))));
            return;
        }
        lastServerRegionRequestMillis = now;
        ClientPlayNetworking.send(new com.runterya.worldmap.network.RegionRequestPayload(dimension, regions));
    }

    /** Rebuilds one region from the chunk cache, requesting missing chunks from disk. */
    private static void createRegionFromData(String dimension, int regionX, int regionZ) {
        Map<ChunkPos, RegionTexture> regions = regionsByDimension.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>());
        RegionTexture region = regions.computeIfAbsent(new ChunkPos(regionX, regionZ),
            key -> new RegionTexture(key, dimension));
        int baseChunkX = regionX * 32;
        int baseChunkZ = regionZ * 32;
        boolean requestedFromDisk = false;
        for (int localZ = 0; localZ < 32; localZ++) {
            for (int localX = 0; localX < 32; localX++) {
                int chunkX = baseChunkX + localX;
                int chunkZ = baseChunkZ + localZ;
                ChunkData data = chunkData.get(new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ)));
                if (data == null) {
                    // Evicted from the cache. Read the whole region back in the background once;
                    // when it arrives, receiveDiskUpdate repaints these chunks into this region.
                    if (!requestedFromDisk) {
                        ClientMapStorage.requestRegion(dimension, regionX, regionZ);
                        requestedFromDisk = true;
                    }
                    continue;
                }
                // Empty image pixels are already transparent, so hidden chunks are skipped.
                if (!isVisible(data.explorers())) continue;
                region.updateChunk(localX, localZ, data.colors());
            }
        }
        region.lastUsed = ++regionUseClock;
    }

    /** Marks a region as used now so the cache keeps recently viewed tiles. */
    public static void touchRegion(RegionTexture region) {
        region.lastUsed = ++regionUseClock;
    }

    /** Drops the least recently used region textures once the cache exceeds its limit. */
    public static void evictIdleRegions() {
        int limit = ClientMemoryBudget.maxRegionTextures();
        int total = 0;
        for (Map<ChunkPos, RegionTexture> regions : regionsByDimension.values()) {
            total += regions.size();
        }
        if (total <= limit) return;
        regionsDirty = true;

        List<RegionTexture> all = new java.util.ArrayList<>(total);
        for (Map<ChunkPos, RegionTexture> regions : regionsByDimension.values()) {
            all.addAll(regions.values());
        }
        all.sort(java.util.Comparator.comparingLong(region -> region.lastUsed));
        int removeCount = total - limit;
        for (int index = 0; index < removeCount && index < all.size(); index++) {
            RegionTexture region = all.get(index);
            Map<ChunkPos, RegionTexture> owner = regionsByDimension.get(region.dimension);
            if (owner == null) continue;
            if (owner.remove(region.regionPos, region)) {
                region.close();
            }
        }
    }

    /** Whether this dimension has any explored map data, even if its textures were evicted. */
    public static boolean hasRegions(String dimension) {
        for (DimensionRegionKey key : regionsWithData) {
            if (key.dimension().equals(dimension)) return true;
        }
        return false;
    }

    /**
     * Records that a region has saved data without reading or drawing it. The join restore uses
     * this to make the whole archive visible to the map right away while only the regions close
     * to the player are actually loaded; the rest are read on demand when the map opens.
     */
    public static void markRegionWithData(String dimension, int regionX, int regionZ) {
        if (regionsWithData.add(new DimensionRegionKey(dimension, regionKey(regionX, regionZ)))) {
            regionsDirty = true;
        }
    }

    /** Apply a locally extracted chunk and protect it from stale network copies. */
    public static UpdateResult receiveLocalUpdate(String dimension, int chunkX, int chunkZ, int[] colors) {
        DimensionChunkKey key = new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ));
        locallyResolvedChunks.add(key);
        Set<UUID> explorers = new java.util.HashSet<>(getExplorers(dimension, chunkX, chunkZ));
        if (Minecraft.getInstance().player != null) explorers.add(Minecraft.getInstance().player.getUUID());
        return receiveUpdate(dimension, chunkX, chunkZ, colors, explorers);
    }

    /**
     * Server data fills unexplored areas, but a loaded chunk's local extraction
     * is newer and must not be replaced by a delayed packet from another source.
     */
    public static UpdateResult receiveServerUpdate(String dimension, int chunkX, int chunkZ, int[] colors) {
        return receiveServerUpdate(dimension, chunkX, chunkZ, colors, Set.of());
    }

    public static UpdateResult receiveServerUpdate(String dimension, int chunkX, int chunkZ, int[] colors, Set<UUID> explorers) {
        DimensionChunkKey key = new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ));
        ChunkData previous = chunkData.get(key);
        Set<UUID> mergedExplorers = new java.util.HashSet<>(previous == null ? Set.of() : previous.explorers());
        mergedExplorers.addAll(explorers);
        boolean useServerColor = !locallyResolvedChunks.contains(key);
        int[] mergedColors = useServerColor || previous == null ? colors : previous.colors();
        UpdateResult applied = receiveUpdate(dimension, chunkX, chunkZ, mergedColors, mergedExplorers);
        return new UpdateResult(applied.colorsChanged(), applied.explorersChanged(), useServerColor);
    }

    /**
     * Restore a persisted local entry without replacing data already resolved
     * from the live client world or received from the server during this join.
     */
    public static UpdateResult receiveDiskUpdate(String dimension, int chunkX, int chunkZ,
                                                 int[] colors, Set<UUID> explorers) {
        DimensionChunkKey key = new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ));
        if (chunkData.containsKey(key)) {
            return new UpdateResult(false, false, false);
        }
        return receiveUpdate(dimension, chunkX, chunkZ, colors, explorers);
    }

    public static Set<UUID> getExplorers(String dimension, int chunkX, int chunkZ) {
        ChunkData data = chunkData.get(new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ)));
        return data == null ? Set.of() : data.explorers();
    }

    public static int[] getChunkColors(String dimension, int chunkX, int chunkZ) {
        ChunkData data = chunkData.get(new DimensionChunkKey(dimension, chunkKey(chunkX, chunkZ)));
        return data == null ? null : data.colors();
    }

    /**
     * Rebuilds the visible map after a display setting changed (layer filter, explored areas
     * toggle). Only the textures are dropped; the next frame recreates just the viewport, so a
     * layer switch no longer builds a texture for every chunk the client has ever seen.
     */
    public static void refreshLayer() {
        regionsByDimension.values().forEach(regions -> regions.values().forEach(RegionTexture::close));
        regionsByDimension.clear();
        lastViewportKey = null;
        regionsDirty = true;
    }

    private static boolean isVisible(Set<UUID> explorers) {
        if (!WorldMapConfig.showExploredAreas()) return false;
        return switch (WorldMapConfig.mapLayer()) {
            case MY_EXPLORED -> Minecraft.getInstance().player == null
                || explorers.contains(Minecraft.getInstance().player.getUUID());
            case OTHERS_EXPLORED -> Minecraft.getInstance().player == null
                || explorers.stream().anyMatch(id -> !id.equals(Minecraft.getInstance().player.getUUID()));
            case ALL -> true;
            case SELECTED_PLAYER -> {
                try {
                    yield explorers.contains(UUID.fromString(WorldMapConfig.selectedExplorerUuid()));
                } catch (IllegalArgumentException exception) {
                    yield false;
                }
            }
        };
    }

    public static void updatePlayerPositions(List<PlayerPos> positions) {
        otherPlayers = positions;
    }

    public static List<PlayerPos> getOtherPlayers() {
        return otherPlayers;
    }

    public static Set<String> getKnownDimensions() {
        Set<String> dimensions = new java.util.LinkedHashSet<>(regionsByDimension.keySet());
        // Marked regions count too: a restored archive no longer has a texture for every tile.
        for (DimensionRegionKey key : regionsWithData) dimensions.add(key.dimension());
        for (PlayerPos player : otherPlayers) dimensions.add(player.dimension());
        return Set.copyOf(dimensions);
    }

    public static Map<ChunkPos, RegionTexture> getRegions(String dimension) {
        return regionsByDimension.getOrDefault(dimension, Collections.emptyMap());
    }

    public static RegionTexture getRegion(String dimension, int regionX, int regionZ) {
        return getRegions(dimension).get(new ChunkPos(regionX, regionZ));
    }

    public static class RegionTexture {
        private final ChunkPos regionPos;
        private final String dimension;
        private final int rx;
        private final int rz;
        private final String textureDimensionKey;
        private final NativeImage image;
        private DynamicTexture texture;
        private Identifier textureLocation;
        private boolean isDirty = false;
        private long lastUsed = 0L;

        public RegionTexture(ChunkPos regionPos, String dimension) {
            this.regionPos = regionPos;
            this.dimension = dimension;
            this.rx = regionPos.getMinBlockX() >> 4;
            this.rz = regionPos.getMinBlockZ() >> 4;
            this.textureDimensionKey = java.util.UUID.nameUUIDFromBytes(dimension.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "");
            this.image = new NativeImage(NativeImage.Format.RGBA, 512, 512, true);
        }

        public void updateChunk(int localChunkX, int localChunkZ, int[] colors) {
            int startX = localChunkX * 16;
            int startZ = localChunkZ * 16;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int argb = colors[z * 16 + x];
                    int a = (argb >> 24) & 0xFF;
                    
                    // Preserve transparent holes in fixed-height Nether slices;
                    // ordinary surface map pixels already carry opaque alpha.
                    this.image.setPixel(startX + x, startZ + z, (a << 24) | (argb & 0xFFFFFF));
                }
            }
            this.isDirty = true;
        }

        public Identifier getTextureLocation() {
            if (this.texture == null) {
                this.texture = new DynamicTexture(() -> "worldmap_region", this.image);
                this.textureLocation = Identifier.fromNamespaceAndPath(
                    "worldmap", "region_" + textureDimensionKey + "_" + rx + "_" + rz
                );
                Minecraft.getInstance().getTextureManager().register(this.textureLocation, this.texture);
            }
            if (this.isDirty) {
                this.texture.upload();
                this.isDirty = false;
            }
            return this.textureLocation;
        }

        public void close() {
            if (this.texture != null) {
                // Freeing the texture only drops the GPU copy; the texture manager keeps the
                // registration. Turning the mod off would leave that entry pointing at a closed
                // texture, so the registration is released first.
                if (this.textureLocation != null) {
                    Minecraft.getInstance().getTextureManager().release(this.textureLocation);
                }
                this.texture.close();
            } else {
                this.image.close();
            }
        }
    }
}

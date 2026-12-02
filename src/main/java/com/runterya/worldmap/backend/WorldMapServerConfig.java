package com.runterya.worldmap.backend;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.runterya.worldmap.WorldMapMod;
import com.runterya.worldmap.util.SafeFiles;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Server-wide settings for the map and the shared waypoint list.
 *
 * <p>The file is {@code config/worldmap.json}, the same file the client reads, so a client and a
 * server that share a directory keep their settings side by side. Server settings are ignored by
 * the client and client settings are ignored here.
 *
 * <p>All map and waypoint settings can be overridden per dimension under {@code dimensions}. Keys
 * there are Minecraft dimension ids, so modded dimensions work the same way as vanilla ones:
 *
 * <pre>{@code
 * {
 *   "shareWaypoints": true,
 *   "waypointEditPolicy": "ANYONE",
 *   "dimensions": {
 *     "minecraft:the_nether": { "joinSyncRadiusChunks": 256 },
 *     "some_mod:custom_dimension": { "shareWaypoints": false }
 *   }
 * }
 * }</pre>
 *
 * <p>The abuse limits (reports and edits per second) stay global. They are per-player protection,
 * so letting them differ per dimension would only make a broken client louder somewhere else.
 */
public final class WorldMapServerConfig {
    public enum WaypointEditPolicy {
        /** Anyone on the server may edit and delete shared waypoints. */
        ANYONE,
        /** Only the player who created a waypoint may edit or delete it. */
        CREATOR_ONLY,
        /** Only operators (and the singleplayer owner) may edit or delete shared waypoints. */
        OPERATORS_ONLY
    }

    /** Settings resolved for one dimension, with the per-dimension overrides applied. */
    public record DimensionSettings(
        boolean shareMap,
        boolean shareWaypoints,
        WaypointEditPolicy waypointEditPolicy,
        int joinSyncRadiusChunks,
        int liveUpdateDistanceChunks
    ) {}

    /** A per-dimension override. A null field inherits the server-wide value. */
    private record Overrides(
        Boolean shareMap,
        Boolean shareWaypoints,
        WaypointEditPolicy waypointEditPolicy,
        Integer joinSyncRadiusChunks,
        Integer liveUpdateDistanceChunks
    ) {}

    public static final int DEFAULT_JOIN_SYNC_RADIUS_CHUNKS = 512;
    public static final int DEFAULT_LIVE_UPDATE_DISTANCE_CHUNKS = 128;
    public static final int DEFAULT_MAX_CHUNK_REPORTS_PER_SECOND = 200;
    public static final int DEFAULT_MAX_WAYPOINT_EDITS_PER_MINUTE = 60;
    public static final int DEFAULT_MAX_REGION_REQUESTS_PER_SECOND = 8;
    public static final int DEFAULT_MAX_GLOBAL_WAYPOINTS = 100_000;

    /** Sanity bounds so a typo in the file cannot turn a limit off or make it meaningless. */
    private static final int MAX_JOIN_SYNC_RADIUS = 8192;
    private static final int MAX_LIVE_UPDATE_DISTANCE = 1024;
    private static final int MAX_RATE_LIMIT = 10_000;
    private static final int MAX_WAYPOINT_LIMIT = 100_000;
    private static final int MAX_DIMENSION_ENTRIES = 256;
    private static final int MAX_DIMENSION_ID_LENGTH = 128;
    private static final String FILE_NAME = "worldmap.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static volatile WorldMapServerConfig current = new WorldMapServerConfig();

    private boolean shareMap = true;
    private boolean shareWaypoints = true;
    private WaypointEditPolicy waypointEditPolicy = WaypointEditPolicy.ANYONE;
    private int joinSyncRadiusChunks = DEFAULT_JOIN_SYNC_RADIUS_CHUNKS;
    private int liveUpdateDistanceChunks = DEFAULT_LIVE_UPDATE_DISTANCE_CHUNKS;
    private int maxChunkReportsPerSecond = DEFAULT_MAX_CHUNK_REPORTS_PER_SECOND;
    private int maxWaypointEditsPerMinute = DEFAULT_MAX_WAYPOINT_EDITS_PER_MINUTE;
    private int maxRegionRequestsPerSecond = DEFAULT_MAX_REGION_REQUESTS_PER_SECOND;
    private int maxGlobalWaypoints = DEFAULT_MAX_GLOBAL_WAYPOINTS;
    private Map<String, Overrides> dimensionOverrides = new LinkedHashMap<>();

    private WorldMapServerConfig() {}

    public static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    /** Reads the config file, writing the defaults on first run. Never throws. */
    public static void load() {
        Path file = configFile();
        if (!Files.exists(file)) {
            WorldMapServerConfig defaults = new WorldMapServerConfig();
            current = defaults;
            writeDefaults(file, defaults);
            return;
        }
        try {
            current = parse(Files.readString(file, StandardCharsets.UTF_8));
            WorldMapMod.LOGGER.info("Loaded WorldMap server settings from {}", file);
        } catch (Exception exception) {
            WorldMapMod.LOGGER.warn("Could not read {}; keeping the default server settings. {}",
                file, exception.getMessage());
            current = new WorldMapServerConfig();
        }
    }

    /** Re-reads the file, used by {@code /wmap reload}. */
    public static void reload() {
        load();
    }

    public static WorldMapServerConfig get() {
        return current;
    }

    /** Resolved settings for a dimension, accepting both game and storage dimension ids. */
    public static DimensionSettings settingsFor(String dimension) {
        return current.settingsForDimension(dimension);
    }

    /** Instance form of {@link #settingsFor(String)}; storage keys are normalised here. */
    public DimensionSettings settingsForDimension(String dimension) {
        String gameDimension = dimension == null ? "" : NetherMapView.gameDimension(dimension);
        return resolve(gameDimension);
    }

    /** Settings for the dimension a player is standing in, given its storage key. */
    public DimensionSettings resolve(String gameDimension) {
        Overrides override = dimensionOverrides.get(gameDimension);
        if (override == null) {
            return new DimensionSettings(shareMap, shareWaypoints, waypointEditPolicy,
                joinSyncRadiusChunks, liveUpdateDistanceChunks);
        }
        return new DimensionSettings(
            override.shareMap != null ? override.shareMap : shareMap,
            override.shareWaypoints != null ? override.shareWaypoints : shareWaypoints,
            override.waypointEditPolicy != null ? override.waypointEditPolicy : waypointEditPolicy,
            override.joinSyncRadiusChunks != null ? override.joinSyncRadiusChunks : joinSyncRadiusChunks,
            override.liveUpdateDistanceChunks != null
                ? override.liveUpdateDistanceChunks : liveUpdateDistanceChunks
        );
    }

    public boolean shareMap() {
        return shareMap;
    }

    public boolean shareWaypoints() {
        return shareWaypoints;
    }

    public WaypointEditPolicy waypointEditPolicy() {
        return waypointEditPolicy;
    }

    public int joinSyncRadiusChunks() {
        return joinSyncRadiusChunks;
    }

    public int liveUpdateDistanceChunks() {
        return liveUpdateDistanceChunks;
    }

    public int maxChunkReportsPerSecond() {
        return maxChunkReportsPerSecond;
    }

    public int maxWaypointEditsPerMinute() {
        return maxWaypointEditsPerMinute;
    }

    public int maxRegionRequestsPerSecond() {
        return maxRegionRequestsPerSecond;
    }

    public int maxGlobalWaypoints() {
        return maxGlobalWaypoints;
    }

    /** Resolved settings for every dimension that has an override, keyed by dimension id. */
    public Map<String, DimensionSettings> overriddenDimensions() {
        Map<String, DimensionSettings> resolved = new LinkedHashMap<>();
        for (String dimension : dimensionOverrides.keySet()) {
            resolved.put(dimension, resolve(dimension));
        }
        return Map.copyOf(resolved);
    }

    // ---------------------------------------------------------------------------------------------
    // Parsing
    // ---------------------------------------------------------------------------------------------

    static WorldMapServerConfig parse(String json) {
        JsonElement root = JsonParser.parseString(json);
        if (!root.isJsonObject()) {
            throw new IllegalArgumentException("the root of " + FILE_NAME + " must be an object");
        }
        return parse(root.getAsJsonObject());
    }

    static WorldMapServerConfig parse(JsonObject object) {
        WorldMapServerConfig config = new WorldMapServerConfig();
        config.shareMap = readBoolean(object, "shareMap", config.shareMap);
        config.shareWaypoints = readBoolean(object, "shareWaypoints", config.shareWaypoints);
        config.waypointEditPolicy = readPolicy(object, "waypointEditPolicy", config.waypointEditPolicy);
        config.joinSyncRadiusChunks = readInt(object, "joinSyncRadiusChunks",
            config.joinSyncRadiusChunks, 0, MAX_JOIN_SYNC_RADIUS);
        config.liveUpdateDistanceChunks = readInt(object, "liveUpdateDistanceChunks",
            config.liveUpdateDistanceChunks, 0, MAX_LIVE_UPDATE_DISTANCE);
        config.maxChunkReportsPerSecond = readInt(object, "maxChunkReportsPerSecond",
            config.maxChunkReportsPerSecond, 0, MAX_RATE_LIMIT);
        config.maxWaypointEditsPerMinute = readInt(object, "maxWaypointEditsPerMinute",
            config.maxWaypointEditsPerMinute, 0, MAX_RATE_LIMIT);
        config.maxRegionRequestsPerSecond = readInt(object, "maxRegionRequestsPerSecond",
            config.maxRegionRequestsPerSecond, 0, MAX_RATE_LIMIT);
        config.maxGlobalWaypoints = readInt(object, "maxGlobalWaypoints",
            config.maxGlobalWaypoints, 0, MAX_WAYPOINT_LIMIT);

        JsonElement dimensions = object.get("dimensions");
        if (dimensions != null && !dimensions.isJsonNull()) {
            if (!dimensions.isJsonObject()) {
                throw new IllegalArgumentException("dimensions must be an object keyed by dimension id");
            }
            for (Map.Entry<String, JsonElement> entry : dimensions.getAsJsonObject().entrySet()) {
                if (config.dimensionOverrides.size() >= MAX_DIMENSION_ENTRIES) {
                    WorldMapMod.LOGGER.warn("Ignoring the dimension overrides past the first {} entries",
                        MAX_DIMENSION_ENTRIES);
                    break;
                }
                String dimension = normalizeDimension(entry.getKey());
                if (dimension.isEmpty() || dimension.length() > MAX_DIMENSION_ID_LENGTH) {
                    continue;
                }
                if (!entry.getValue().isJsonObject()) {
                    throw new IllegalArgumentException("dimensions." + entry.getKey() + " must be an object");
                }
                config.dimensionOverrides.put(dimension, parseOverrides(entry.getValue().getAsJsonObject()));
            }
        }
        return config;
    }

    private static Overrides parseOverrides(JsonObject object) {
        return new Overrides(
            readBooleanOrNull(object, "shareMap"),
            readBooleanOrNull(object, "shareWaypoints"),
            readPolicyOrNull(object, "waypointEditPolicy"),
            readIntOrNull(object, "joinSyncRadiusChunks", 0, MAX_JOIN_SYNC_RADIUS),
            readIntOrNull(object, "liveUpdateDistanceChunks", 0, MAX_LIVE_UPDATE_DISTANCE)
        );
    }

    /** Storage keys such as {@code minecraft:the_nether#worldmap:nether_cave_y_40_v1} map back. */
    private static String normalizeDimension(String dimension) {
        if (dimension == null) return "";
        String trimmed = dimension.trim();
        if (trimmed.isEmpty()) return "";
        return NetherMapView.gameDimension(trimmed);
    }

    private static boolean readBoolean(JsonObject object, String key, boolean fallback) {
        Boolean value = readBooleanOrNull(object, key);
        return value == null ? fallback : value;
    }

    private static Boolean readBooleanOrNull(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) return null;
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(key + " must be true or false");
        }
        return element.getAsBoolean();
    }

    private static int readInt(JsonObject object, String key, int fallback, int min, int max) {
        Integer value = readIntOrNull(object, key, min, max);
        return value == null ? fallback : value;
    }

    private static Integer readIntOrNull(JsonObject object, String key, int min, int max) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) return null;
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(key + " must be a number");
        }
        return clamp(element.getAsInt(), min, max);
    }

    private static WaypointEditPolicy readPolicy(JsonObject object, String key,
            WaypointEditPolicy fallback) {
        WaypointEditPolicy value = readPolicyOrNull(object, key);
        return value == null ? fallback : value;
    }

    private static WaypointEditPolicy readPolicyOrNull(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) return null;
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key
                + " must be one of ANYONE, CREATOR_ONLY or OPERATORS_ONLY");
        }
        String value = element.getAsString().trim().toUpperCase(Locale.ROOT);
        try {
            return WaypointEditPolicy.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(key
                + " must be one of ANYONE, CREATOR_ONLY or OPERATORS_ONLY, not '" + element.getAsString() + "'");
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ---------------------------------------------------------------------------------------------
    // Writing
    // ---------------------------------------------------------------------------------------------

    private static void writeDefaults(Path file, WorldMapServerConfig config) {
        try {
            SafeFiles.writeStringAtomically(file, config.toJson(true));
            WorldMapMod.LOGGER.info("Created default WorldMap server settings at {}", file);
        } catch (Exception exception) {
            WorldMapMod.LOGGER.warn("Could not write the default WorldMap server settings to {}", file, exception);
        }
    }

    private String toJson(boolean includeDocumentation) {
        JsonObject root = new JsonObject();
        if (includeDocumentation) {
            JsonArray documentation = new JsonArray();
            documentation.add("WorldMap server settings. This file applies to every world hosted by this server.");
            documentation.add("Every key is optional; a missing key keeps its default.");
            documentation.add("Per-dimension overrides go under \"dimensions\", keyed by dimension id."
                + " Modded dimensions work the same way, for example \"some_mod:custom_dimension\".");
            documentation.add("Only map and waypoint settings can be overridden per dimension."
                + " The report and edit rate limits stay global.");
            documentation.add("waypointEditPolicy: ANYONE, CREATOR_ONLY or OPERATORS_ONLY.");
            root.add("_documentation", documentation);
        }
        root.addProperty("shareMap", shareMap);
        root.addProperty("shareWaypoints", shareWaypoints);
        root.addProperty("waypointEditPolicy", waypointEditPolicy.name());
        root.addProperty("joinSyncRadiusChunks", joinSyncRadiusChunks);
        root.addProperty("liveUpdateDistanceChunks", liveUpdateDistanceChunks);
        root.addProperty("maxChunkReportsPerSecond", maxChunkReportsPerSecond);
        root.addProperty("maxWaypointEditsPerMinute", maxWaypointEditsPerMinute);
        root.addProperty("maxRegionRequestsPerSecond", maxRegionRequestsPerSecond);
        root.addProperty("maxGlobalWaypoints", maxGlobalWaypoints);
        JsonObject dimensions = new JsonObject();
        for (Map.Entry<String, Overrides> entry : dimensionOverrides.entrySet()) {
            dimensions.add(entry.getKey(), overridesToJson(entry.getValue()));
        }
        root.add("dimensions", dimensions);
        return GSON.toJson(root);
    }

    private static JsonObject overridesToJson(Overrides overrides) {
        JsonObject object = new JsonObject();
        if (overrides.shareMap != null) object.addProperty("shareMap", overrides.shareMap);
        if (overrides.shareWaypoints != null) object.addProperty("shareWaypoints", overrides.shareWaypoints);
        if (overrides.waypointEditPolicy != null) {
            object.addProperty("waypointEditPolicy", overrides.waypointEditPolicy.name());
        }
        if (overrides.joinSyncRadiusChunks != null) {
            object.addProperty("joinSyncRadiusChunks", overrides.joinSyncRadiusChunks);
        }
        if (overrides.liveUpdateDistanceChunks != null) {
            object.addProperty("liveUpdateDistanceChunks", overrides.liveUpdateDistanceChunks);
        }
        return object;
    }
}

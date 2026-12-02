package com.runterya.worldmap.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldMapServerConfigTest {

    @Test
    void emptyConfigKeepsThePreviousBehaviour() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("{}");

        assertTrue(config.shareMap());
        assertTrue(config.shareWaypoints());
        assertEquals(WorldMapServerConfig.WaypointEditPolicy.ANYONE, config.waypointEditPolicy());
        assertEquals(512, config.joinSyncRadiusChunks());
        assertEquals(128, config.liveUpdateDistanceChunks());
        assertEquals(200, config.maxChunkReportsPerSecond());
        assertEquals(60, config.maxWaypointEditsPerMinute());
        assertEquals(8, config.maxRegionRequestsPerSecond());
        assertEquals(100_000, config.maxGlobalWaypoints());
        assertTrue(config.overriddenDimensions().isEmpty());
    }

    @Test
    void dimensionOverridesReplaceOnlyTheKeysTheySet() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("""
            {
              "shareMap": true,
              "joinSyncRadiusChunks": 512,
              "liveUpdateDistanceChunks": 128,
              "dimensions": {
                "minecraft:the_nether": { "joinSyncRadiusChunks": 64 }
              }
            }
            """);

        WorldMapServerConfig.DimensionSettings nether = config.resolve("minecraft:the_nether");
        assertEquals(64, nether.joinSyncRadiusChunks());
        // Everything not overridden still comes from the server-wide values.
        assertTrue(nether.shareMap());
        assertEquals(128, nether.liveUpdateDistanceChunks());
        assertEquals(512, config.resolve("minecraft:overworld").joinSyncRadiusChunks());
    }

    @Test
    void moddedDimensionsCanOverrideSharing() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("""
            {
              "dimensions": {
                "some_mod:custom_dimension": {
                  "shareMap": false,
                  "shareWaypoints": false,
                  "waypointEditPolicy": "OPERATORS_ONLY"
                }
              }
            }
            """);

        WorldMapServerConfig.DimensionSettings custom = config.resolve("some_mod:custom_dimension");
        assertFalse(custom.shareMap());
        assertFalse(custom.shareWaypoints());
        assertEquals(WorldMapServerConfig.WaypointEditPolicy.OPERATORS_ONLY, custom.waypointEditPolicy());
        assertTrue(config.resolve("minecraft:overworld").shareMap());
    }

    @Test
    void storageDimensionKeysAreNormalisedToTheGameDimension() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("""
            {
              "dimensions": {
                "minecraft:the_nether#worldmap:nether_cave_y_40_v1": { "shareMap": false }
              }
            }
            """);

        assertFalse(config.resolve("minecraft:the_nether").shareMap());
        // Lookups through the storage key land on the same override.
        assertFalse(config.settingsForDimension("minecraft:the_nether#worldmap:nether_cave_y_40_v1")
            .shareMap());
    }

    @Test
    void outOfRangeNumbersAreClampedInsteadOfDisablingTheLimit() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("""
            {
              "maxChunkReportsPerSecond": -5,
              "joinSyncRadiusChunks": 999999,
              "liveUpdateDistanceChunks": 999999
            }
            """);

        assertEquals(0, config.maxChunkReportsPerSecond());
        assertTrue(config.joinSyncRadiusChunks() <= 8192);
        assertTrue(config.liveUpdateDistanceChunks() <= 1024);
    }

    @Test
    void unknownPolicyIsRejectedWithTheAllowedNames() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
            () -> WorldMapServerConfig.parse("{\"waypointEditPolicy\": \"EVERYONE\"}"));

        assertTrue(exception.getMessage().contains("ANYONE"));
        assertTrue(exception.getMessage().contains("OPERATORS_ONLY"));
    }

    @Test
    void wrongTypesAreRejectedSoATypoDoesNotSilentlyChangePolicy() {
        assertThrows(IllegalArgumentException.class,
            () -> WorldMapServerConfig.parse("{\"shareMap\": \"yes\"}"));
        assertThrows(IllegalArgumentException.class,
            () -> WorldMapServerConfig.parse("{\"maxGlobalWaypoints\": \"many\"}"));
        assertThrows(IllegalArgumentException.class,
            () -> WorldMapServerConfig.parse("{\"dimensions\": []}"));
        assertThrows(IllegalArgumentException.class,
            () -> WorldMapServerConfig.parse("[]"));
    }

    @Test
    void overriddenDimensionsAreListedResolved() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("""
            {
              "joinSyncRadiusChunks": 512,
              "dimensions": {
                "modid:deep": { "joinSyncRadiusChunks": 0 }
              }
            }
            """);

        var overrides = config.overriddenDimensions();
        assertEquals(1, overrides.size());
        assertEquals(0, overrides.get("modid:deep").joinSyncRadiusChunks());
        // Inherited values are resolved into the listing as well.
        assertTrue(overrides.get("modid:deep").shareMap());
        assertEquals(128, overrides.get("modid:deep").liveUpdateDistanceChunks());
    }

    @Test
    void rateLimitsStayGlobalAndAreNotPartOfDimensionSettings() {
        WorldMapServerConfig config = WorldMapServerConfig.parse("""
            {
              "maxChunkReportsPerSecond": 50,
              "dimensions": {
                "minecraft:the_end": { "shareMap": false }
              }
            }
            """);

        // The dimension block cannot lower abuse limits, so the value stays the server-wide one.
        assertEquals(50, config.maxChunkReportsPerSecond());
        assertFalse(config.resolve("minecraft:the_end").shareMap());
    }
}

package com.runterya.worldmap.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetherMapViewTest {

    @Test
    void caveLayerStorageKeysKeepTheLayerHeight() {
        String storage = NetherMapView.CAVE_LAYER.storageDimension("examplemod:caves", -24);

        assertEquals("examplemod:caves", NetherMapView.gameDimension(storage));
        assertEquals(-24, NetherMapView.getCaveLayerY(storage));
        assertTrue(NetherMapView.isCaveLayerDimension(storage));
    }

    @Test
    void netherLayerAtY40ReusesTheLegacyKey() {
        String storage = NetherMapView.CAVE_LAYER.storageDimension("minecraft:the_nether", 40);

        assertEquals(NetherMapView.NETHER_DIMENSION, NetherMapView.gameDimension(storage));
        assertEquals(40, NetherMapView.getCaveLayerY(storage));
    }

    @Test
    void surfaceViewUsesThePlainDimension() {
        String storage = NetherMapView.BEDROCK_SURFACE.storageDimension("minecraft:the_nether", 40);

        assertEquals("minecraft:the_nether", storage);
        assertFalse(NetherMapView.isCaveLayerDimension(storage));
    }

    @Test
    void layerHeightRoundsDownToTheEightBlockGrid() {
        assertEquals(32, NetherMapView.getPlayerLayerY(39, -64, 320));
        assertEquals(40, NetherMapView.getPlayerLayerY(40, -64, 320));
        assertEquals(-8, NetherMapView.getPlayerLayerY(-1, -64, 320));
    }

    @Test
    void layerHeightStaysInsideTheWorld() {
        assertEquals(-64, NetherMapView.getPlayerLayerY(-5000, -64, 320));
        assertEquals(312, NetherMapView.getPlayerLayerY(5000, -64, 320));
    }

    @Test
    void nearbyLayersClampInsteadOfLeavingTheWorld() {
        assertEquals(-64, NetherMapView.getNearbyPlayerLayerY(-64, -1, -64, 320));
        assertEquals(312, NetherMapView.getNearbyPlayerLayerY(312, 1, -64, 320));
        assertEquals(8, NetherMapView.getNearbyPlayerLayerY(0, 1, -64, 320));
    }

    @Test
    void unknownStorageKeysReportNoLayerHeight() {
        assertEquals(Integer.MIN_VALUE, NetherMapView.getCaveLayerY("minecraft:overworld"));
    }
}

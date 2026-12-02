package com.runterya.worldmap.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WaypointEditPolicyTest {
    private static final String PLAYER = "00000000-0000-0000-0000-000000000001";
    private static final String OTHER_PLAYER = "00000000-0000-0000-0000-000000000002";

    private static boolean mayEdit(WorldMapServerConfig.WaypointEditPolicy policy,
            String sender, String creator, boolean operator) {
        return WorldMapServer.mayEditSharedWaypoint(policy, sender, creator, operator);
    }

    @Test
    void anyoneCanEditRegardlessOfCreator() {
        assertTrue(mayEdit(WorldMapServerConfig.WaypointEditPolicy.ANYONE,
            PLAYER, OTHER_PLAYER, false));
    }

    @Test
    void creatorOnlyRejectsOtherPlayers() {
        assertTrue(mayEdit(WorldMapServerConfig.WaypointEditPolicy.CREATOR_ONLY,
            PLAYER, PLAYER, false));
        assertFalse(mayEdit(WorldMapServerConfig.WaypointEditPolicy.CREATOR_ONLY,
            PLAYER, OTHER_PLAYER, false));
        // An old waypoint without a recorded creator stays editable, as before.
        assertTrue(mayEdit(WorldMapServerConfig.WaypointEditPolicy.CREATOR_ONLY,
            PLAYER, "", false));
        assertTrue(mayEdit(WorldMapServerConfig.WaypointEditPolicy.CREATOR_ONLY,
            PLAYER, null, false));
    }

    @Test
    void operatorsOnlyIgnoresCreator() {
        assertFalse(mayEdit(WorldMapServerConfig.WaypointEditPolicy.OPERATORS_ONLY,
            PLAYER, PLAYER, false));
        assertTrue(mayEdit(WorldMapServerConfig.WaypointEditPolicy.OPERATORS_ONLY,
            PLAYER, OTHER_PLAYER, true));
    }
}

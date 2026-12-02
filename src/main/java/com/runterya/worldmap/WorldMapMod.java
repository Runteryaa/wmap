package com.runterya.worldmap;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import com.runterya.worldmap.network.HandshakePayload;
import com.runterya.worldmap.network.MapUpdatePayload;
import com.runterya.worldmap.network.PlayerPosPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class WorldMapMod implements ModInitializer {
    public static final String MOD_ID = "worldmap";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("WorldMap initializing...");

        registerPayloads();

        com.runterya.worldmap.backend.WorldMapServer.init();
        com.runterya.worldmap.backend.WorldMapCommands.init();
        LOGGER.info("World Map loaded!");
    }

    /**
     * Registers the packet types this mod sends and receives.
     *
     * <p>Fabric refuses to register the same id twice, and a mod that is added or restarted live
     * (for example by Hotwire) runs this entrypoint again while the packet types from the earlier
     * start are still there. That is not an error: the same codec is already in place, so a
     * duplicate registration is skipped instead of failing the whole start.
     */
    private static void registerPayloads() {
        register("serverbound", HandshakePayload.ID, () ->
            PayloadTypeRegistry.serverboundPlay().register(HandshakePayload.ID, HandshakePayload.CODEC));
        register("clientbound", MapUpdatePayload.ID, () ->
            PayloadTypeRegistry.clientboundPlay().register(MapUpdatePayload.ID, MapUpdatePayload.CODEC));
        register("serverbound", com.runterya.worldmap.network.MapColorReportPayload.ID, () ->
            PayloadTypeRegistry.serverboundPlay().register(
                com.runterya.worldmap.network.MapColorReportPayload.ID,
                com.runterya.worldmap.network.MapColorReportPayload.CODEC));
        register("clientbound", PlayerPosPayload.ID, () ->
            PayloadTypeRegistry.clientboundPlay().register(PlayerPosPayload.ID, PlayerPosPayload.CODEC));
        register("serverbound", com.runterya.worldmap.network.AddGlobalWaypointPayload.ID, () ->
            PayloadTypeRegistry.serverboundPlay().register(
                com.runterya.worldmap.network.AddGlobalWaypointPayload.ID,
                com.runterya.worldmap.network.AddGlobalWaypointPayload.CODEC));
        register("clientbound", com.runterya.worldmap.network.SyncGlobalWaypointsPayload.ID, () ->
            PayloadTypeRegistry.clientboundPlay().register(
                com.runterya.worldmap.network.SyncGlobalWaypointsPayload.ID,
                com.runterya.worldmap.network.SyncGlobalWaypointsPayload.CODEC));
        register("clientbound", com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.ID, () ->
            PayloadTypeRegistry.clientboundPlay().register(
                com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.ID,
                com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.CODEC));
        register("serverbound", com.runterya.worldmap.network.RegionRequestPayload.ID, () ->
            PayloadTypeRegistry.serverboundPlay().register(
                com.runterya.worldmap.network.RegionRequestPayload.ID,
                com.runterya.worldmap.network.RegionRequestPayload.CODEC));
        register("clientbound", com.runterya.worldmap.network.ServerPolicyPayload.ID, () ->
            PayloadTypeRegistry.clientboundPlay().register(
                com.runterya.worldmap.network.ServerPolicyPayload.ID,
                com.runterya.worldmap.network.ServerPolicyPayload.CODEC));
    }

    private static void register(String direction,
            net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<?> type,
            Runnable registration) {
        try {
            registration.run();
        } catch (IllegalArgumentException alreadyThere) {
            LOGGER.debug("WorldMap payload {} ({}) is already registered; keeping the existing codec",
                type.id(), direction);
        }
    }
}

package com.runterya.worldmap.client.waypoint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.loader.api.FabricLoader;
import com.runterya.worldmap.client.ClientMapStorage;
import com.runterya.worldmap.network.AddGlobalWaypointPayload;
import com.runterya.worldmap.util.SafeFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class WaypointManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("worldmap");
    private static final File WAYPOINTS_FILE = new File(FabricLoader.getInstance().getConfigDir().toFile(), "worldmap_waypoints.json");
    private static List<Waypoint> waypoints = new ArrayList<>();
    private static List<Waypoint> globalWaypoints = new ArrayList<>();
    private static boolean serverWaypointSharingAvailable;
    /**
     * Combined, world-filtered view of both lists. {@link #getWaypoints()} is called several
     * times per frame and once per tick, so rebuilding and filtering the list every time shows up
     * in profiles on worlds with many waypoints. The cache is dropped whenever either list or the
     * active world changes.
     */
    private static List<Waypoint> cachedView = List.of();
    private static boolean cachedViewValid;
    private static String cachedViewWorldId;
    private static int cachedViewGeneration;
    private static int waypointGeneration;

    /** Marks the combined view stale after any change to the local or shared lists. */
    private static void invalidateView() {
        waypointGeneration++;
        cachedViewValid = false;
    }

    public static void load() {
        if (WAYPOINTS_FILE.exists()) {
            try {
                Type listType = new TypeToken<ArrayList<Waypoint>>(){}.getType();
                List<Waypoint> loaded = GSON.fromJson(
                    Files.readString(WAYPOINTS_FILE.toPath(), StandardCharsets.UTF_8), listType);
                if (loaded != null) {
                    waypoints = loaded;
                    invalidateView();
                }
            } catch (Exception e) {
                LOGGER.warn("Could not read world map waypoints from {}", WAYPOINTS_FILE, e);
            }
        }
    }

    public static void save() {
        invalidateView();
        try {
            SafeFiles.writeStringAtomically(WAYPOINTS_FILE.toPath(), GSON.toJson(waypoints));
        } catch (Exception e) {
            LOGGER.warn("Could not save world map waypoints to {}", WAYPOINTS_FILE, e);
        }
    }

    public static void addWaypoint(Waypoint wp) {
        if (wp.isGlobal() && serverWaypointSharingAvailable) {
            net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(new AddGlobalWaypointPayload(
                AddGlobalWaypointPayload.Action.ADD, "", wp.getName(), wp.getX(), wp.getY(), wp.getZ(), wp.getColor(),
                wp.getDimension(), wp.getIcon(), wp.getCategory(), wp.getNote()
            ));
            return;
        }

        wp.setGlobal(false);
        wp.setWorldId(ClientMapStorage.getWaypointWorldId());
        waypoints.add(wp);
        save();
    }

    public static void removeWaypoint(Waypoint wp) {
        if (wp.isGlobal()) {
            if (serverWaypointSharingAvailable && !wp.getGlobalId().isEmpty()) {
                net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(new AddGlobalWaypointPayload(
                    AddGlobalWaypointPayload.Action.REMOVE, wp.getGlobalId(), "", 0, 0, 0, 0, wp.getDimension()
                ));
            }
        } else {
            waypoints.remove(wp);
            save();
        }
    }

    /** Deletes this client's locally stored waypoints and asks the server to remove their public ones. */
    public static void deleteAllOwnedWaypoints() {
        waypoints.clear();
        save();

        var player = net.minecraft.client.Minecraft.getInstance().player;
        if (serverWaypointSharingAvailable && player != null) {
            String ownerUuid = player.getUUID().toString();
            globalWaypoints.removeIf(waypoint -> ownerUuid.equals(waypoint.getCreatorUuid()));
            net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(new AddGlobalWaypointPayload(
                AddGlobalWaypointPayload.Action.DELETE_OWNED, "", "", 0, 0, 0, 0, ""
            ));
        }
    }

    public static void updateWaypoint(Waypoint original, Waypoint updated) {
        if (original.isGlobal()) {
            if (updated.isGlobal()) {
                if (serverWaypointSharingAvailable && !original.getGlobalId().isEmpty()) {
                    net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(new AddGlobalWaypointPayload(
                        AddGlobalWaypointPayload.Action.UPDATE, original.getGlobalId(), updated.getName(), updated.getX(), updated.getY(),
                        updated.getZ(), updated.getColor(), updated.getDimension(), updated.getIcon(),
                        updated.getCategory(), updated.getNote()
                    ));
                }
                return;
            }
            if (serverWaypointSharingAvailable && !original.getGlobalId().isEmpty()) {
                net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(new AddGlobalWaypointPayload(
                    AddGlobalWaypointPayload.Action.REMOVE, original.getGlobalId(), "", 0, 0, 0, 0, original.getDimension()
                ));
            }
            updated.setGlobal(false);
            updated.setWorldId(original.getWorldId());
            waypoints.add(updated);
            save();
            return;
        }
        if (updated.isGlobal() && serverWaypointSharingAvailable) {
            waypoints.remove(original);
            save();
            net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(new AddGlobalWaypointPayload(
                AddGlobalWaypointPayload.Action.ADD, "", updated.getName(), updated.getX(), updated.getY(), updated.getZ(),
                updated.getColor(), updated.getDimension(), updated.getIcon(), updated.getCategory(), updated.getNote()
            ));
            return;
        }
        int index = waypoints.indexOf(original);
        if (index >= 0) {
            updated.setGlobal(false);
            updated.setWorldId(original.getWorldId());
            waypoints.set(index, updated);
            save();
        }
    }

    public static void addGlobalWaypoint(Waypoint wp) {
        wp.setGlobal(true);
        wp.setWorldId(ClientMapStorage.getWaypointWorldId());
        globalWaypoints.add(wp);
        invalidateView();
    }

    public static void replaceGlobalWaypoints(List<Waypoint> syncedWaypoints) {
        globalWaypoints.clear();
        for (Waypoint waypoint : syncedWaypoints) {
            addGlobalWaypoint(waypoint);
        }
        invalidateView();
    }
    
    public static void clearGlobalWaypoints() {
        globalWaypoints.clear();
        invalidateView();
    }

    public static void applyGlobalWaypointOwners(
        List<com.runterya.worldmap.network.SyncGlobalWaypointOwnersPayload.WaypointOwner> owners
    ) {
        for (var owner : owners) {
            for (Waypoint waypoint : globalWaypoints) {
                if (!waypoint.getGlobalId().equals(owner.waypointId())) continue;
                waypoint.setCreatorUuid(owner.creatorUuid());
                waypoint.setCreatorName(owner.creatorName());
                break;
            }
        }
    }

    public static List<Waypoint> getWaypoints() {
        String currentWorldId = ClientMapStorage.getWaypointWorldId();
        // World id is null before a world is joined; the filter below handles that.
        if (cachedViewValid && cachedViewGeneration == waypointGeneration
            && java.util.Objects.equals(cachedViewWorldId, currentWorldId)) {
            return cachedView;
        }
        List<Waypoint> all = new ArrayList<>(waypoints.size() + globalWaypoints.size());
        all.addAll(waypoints);
        all.addAll(globalWaypoints);
        all.removeIf(waypoint -> !waypoint.getWorldId().equals(currentWorldId));
        cachedView = List.copyOf(all);
        cachedViewWorldId = currentWorldId;
        cachedViewGeneration = waypointGeneration;
        cachedViewValid = true;
        return cachedView;
    }

    /** Assign older, unscoped local waypoints to the first world they are opened in. */
    public static void bindLegacyWaypointsToCurrentWorld() {
        String currentWorldId = ClientMapStorage.getWaypointWorldId();
        boolean changed = false;
        for (Waypoint waypoint : waypoints) {
            if (waypoint.getWorldId().isEmpty()) {
                waypoint.setWorldId(currentWorldId);
                changed = true;
            }
        }
        if (changed) save();
    }

    public static void setServerWaypointSharingAvailable(boolean available) {
        serverWaypointSharingAvailable = available;
    }

    public static boolean isServerWaypointSharingAvailable() {
        return serverWaypointSharingAvailable;
    }
}

package com.runterya.worldmap.backend;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Operator commands for the server side of the map.
 *
 * <p>Everything here requires command level 2 (gamemaster) and works from the console as well,
 * because most of it is meant for the person running the server rather than for players.
 */
public final class WorldMapCommands {
    private static boolean registered;

    private WorldMapCommands() {}

    public static void init() {
        if (registered) return;
        registered = true;
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, selection) ->
            dispatcher.register(Commands.literal("wmap")
                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                .then(Commands.literal("reload").executes(context -> reload(context.getSource())))
                .then(Commands.literal("status").executes(context -> status(context.getSource())))
                .then(Commands.literal("stats").executes(context -> stats(context.getSource())))));
    }

    private static int reload(CommandSourceStack source) {
        WorldMapServerConfig.reload();
        WorldMapServer.refreshServerPolicies(source.getServer());
        source.sendSuccess(() -> Component.literal(
            "WorldMap: reloaded " + WorldMapServerConfig.configFile() + " and refreshed every client."), true);
        return 1;
    }

    private static int status(CommandSourceStack source) {
        String dimension = source.getLevel().dimension().identifier().toString();
        WorldMapServerConfig config = WorldMapServerConfig.get();
        WorldMapServerConfig.DimensionSettings settings = config.resolve(dimension);
        source.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
            "WorldMap server: shareMap=%s shareWaypoints=%s waypointEditPolicy=%s "
                + "joinSyncRadius=%d liveUpdateDistance=%d",
            config.shareMap(), config.shareWaypoints(), config.waypointEditPolicy().name(),
            config.joinSyncRadiusChunks(), config.liveUpdateDistanceChunks())), false);
        source.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
            "WorldMap in %s: shareMap=%s shareWaypoints=%s waypointEditPolicy=%s "
                + "joinSyncRadius=%d liveUpdateDistance=%d",
            dimension, settings.shareMap(), settings.shareWaypoints(),
            settings.waypointEditPolicy().name(), settings.joinSyncRadiusChunks(),
            settings.liveUpdateDistanceChunks())), false);
        return 1;
    }

    private static int stats(CommandSourceStack source) {
        MapStorage storage = WorldMapServer.storage;
        if (storage == null) {
            source.sendFailure(Component.literal("WorldMap: no map session is open right now."));
            return 0;
        }
        net.minecraft.server.MinecraftServer server = source.getServer();
        source.sendSuccess(() -> Component.literal("WorldMap: reading map statistics..."), false);
        WorldMapServer.submitIo(() -> {
            int discoveredChunks = storage.getDiscoveredChunkPositions().size();
            long diskBytes = directorySize(storage.getStorageDirectory());
            // Talking to a command source from the I/O thread is not safe, so answer on the server
            // thread once the slow scan is done.
            server.execute(() -> {
                if (WorldMapServer.storage != storage) return;
                int waypoints = WorldMapServer.globalWaypointCount();
                int moddedPlayers = WorldMapServer.MODDED_PLAYERS.size();
                source.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                    "WorldMap: %d discovered chunks, %s on disk, %d shared waypoints, %d modded players online",
                    discoveredChunks, humanBytes(diskBytes), waypoints, moddedPlayers)), false);
            });
        });
        return 1;
    }

    private static long directorySize(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) return 0L;
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> {
                try {
                    return Files.size(file);
                } catch (Exception ignored) {
                    return 0L;
                }
            }).sum();
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.ROOT, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}

package com.runterya.worldmap.network;

import com.runterya.worldmap.backend.WorldMapServerConfig;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Tells the client what the server allows, so the map screen can hide actions the server would
 * reject anyway. Sent once per player on the handshake and again after {@code /wmap reload}.
 *
 * <p>The values are already resolved for that player (for example {@code operator} is true when the
 * player is an op), which keeps the client from guessing who it is on the server.
 */
public record ServerPolicyPayload(
    boolean shareMap,
    boolean shareWaypoints,
    boolean operator,
    WorldMapServerConfig.WaypointEditPolicy waypointEditPolicy,
    List<DimensionPolicy> dimensions
) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<ServerPolicyPayload> ID =
        new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("worldmap", "server_policy"));
    /** Upper bound for the decoder, so a tampered packet cannot allocate an arbitrary list. */
    public static final int MAX_DIMENSIONS = 256;
    public static final int MAX_DIMENSION_ID_LENGTH = 128;

    public record DimensionPolicy(
        String dimension,
        boolean shareMap,
        boolean shareWaypoints,
        WorldMapServerConfig.WaypointEditPolicy waypointEditPolicy
    ) {}

    public ServerPolicyPayload {
        dimensions = dimensions == null ? List.of() : List.copyOf(dimensions);
        if (waypointEditPolicy == null) waypointEditPolicy = WorldMapServerConfig.WaypointEditPolicy.ANYONE;
    }

    public static final StreamCodec<FriendlyByteBuf, ServerPolicyPayload> CODEC =
        StreamCodec.of(
            (buf, payload) -> {
                buf.writeBoolean(payload.shareMap);
                buf.writeBoolean(payload.shareWaypoints);
                buf.writeBoolean(payload.operator);
                buf.writeEnum(payload.waypointEditPolicy);
                buf.writeVarInt(payload.dimensions.size());
                for (DimensionPolicy entry : payload.dimensions) {
                    buf.writeUtf(entry.dimension, MAX_DIMENSION_ID_LENGTH);
                    buf.writeBoolean(entry.shareMap);
                    buf.writeBoolean(entry.shareWaypoints);
                    buf.writeEnum(entry.waypointEditPolicy);
                }
            },
            buf -> {
                boolean shareMap = buf.readBoolean();
                boolean shareWaypoints = buf.readBoolean();
                boolean operator = buf.readBoolean();
                WorldMapServerConfig.WaypointEditPolicy waypointEditPolicy =
                    buf.readEnum(WorldMapServerConfig.WaypointEditPolicy.class);
                int count = buf.readVarInt();
                if (count < 0 || count > MAX_DIMENSIONS) {
                    throw new IllegalArgumentException("invalid server policy dimension count " + count);
                }
                List<DimensionPolicy> dimensions = new ArrayList<>(count);
                for (int index = 0; index < count; index++) {
                    dimensions.add(new DimensionPolicy(
                        buf.readUtf(MAX_DIMENSION_ID_LENGTH),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readEnum(WorldMapServerConfig.WaypointEditPolicy.class)
                    ));
                }
                return new ServerPolicyPayload(shareMap, shareWaypoints, operator, waypointEditPolicy,
                    dimensions);
            }
        );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return ID;
    }
}

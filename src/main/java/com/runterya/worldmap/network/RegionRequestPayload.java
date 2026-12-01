package com.runterya.worldmap.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Asks the server for the saved map data of a few regions the client is looking at.
 *
 * <p>The server used to push its whole archive on join. That is what made joining a server with a
 * large map slow, and most of it was data the client already had on disk. Now the join only sends
 * what is around the player and the map asks for the rest as it scrolls.
 */
public record RegionRequestPayload(String dimension, List<Region> regions) implements CustomPacketPayload {
    /** Maximum regions one request may ask for. */
    public static final int MAX_REGIONS = 64;
    public static final Type<RegionRequestPayload> ID =
        new Type<>(Identifier.fromNamespaceAndPath("worldmap", "region_request"));

    public record Region(int regionX, int regionZ) {}

    public static final StreamCodec<FriendlyByteBuf, RegionRequestPayload> CODEC = StreamCodec.of(
        (buf, payload) -> {
            buf.writeUtf(payload.dimension());
            int count = Math.min(payload.regions().size(), MAX_REGIONS);
            buf.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                Region region = payload.regions().get(i);
                buf.writeInt(region.regionX());
                buf.writeInt(region.regionZ());
            }
        },
        buf -> {
            String dimension = buf.readUtf();
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_REGIONS) {
                throw new IllegalArgumentException("Invalid region request count: " + count);
            }
            List<Region> regions = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                regions.add(new Region(buf.readInt(), buf.readInt()));
            }
            return new RegionRequestPayload(dimension, regions);
        }
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return ID;
    }
}

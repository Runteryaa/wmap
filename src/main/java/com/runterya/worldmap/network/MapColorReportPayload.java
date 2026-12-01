package com.runterya.worldmap.network;

import com.runterya.worldmap.util.ColorRle;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Client-reported map colors, resolved with Minecraft's client block tint sources. */
public record MapColorReportPayload(String dimension, int chunkX, int chunkZ, int[] colors) implements CustomPacketPayload {
    public static final Type<MapColorReportPayload> ID = new Type<>(Identifier.fromNamespaceAndPath("worldmap", "map_color_report"));
    public static final StreamCodec<FriendlyByteBuf, MapColorReportPayload> CODEC = StreamCodec.of(
        (buf, payload) -> {
            buf.writeUtf(payload.dimension());
            buf.writeInt(payload.chunkX());
            buf.writeInt(payload.chunkZ());
            // Run length encoded: see ColorRle. This halves the report size on average.
            buf.writeByteArray(ColorRle.encode(payload.colors()));
        },
        buf -> {
            String dimension = buf.readUtf();
            int cx = buf.readInt();
            int cz = buf.readInt();
            return new MapColorReportPayload(dimension, cx, cz, ColorRle.decode(buf.readByteArray()));
        }
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return ID;
    }
}

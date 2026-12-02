package com.runterya.worldmap.network;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round trip tests for the packet codecs. These are the wire format: a change here that is not
 * mirrored on read breaks every client talking to an older server, so they are worth pinning down.
 */
class PayloadCodecTest {
    private static final int CHUNK_PIXELS = 256;

    private static int[] sampleColors() {
        int[] colors = new int[CHUNK_PIXELS];
        Random random = new Random(7L);
        int current = 0xFF_00_00_00;
        for (int i = 0; i < colors.length; i++) {
            if (random.nextInt(6) == 0) current = 0xFF_00_00_00 | random.nextInt(0xFFFFFF);
            colors[i] = current;
        }
        return colors;
    }

    private static FriendlyByteBuf newBuffer() {
        return new FriendlyByteBuf(Unpooled.buffer());
    }

    @Test
    void mapUpdateRoundTrips() {
        int[] colors = sampleColors();
        List<UUID> explorers = List.of(UUID.randomUUID(), UUID.randomUUID());
        MapUpdatePayload original = new MapUpdatePayload("minecraft:overworld", -12, 34, colors, explorers);

        FriendlyByteBuf buffer = newBuffer();
        try {
            MapUpdatePayload.CODEC.encode(buffer, original);
            MapUpdatePayload decoded = MapUpdatePayload.CODEC.decode(buffer);

            assertEquals(original.dimension(), decoded.dimension());
            assertEquals(original.chunkX(), decoded.chunkX());
            assertEquals(original.chunkZ(), decoded.chunkZ());
            assertEquals(original.explorers(), decoded.explorers());
            assertArrayEquals(original.colors(), decoded.colors());
        } finally {
            buffer.release();
        }
    }

    @Test
    void mapColorReportRoundTrips() {
        int[] colors = sampleColors();
        MapColorReportPayload original = new MapColorReportPayload("minecraft:the_nether", 5, -6, colors);

        FriendlyByteBuf buffer = newBuffer();
        try {
            MapColorReportPayload.CODEC.encode(buffer, original);
            MapColorReportPayload decoded = MapColorReportPayload.CODEC.decode(buffer);

            assertEquals(original.dimension(), decoded.dimension());
            assertEquals(original.chunkX(), decoded.chunkX());
            assertEquals(original.chunkZ(), decoded.chunkZ());
            assertArrayEquals(original.colors(), decoded.colors());
        } finally {
            buffer.release();
        }
    }

    @Test
    void uniformChunkCompressesFarBelowRawColors() {
        int[] colors = new int[CHUNK_PIXELS];
        Arrays.fill(colors, 0xFF_44_88_CC);
        MapUpdatePayload payload = new MapUpdatePayload("minecraft:overworld", 0, 0, colors, List.of());

        FriendlyByteBuf buffer = newBuffer();
        try {
            MapUpdatePayload.CODEC.encode(buffer, payload);
            // 256 raw ints would be 1024 bytes; one color run must be far below that.
            assertTrue(buffer.readableBytes() < 128,
                "expected the color run to compress, got " + buffer.readableBytes() + " bytes");
        } finally {
            buffer.release();
        }
    }

    @Test
    void serverPolicyRoundTripsPerDimensionOverrides() {
        ServerPolicyPayload original = new ServerPolicyPayload(
            true, false, true,
            com.runterya.worldmap.backend.WorldMapServerConfig.WaypointEditPolicy.CREATOR_ONLY,
            List.of(new ServerPolicyPayload.DimensionPolicy(
                "some_mod:custom_dimension", false, true,
                com.runterya.worldmap.backend.WorldMapServerConfig.WaypointEditPolicy.OPERATORS_ONLY)));

        FriendlyByteBuf buffer = newBuffer();
        try {
            ServerPolicyPayload.CODEC.encode(buffer, original);
            ServerPolicyPayload decoded = ServerPolicyPayload.CODEC.decode(buffer);

            assertEquals(original.shareMap(), decoded.shareMap());
            assertEquals(original.shareWaypoints(), decoded.shareWaypoints());
            assertEquals(original.operator(), decoded.operator());
            assertEquals(original.waypointEditPolicy(), decoded.waypointEditPolicy());
            assertEquals(original.dimensions(), decoded.dimensions());
        } finally {
            buffer.release();
        }
    }
}

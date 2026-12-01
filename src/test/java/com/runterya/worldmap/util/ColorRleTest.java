package com.runterya.worldmap.util;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ColorRleTest {

    @Test
    void roundTripsUniformChunk() {
        int[] colors = new int[ColorRle.CHUNK_PIXELS];
        Arrays.fill(colors, 0xFF_33_66_99);

        byte[] encoded = ColorRle.encode(colors);

        // One run: tag, run count, run length, one color.
        assertTrue(encoded.length <= 10, "uniform chunk should compress to a handful of bytes");
        assertArrayEquals(colors, ColorRle.decode(encoded));
    }

    @Test
    void roundTripsTerrainLikeData() {
        int[] colors = new int[ColorRle.CHUNK_PIXELS];
        Random random = new Random(1234L);
        int current = 0xFF_00_00_00;
        for (int i = 0; i < colors.length; i++) {
            if (random.nextInt(8) == 0) current = 0xFF_00_00_00 | random.nextInt(0xFFFFFF);
            colors[i] = current;
        }

        assertArrayEquals(colors, ColorRle.decode(ColorRle.encode(colors)));
    }

    @Test
    void roundTripsCompletelyNoisyData() {
        int[] colors = new int[ColorRle.CHUNK_PIXELS];
        Random random = new Random(42L);
        for (int i = 0; i < colors.length; i++) colors[i] = random.nextInt();

        byte[] encoded = ColorRle.encode(colors);

        // Noisy data falls back to raw, which is never larger than the untagged array plus a tag.
        assertEquals(1 + ColorRle.CHUNK_PIXELS * 4, encoded.length);
        assertArrayEquals(colors, ColorRle.decode(encoded));
    }

    @Test
    void rejectsWrongColorCount() {
        assertThrows(IllegalArgumentException.class, () -> ColorRle.encode(new int[10]));
    }

    @Test
    void rejectsUnknownFormat() {
        assertThrows(IllegalArgumentException.class, () -> ColorRle.decode(new byte[] {9, 1, 2}));
    }

    @Test
    void rejectsTruncatedRawPayload() {
        byte[] data = new byte[1 + ColorRle.CHUNK_PIXELS * 4 - 1];
        assertThrows(IllegalArgumentException.class, () -> ColorRle.decode(data));
    }

    @Test
    void rejectsTruncatedRuns() {
        int[] colors = new int[ColorRle.CHUNK_PIXELS];
        Arrays.fill(colors, 0xFF_11_22_33);
        byte[] encoded = ColorRle.encode(colors);

        byte[] truncated = Arrays.copyOf(encoded, encoded.length - 1);

        assertThrows(IllegalArgumentException.class, () -> ColorRle.decode(truncated));
    }
}

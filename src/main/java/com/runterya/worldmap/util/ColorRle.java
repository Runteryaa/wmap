package com.runterya.worldmap.util;

import java.io.ByteArrayOutputStream;

/**
 * Compact transport form for one chunk of map colors (256 ARGB pixels).
 *
 * <p>Map chunks are usually large areas of one or two colors, so a run length encoding is
 * much smaller than 256 raw ints. The encoding is lossless: when the data does not
 * compress well, the payload falls back to the raw array with a one byte tag, so the wire
 * format is never larger than the untagged version plus one byte.
 *
 * <p>This class is deliberately free of Minecraft types so it can be unit tested.
 */
public final class ColorRle {
    /** Number of pixels in one map chunk (16x16). */
    public static final int CHUNK_PIXELS = 256;
    private static final byte FORMAT_RAW = 0;
    private static final byte FORMAT_RLE = 1;

    private ColorRle() {}

    public static byte[] encode(int[] colors) {
        if (colors.length != CHUNK_PIXELS) {
            throw new IllegalArgumentException("Expected " + CHUNK_PIXELS + " colors, got " + colors.length);
        }
        ByteArrayOutputStream runs = new ByteArrayOutputStream(CHUNK_PIXELS * 2);
        int runCount = 0;
        int index = 0;
        while (index < colors.length) {
            int color = colors[index];
            int length = 1;
            while (index + length < colors.length && colors[index + length] == color) length++;
            writeVarInt(runs, length);
            writeInt(runs, color);
            runCount++;
            index += length;
        }
        byte[] encoded = runs.toByteArray();
        // 1 byte tag, up to 3 bytes of run count, then the pairs. Keep the raw form when the
        // run encoding would be bigger, for example on noisy terrain.
        long compressedSize = 1L + varIntSize(runCount) + encoded.length;
        if (compressedSize >= 1L + CHUNK_PIXELS * 4L) {
            byte[] raw = new byte[1 + CHUNK_PIXELS * 4];
            raw[0] = FORMAT_RAW;
            for (int i = 0; i < CHUNK_PIXELS; i++) {
                writeInt(raw, 1 + i * 4, colors[i]);
            }
            return raw;
        }
        byte[] result = new byte[(int) compressedSize];
        result[0] = FORMAT_RLE;
        int offset = 1 + writeVarInt(result, 1, runCount);
        System.arraycopy(encoded, 0, result, offset, encoded.length);
        return result;
    }

    public static int[] decode(byte[] data) {
        if (data.length < 1) {
            throw new IllegalArgumentException("Empty map color payload");
        }
        if (data[0] == FORMAT_RAW) {
            if (data.length != 1 + CHUNK_PIXELS * 4) {
                throw new IllegalArgumentException("Malformed raw map color payload of " + data.length + " bytes");
            }
            int[] colors = new int[CHUNK_PIXELS];
            for (int i = 0; i < CHUNK_PIXELS; i++) {
                colors[i] = readInt(data, 1 + i * 4);
            }
            return colors;
        }
        if (data[0] != FORMAT_RLE) {
            throw new IllegalArgumentException("Unknown map color format " + data[0]);
        }
        int[] colors = new int[CHUNK_PIXELS];
        int offset = 1;
        int[] lengthAndOffset = new int[1];
        int runCount = readVarInt(data, offset, lengthAndOffset);
        offset = lengthAndOffset[0];
        if (runCount <= 0 || runCount > CHUNK_PIXELS) {
            throw new IllegalArgumentException("Invalid map color run count " + runCount);
        }
        int written = 0;
        for (int run = 0; run < runCount; run++) {
            if (offset >= data.length) throw new IllegalArgumentException("Truncated map color runs");
            int runLength = readVarInt(data, offset, lengthAndOffset);
            offset = lengthAndOffset[0];
            if (runLength <= 0 || written + runLength > CHUNK_PIXELS) {
                throw new IllegalArgumentException("Invalid map color run length " + runLength);
            }
            if (offset + 4 > data.length) throw new IllegalArgumentException("Truncated map color run");
            int color = readInt(data, offset);
            offset += 4;
            for (int i = 0; i < runLength; i++) colors[written++] = color;
        }
        if (written != CHUNK_PIXELS) {
            throw new IllegalArgumentException("Map color runs cover " + written + " pixels");
        }
        return colors;
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static int writeVarInt(byte[] target, int offset, int value) {
        int written = 0;
        while ((value & ~0x7F) != 0) {
            target[offset + written++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        target[offset + written++] = (byte) value;
        return written;
    }

    private static int readVarInt(byte[] data, int offset, int[] nextOffset) {
        int value = 0;
        int shift = 0;
        while (true) {
            if (offset >= data.length || shift > 28) {
                throw new IllegalArgumentException("Malformed variable length integer");
            }
            int current = data[offset++];
            value |= (current & 0x7F) << shift;
            if ((current & 0x80) == 0) break;
            shift += 7;
        }
        nextOffset[0] = offset;
        return value;
    }

    private static int varIntSize(int value) {
        int size = 1;
        while ((value & ~0x7F) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
            | ((data[offset + 1] & 0xFF) << 16)
            | ((data[offset + 2] & 0xFF) << 8)
            | (data[offset + 3] & 0xFF);
    }
}

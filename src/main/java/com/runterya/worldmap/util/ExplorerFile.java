package com.runterya.worldmap.util;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;

/**
 * Maintenance for {@code explorers.dat}, the append-only file that records which player explored
 * which chunk.
 *
 * <p>Records are appended as players re-visit chunks, so the same (chunk, player) pair can be
 * written more than once. That is harmless to read, but the file would grow without bound on a
 * long lived server. {@link #compact(Path)} rewrites it without duplicates once it has grown
 * noticeably past its last compacted size.
 */
public final class ExplorerFile {
    /** Long chunk key, then the two halves of the player UUID. */
    public static final int RECORD_BYTES = Long.BYTES * 3;
    /** Below this many records, a duplicate rewrite is not worth the disk churn. */
    private static final long MIN_RECORDS_TO_COMPACT = 50_000;
    /** Only compact once the file has doubled since the last compaction. */
    private static final long GROWTH_FACTOR = 2;
    /** If almost nothing was removed, keep the original file and wait for more growth. */
    private static final double MIN_USEFUL_RATIO = 0.9;

    private ExplorerFile() {}

    /** Number of whole records in the file, or 0 when it does not exist. */
    public static long recordCount(Path file) {
        try {
            return Files.exists(file) ? Files.size(file) / RECORD_BYTES : 0L;
        } catch (IOException exception) {
            return 0L;
        }
    }

    /**
     * Compacts the file in place when it holds at least {@code minimumRecords} records and has
     * doubled since {@code lastCompactedRecords}.
     *
     * @return the record count to remember as the new baseline, or {@code lastCompactedRecords}
     *         when nothing was written.
     */
    public static long compactIfNeeded(Path file, long lastCompactedRecords, long minimumRecords) {
        long records = recordCount(file);
        long threshold = Math.max(Math.max(minimumRecords, MIN_RECORDS_TO_COMPACT),
            lastCompactedRecords * GROWTH_FACTOR);
        if (records < threshold) return lastCompactedRecords;
        return compact(file, records);
    }

    /**
     * Rewrites the file without duplicate (chunk, player) records. The new file is written beside
     * the old one and moved into place, so a crash cannot lose explorer data.
     *
     * @return the new record count, or the input count when nothing was rewritten.
     */
    public static long compact(Path file, long records) {
        if (records <= 0) return 0L;
        Path temporary = file.resolveSibling(file.getFileName() + ".compact");
        long kept = 0;
        // A 64 bit fingerprint of the record; a collision would drop one explorer record for one
        // chunk, which is far less likely than a disk fault at these sizes.
        HashSet<Long> seen = new HashSet<>((int) Math.min(records * 2, 4_000_000));
        try (DataInputStream input = new DataInputStream(Files.newInputStream(file));
             DataOutputStream output = new DataOutputStream(Files.newOutputStream(temporary))) {
            long remaining = Files.size(file);
            while (remaining >= RECORD_BYTES) {
                long chunkKey = input.readLong();
                long most = input.readLong();
                long least = input.readLong();
                remaining -= RECORD_BYTES;
                long fingerprint = chunkKey * 0x9E3779B97F4A7C15L ^ most * 0xC2B2AE3D27D4EB4FL ^ least;
                if (!seen.add(fingerprint)) continue;
                output.writeLong(chunkKey);
                output.writeLong(most);
                output.writeLong(least);
                kept++;
            }
        } catch (IOException exception) {
            deleteQuietly(temporary);
            return records;
        }
        if (kept > records * MIN_USEFUL_RATIO) {
            // Barely any duplicates: keep the original and report the size as the new baseline.
            deleteQuietly(temporary);
            return records;
        }
        try {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) {
            deleteQuietly(temporary);
            return records;
        }
        return kept;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Nothing to do; the next compaction overwrites the temporary file.
        }
    }
}

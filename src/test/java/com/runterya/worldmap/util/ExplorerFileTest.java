package com.runterya.worldmap.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExplorerFileTest {

    private static Path writeRecords(Path directory, long[][] records) throws IOException {
        Path file = directory.resolve("explorers.dat");
        try (DataOutputStream output = new DataOutputStream(Files.newOutputStream(file))) {
            for (long[] record : records) {
                for (long value : record) output.writeLong(value);
            }
        }
        return file;
    }

    @Test
    void countsWholeRecordsOnly(@TempDir Path directory) throws IOException {
        Path file = writeRecords(directory, new long[][] {{1, 2, 3}, {4, 5, 6}});
        Files.write(file, new byte[] {1, 2}, java.nio.file.StandardOpenOption.APPEND);

        assertEquals(2, ExplorerFile.recordCount(file));
    }

    @Test
    void missingFileHasNoRecords(@TempDir Path directory) {
        assertEquals(0, ExplorerFile.recordCount(directory.resolve("missing.dat")));
    }

    @Test
    void compactionRemovesDuplicateRecords(@TempDir Path directory) throws IOException {
        Path file = writeRecords(directory, new long[][] {
            {10, 20, 30},
            {10, 20, 30},
            {11, 21, 31},
            {10, 20, 30},
            {11, 21, 31}
        });

        long kept = ExplorerFile.compact(file, 5);

        assertEquals(2, kept);
        assertEquals(2, ExplorerFile.recordCount(file));
        assertFalse(Files.exists(directory.resolve("explorers.dat.compact")));
    }

    @Test
    void compactionKeepsDistinctPlayersForSameChunk(@TempDir Path directory) throws IOException {
        Path file = writeRecords(directory, new long[][] {
            {7, 1, 1},
            {7, 2, 2}
        });

        assertEquals(2, ExplorerFile.compact(file, 2));
        assertEquals(2, ExplorerFile.recordCount(file));
    }

    @Test
    void leavesSmallCleanFileUntouched(@TempDir Path directory) throws IOException {
        Path file = writeRecords(directory, new long[][] {{1, 2, 3}});

        // Nothing written: the caller keeps a zero baseline.
        assertEquals(0, ExplorerFile.compactIfNeeded(file, 0, 0));
        assertEquals(1, ExplorerFile.recordCount(file));
    }

    @Test
    void compactionSkipsFilesThatBarelyShrink(@TempDir Path directory) throws IOException {
        long[][] records = new long[][] {{1, 2, 3}, {2, 3, 4}, {3, 4, 5}};
        Path file = writeRecords(directory, records);

        // No duplicates at all: the file must stay as it was.
        assertEquals(3, ExplorerFile.compact(file, 3));
        assertTrue(Files.exists(file));
        assertEquals(3, ExplorerFile.recordCount(file));
    }
}

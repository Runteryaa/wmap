package com.runterya.worldmap.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapStorageTest {

    private static int[] colors(int seed) {
        int[] colors = new int[256];
        for (int index = 0; index < colors.length; index++) {
            colors[index] = 0xFF000000 | ((seed + index) & 0xFFFFFF);
        }
        return colors;
    }

    @Test
    void chunkColorsSurviveAFlushAndReload(@TempDir Path directory) {
        int[] expected = colors(7);
        MapStorage storage = new MapStorage(directory);
        storage.updateChunk("minecraft:overworld", 3, -4, expected);
        assertTrue(storage.hasPendingWrites());
        storage.flushPending();
        assertTrue(!storage.hasPendingWrites());

        MapStorage reloaded = new MapStorage(directory);
        assertArrayEquals(expected, reloaded.getChunk("minecraft:overworld", 3, -4));
    }

    @Test
    void dimensionsDoNotShareChunkStorage(@TempDir Path directory) {
        MapStorage storage = new MapStorage(directory);
        storage.updateChunk("minecraft:overworld", 0, 0, colors(1));
        storage.updateChunk("minecraft:the_nether", 0, 0, colors(2));
        storage.flushPending();

        MapStorage reloaded = new MapStorage(directory);
        assertArrayEquals(colors(1), reloaded.getChunk("minecraft:overworld", 0, 0));
        assertArrayEquals(colors(2), reloaded.getChunk("minecraft:the_nether", 0, 0));
    }

    @Test
    void emptyChunksAreReportedAsMissing(@TempDir Path directory) {
        MapStorage storage = new MapStorage(directory);
        assertNull(storage.getChunk("minecraft:overworld", 0, 0));
    }

    @Test
    void pendingColorsAreVisibleBeforeTheFlush(@TempDir Path directory) {
        MapStorage storage = new MapStorage(directory);
        storage.updateChunk("minecraft:overworld", 5, 5, colors(3));

        assertArrayEquals(colors(3), storage.getChunk("minecraft:overworld", 5, 5));
    }

    @Test
    void explorersSurviveAFlushAndReload(@TempDir Path directory) {
        UUID explorer = UUID.randomUUID();
        MapStorage storage = new MapStorage(directory);
        storage.addExplorer("minecraft:overworld", 1, 2, explorer);
        storage.flushPending();

        MapStorage reloaded = new MapStorage(directory);
        assertEquals(Set.of(explorer), reloaded.getExplorers("minecraft:overworld", 1, 2));
    }

    @Test
    void duplicatedExplorerRecordsCollapseToOneEntry(@TempDir Path directory) {
        UUID explorer = UUID.randomUUID();
        MapStorage storage = new MapStorage(directory);
        storage.addExplorer("minecraft:overworld", 1, 2, explorer);
        storage.addExplorer("minecraft:overworld", 1, 2, explorer);
        storage.flushPending();

        MapStorage reloaded = new MapStorage(directory);
        assertEquals(Set.of(explorer), reloaded.getExplorers("minecraft:overworld", 1, 2));
    }

    @Test
    void truncatedExplorerRecordIsRepairedOnLoad(@TempDir Path directory) throws IOException {
        UUID explorer = UUID.randomUUID();
        String dimension = "minecraft:overworld";
        Path dimensionDirectory = directory.resolve("dim_" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(dimension.getBytes(StandardCharsets.UTF_8)));
        Files.createDirectories(dimensionDirectory);
        Path explorerFile = dimensionDirectory.resolve("explorers.dat");

        // One whole record followed by a half-written one, as a crash mid-append would leave it.
        try (DataOutputStream output = new DataOutputStream(Files.newOutputStream(explorerFile))) {
            output.writeLong(0L);
            output.writeLong(explorer.getMostSignificantBits());
            output.writeLong(explorer.getLeastSignificantBits());
            output.writeLong(99L);
            output.writeLong(1234L);
        }
        assertEquals(24 + 16, Files.size(explorerFile));

        MapStorage storage = new MapStorage(directory);
        assertEquals(Set.of(explorer), storage.getExplorers(dimension, 0, 0));
        assertEquals(24, Files.size(explorerFile));
    }

    @Test
    void discoveredChunksListEveryExploredChunk(@TempDir Path directory) {
        UUID explorer = UUID.randomUUID();
        MapStorage storage = new MapStorage(directory);
        storage.addExplorer("minecraft:overworld", 0, 0, explorer);
        storage.addExplorer("minecraft:overworld", 1, 0, explorer);
        storage.flushPending();

        MapStorage reloaded = new MapStorage(directory);
        var discovered = reloaded.getDiscoveredChunkPositions();
        assertEquals(2, discovered.size());
        assertTrue(discovered.stream().allMatch(chunk -> "minecraft:overworld".equals(chunk.dimension())));
    }

    @Test
    void discoveredChunkPositionsPickUpNewRecordsAfterTheFlush(@TempDir Path directory) {
        UUID explorer = UUID.randomUUID();
        MapStorage storage = new MapStorage(directory);
        storage.addExplorer("minecraft:overworld", 0, 0, explorer);
        storage.flushPending();
        assertEquals(1, storage.getDiscoveredChunkPositions().size());

        storage.addExplorer("minecraft:overworld", 5, 7, explorer);
        storage.flushPending();

        var discovered = storage.getDiscoveredChunkPositions();
        assertEquals(2, discovered.size());
        assertTrue(discovered.stream().anyMatch(chunk -> chunk.chunkX() == 5 && chunk.chunkZ() == 7));
    }

    @Test
    void unflushedExplorerIsRoutedToOnJoin(@TempDir Path directory) {
        MapStorage storage = new MapStorage(directory);

        storage.addExplorer("minecraft:overworld", 2, 3, UUID.randomUUID());

        var discovered = storage.getDiscoveredChunkPositions();
        assertEquals(1, discovered.size());
        assertEquals(2, discovered.get(0).chunkX());
        assertEquals(3, discovered.get(0).chunkZ());
    }

    @Test
    void evictedExplorerSetIsReloadedFromDisk(@TempDir Path directory) {
        UUID alex = UUID.randomUUID();
        UUID steve = UUID.randomUUID();
        // One cached explorer set is enough to force the first chunk out of the cache.
        MapStorage storage = new MapStorage(directory, 16, 1);
        storage.addExplorer("minecraft:overworld", 0, 0, alex);
        storage.flushPending();
        storage.addExplorer("minecraft:overworld", 1, 1, steve);

        assertEquals(Set.of(alex), storage.getExplorers("minecraft:overworld", 0, 0));
        assertEquals(Set.of(steve), storage.getExplorers("minecraft:overworld", 1, 1));
    }

    @Test
    void evictedExplorerSetStillSeesAQueuedRecord(@TempDir Path directory) {
        UUID alex = UUID.randomUUID();
        UUID steve = UUID.randomUUID();
        MapStorage storage = new MapStorage(directory, 16, 1);
        // Neither record is flushed, so a cache miss has to consult the pending queue.
        storage.addExplorer("minecraft:overworld", 0, 0, alex);
        storage.addExplorer("minecraft:overworld", 1, 1, steve);

        assertEquals(Set.of(alex), storage.getExplorers("minecraft:overworld", 0, 0));
    }

    @Test
    void regionScanListsOnlyChunksWithColors(@TempDir Path directory) {
        MapStorage storage = new MapStorage(directory);
        // Two chunks in region 0,0 and one in region -1,1.
        storage.updateChunk("minecraft:overworld", 0, 0, colors(1));
        storage.updateChunk("minecraft:overworld", 31, 12, colors(2));
        storage.updateChunk("minecraft:overworld", -32, 32, colors(3));
        storage.flushPending();

        var first = storage.getRegionChunkPositions("minecraft:overworld", 0, 0);
        assertEquals(2, first.size());
        assertTrue(first.stream().anyMatch(position -> position.chunkX() == 0 && position.chunkZ() == 0));
        assertTrue(first.stream().anyMatch(position -> position.chunkX() == 31 && position.chunkZ() == 12));

        var second = storage.getRegionChunkPositions("minecraft:overworld", -1, 1);
        assertEquals(1, second.size());
        assertEquals(-32, second.get(0).chunkX());
        assertEquals(32, second.get(0).chunkZ());

        assertTrue(storage.getRegionChunkPositions("minecraft:overworld", 5, 5).isEmpty());
    }

    @Test
    void regionScanOnANewStorageFindsNothing(@TempDir Path directory) {
        MapStorage storage = new MapStorage(directory);
        assertTrue(storage.getRegionChunkPositions("minecraft:overworld", 0, 0).isEmpty());
    }
}

package com.runterya.worldmap.backend;

import java.io.IOException;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.Queue;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MapStorage {
    private static final Logger LOGGER = LoggerFactory.getLogger("worldmap");
    /** Size of one explorer record: chunk key, then the two halves of the player UUID. */
    private static final int EXPLORER_RECORD_BYTES = Long.BYTES * 3;
    private static final int MAX_CHUNKS_PER_FLUSH = 512;
    /** Color cache size. Chunks beyond this are read back from the region files on demand. */
    private static final int MAX_CACHED_CHUNKS = 32768;
    private static final int MAX_EXPLORERS_PER_FLUSH = 4096;
    /**
     * Explorer sets kept in memory at once. The explorer records stay on disk, so an evicted
     * chunk is read back from {@code explorers.dat} when it is needed again.
     */
    private static final int MAX_CACHED_EXPLORER_SETS = 16384;
    private final Path storageDir;
    public record ChunkPosition(String dimension, int chunkX, int chunkZ) {}
    private record DimensionChunkKey(String dimension, long chunkKey) {}
    // Cache of loaded chunk colors, isolated by dimension and chunk coordinates.
    // Access order is tracked so the least recently used chunks are dropped first; the
    // region files stay authoritative, so an evicted chunk is simply read again later.
    private final Map<DimensionChunkKey, int[]> chunks;
    // Explorer sets are cached the same way. Access order lets the least recently used sets go;
    // a miss is served by scanning explorers.dat, which is also where the data lives.
    private final Map<DimensionChunkKey, Set<UUID>> explorers;
    private final Set<String> repairedExplorerFiles = new java.util.HashSet<>();
    /** Record count after the last explorers.dat compaction, per dimension. */
    private final Map<String, Long> explorerCompactionBaseline = new java.util.HashMap<>();
    /** Parsed explorers.dat per dimension, reused while the file size is unchanged. */
    private final Map<String, DiscoveredIndex> discoveredIndexes = new java.util.HashMap<>();
    private record DiscoveredIndex(long fileSize, List<ChunkPosition> positions) {}
    private final Map<DimensionChunkKey, int[]> dirtyChunks = new ConcurrentHashMap<>();
    private final Queue<ExplorerRecord> dirtyExplorers = new ConcurrentLinkedQueue<>();
    private record ExplorerRecord(String dimension, long chunkKey, UUID playerId) {}
    private record RegionKey(String dimension, int regionX, int regionZ) {}

    public MapStorage(Path storageDir) {
        this(storageDir, MAX_CACHED_CHUNKS, MAX_CACHED_EXPLORER_SETS);
    }

    /** Visible for tests so the eviction paths can be exercised with tiny limits. */
    MapStorage(Path storageDir, int maxCachedChunks, int maxCachedExplorerSets) {
        this.storageDir = storageDir;
        this.chunks = new java.util.LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<DimensionChunkKey, int[]> eldest) {
                return size() > maxCachedChunks;
            }
        };
        this.explorers = new java.util.LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<DimensionChunkKey, Set<UUID>> eldest) {
                return size() > maxCachedExplorerSets;
            }
        };
        try {
            Files.createDirectories(storageDir);
        } catch (IOException e) {
            LOGGER.error("Could not create the world map storage directory {}", storageDir, e);
        }
    }

    /** Where this storage keeps its region files; used by the stats command. */
    public Path getStorageDirectory() {
        return storageDir;
    }

    public synchronized void updateChunk(String dimension, int chunkX, int chunkZ, int[] colors) {
        long key = (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
        DimensionChunkKey dimensionChunkKey = new DimensionChunkKey(dimension, key);
        int[] copy = colors.clone();
        chunks.put(dimensionChunkKey, copy);
        dirtyChunks.put(dimensionChunkKey, copy);
    }

    public synchronized int[] getChunk(String dimension, int chunkX, int chunkZ) {
        long key = (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
        DimensionChunkKey dimensionChunkKey = new DimensionChunkKey(dimension, key);
        int[] colors = chunks.get(dimensionChunkKey);
        if (colors == null) {
            // A chunk can be evicted from the cache while its write is still queued. Prefer that
            // fresh copy over the older one still on disk.
            colors = dirtyChunks.get(dimensionChunkKey);
            if (colors == null) {
                colors = loadChunk(dimension, chunkX, chunkZ);
            }
            if (colors != null) {
                chunks.put(dimensionChunkKey, colors);
            }
        }
        return colors;
    }

    public synchronized Set<UUID> addExplorer(String dimension, int chunkX, int chunkZ, UUID playerId) {
        long key = (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
        Set<UUID> chunkExplorers = explorerSet(dimension, key);
        if (chunkExplorers.add(playerId)) {
            dirtyExplorers.add(new ExplorerRecord(dimension, key, playerId));
        }
        return Set.copyOf(chunkExplorers);
    }

    /**
     * Returns the cached explorer set for a chunk, loading it from disk on a cache miss.
     * The returned set is mutable and owned by this storage; callers copy it.
     */
    private Set<UUID> explorerSet(String dimension, long key) {
        DimensionChunkKey dimensionChunkKey = new DimensionChunkKey(dimension, key);
        Set<UUID> cached = explorers.get(dimensionChunkKey);
        if (cached != null) return cached;
        Set<UUID> loaded = new java.util.HashSet<>(readExplorersForChunk(dimension, key));
        explorers.put(dimensionChunkKey, loaded);
        return loaded;
    }

    /** Reads the records of a single chunk. Explorer sets are not loaded per dimension any more. */
    private Set<UUID> readExplorersForChunk(String dimension, long chunkKey) {
        Set<UUID> found = new java.util.HashSet<>();
        // A record can be queued for the next flush but not written yet, and its cache entry may
        // have been evicted meanwhile, so the pending queue is part of the answer.
        for (ExplorerRecord record : dirtyExplorers) {
            if (record.chunkKey() == chunkKey && record.dimension().equals(dimension)) {
                found.add(record.playerId());
            }
        }
        Path file = getDimensionDirectory(dimension).resolve("explorers.dat");
        if (!Files.exists(file)) return found;
        repairExplorerFile(dimension, file);
        try (DataInputStream input = new DataInputStream(Files.newInputStream(file))) {
            while (input.available() >= EXPLORER_RECORD_BYTES) {
                long key = input.readLong();
                UUID playerId = new UUID(input.readLong(), input.readLong());
                if (key == chunkKey) found.add(playerId);
            }
        } catch (IOException exception) {
            LOGGER.warn("Could not read explorer records for {}", dimension, exception);
        }
        return found;
    }

    /** Flush accumulated map updates, grouping color writes by region file. */    public synchronized void flushPending() {
        Map<RegionKey, List<Map.Entry<DimensionChunkKey, int[]>>> byRegion = new java.util.HashMap<>();
        int chunkCount = 0;
        for (Map.Entry<DimensionChunkKey, int[]> entry : dirtyChunks.entrySet()) {
            if (chunkCount++ >= MAX_CHUNKS_PER_FLUSH) break;
            DimensionChunkKey key = entry.getKey();
            int chunkX = (int) (key.chunkKey() >> 32);
            int chunkZ = (int) key.chunkKey();
            byRegion.computeIfAbsent(new RegionKey(key.dimension(), chunkX >> 5, chunkZ >> 5),
                ignored -> new ArrayList<>()).add(Map.entry(key, entry.getValue()));
        }
        byRegion.forEach((region, entries) -> {
            if (saveRegionChunks(region, entries)) {
                for (Map.Entry<DimensionChunkKey, int[]> entry : entries) {
                    dirtyChunks.remove(entry.getKey(), entry.getValue());
                }
            }
        });

        Map<String, List<ExplorerRecord>> byDimension = new java.util.HashMap<>();
        ExplorerRecord explorer;
        int explorerCount = 0;
        while (explorerCount++ < MAX_EXPLORERS_PER_FLUSH && (explorer = dirtyExplorers.poll()) != null) {
            byDimension.computeIfAbsent(explorer.dimension(), ignored -> new ArrayList<>()).add(explorer);
        }
        byDimension.forEach((dimension, records) -> {
            if (!saveExplorerRecords(dimension, records)) dirtyExplorers.addAll(records);
        });
    }

    public synchronized boolean hasPendingWrites() {
        return !dirtyChunks.isEmpty() || !dirtyExplorers.isEmpty();
    }

    private boolean saveRegionChunks(RegionKey region, List<Map.Entry<DimensionChunkKey, int[]>> entries) {
        Path file = getRegionFile(region.dimension(), region.regionX(), region.regionZ());
        try {
            Files.createDirectories(file.getParent());
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
                ByteBuffer buffer = ByteBuffer.allocate(1024);
                for (Map.Entry<DimensionChunkKey, int[]> entry : entries) {
                    int chunkX = (int) (entry.getKey().chunkKey() >> 32);
                    int chunkZ = (int) entry.getKey().chunkKey();
                    raf.seek(((long) ((chunkZ & 31) * 32 + (chunkX & 31))) * 1024L);
                    buffer.clear();
                    for (int color : entry.getValue()) buffer.putInt(color);
                    raf.write(buffer.array());
                }
            }
            return true;
        } catch (IOException exception) {
            LOGGER.error("Could not write map region file {}", file, exception);
            return false;
        }
    }

    private boolean saveExplorerRecords(String dimension, List<ExplorerRecord> records) {
        Path file = getDimensionDirectory(dimension).resolve("explorers.dat");
        try {
            Files.createDirectories(file.getParent());
            try (DataOutputStream output = new DataOutputStream(Files.newOutputStream(file,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND))) {
                for (ExplorerRecord record : records) {
                    output.writeLong(record.chunkKey());
                    output.writeLong(record.playerId().getMostSignificantBits());
                    output.writeLong(record.playerId().getLeastSignificantBits());
                }
            }
            compactExplorersIfNeeded(dimension, file);
            return true;
        } catch (IOException exception) {
            LOGGER.error("Could not write explorer records for {}", dimension, exception);
            return false;
        }
    }

    /**
     * Explorer records are append-only, so repeated visits can duplicate them. Compact the file
     * once it has clearly grown, which keeps its size proportional to the explored area.
     */
    private void compactExplorersIfNeeded(String dimension, Path file) {
        long baseline = explorerCompactionBaseline.getOrDefault(dimension, 0L);
        long updated = com.runterya.worldmap.util.ExplorerFile.compactIfNeeded(file, baseline, 0L);
        if (updated == baseline) return;
        explorerCompactionBaseline.put(dimension, updated);
        // The parsed chunk index was built from the old file; drop it so it is rebuilt.
        discoveredIndexes.remove(dimension);
        LOGGER.debug("Compacted explorer records for {} to {} records", dimension, updated);
    }

    public synchronized Set<UUID> getExplorers(String dimension, int chunkX, int chunkZ) {
        long key = (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
        return Set.copyOf(explorerSet(dimension, key));
    }

    /**
     * Lists every chunk that has an explorer record, without the UUID sets. The parsed list is
     * cached per dimension and rebuilt only when {@code explorers.dat} grows, so the join scan
     * does not repeat while the map is unchanged.
     */
    public synchronized List<ChunkPosition> getDiscoveredChunkPositions() {
        List<ChunkPosition> discovered = new ArrayList<>();
        Set<DimensionChunkKey> seen = new java.util.HashSet<>();
        try (var paths = Files.list(storageDir)) {
            for (Path directory : paths.filter(Files::isDirectory).toList()) {
                String name = directory.getFileName().toString();
                if (!name.startsWith("dim_")) continue;
                final String dimension;
                try {
                    dimension = new String(Base64.getUrlDecoder().decode(name.substring(4)), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException exception) {
                    continue;
                }
                Path file = directory.resolve("explorers.dat");
                if (!Files.exists(file)) continue;
                repairExplorerFile(dimension, file);
                long fileSize = Files.size(file);
                DiscoveredIndex index = discoveredIndexes.get(dimension);
                if (index == null || index.fileSize() != fileSize) {
                    index = new DiscoveredIndex(fileSize, readExploredPositions(dimension, file));
                    discoveredIndexes.put(dimension, index);
                }
                for (ChunkPosition position : index.positions()) {
                    discovered.add(position);
                    seen.add(new DimensionChunkKey(dimension, chunkKey(position.chunkX(), position.chunkZ())));
                }
            }
        } catch (IOException exception) {
            LOGGER.warn("Could not list world map storage directories in {}", storageDir, exception);
        }
        // Records queued since the last flush are not in the files yet.
        for (ExplorerRecord record : dirtyExplorers) {
            DimensionChunkKey key = new DimensionChunkKey(record.dimension(), record.chunkKey());
            if (seen.add(key)) {
                discovered.add(new ChunkPosition(record.dimension(),
                    (int) (record.chunkKey() >> 32), (int) record.chunkKey()));
            }
        }
        return discovered;
    }

    private List<ChunkPosition> readExploredPositions(String dimension, Path file) {
        Map<Long, ChunkPosition> positions = new java.util.LinkedHashMap<>();
        try (DataInputStream input = new DataInputStream(Files.newInputStream(file))) {
            while (input.available() >= EXPLORER_RECORD_BYTES) {
                long key = input.readLong();
                input.readLong();
                input.readLong();
                positions.computeIfAbsent(key, ignored ->
                    new ChunkPosition(dimension, (int) (key >> 32), (int) key));
            }
        } catch (IOException exception) {
            LOGGER.warn("Could not read explorer records for {}", dimension, exception);
        }
        return List.copyOf(positions.values());
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xffffffffL);
    }

    /**
     * Lists the chunks of one region that hold map colors by scanning the region file once.
     * Used when a client asks for the area it is looking at, so only real data is queued
     * instead of every possible slot.
     */
    public synchronized List<ChunkPosition> getRegionChunkPositions(String dimension, int regionX, int regionZ) {
        List<ChunkPosition> positions = new ArrayList<>();
        Path file = getRegionFile(dimension, regionX, regionZ);
        if (!Files.exists(file) && "minecraft:overworld".equals(dimension)) {
            Path legacyFile = storageDir.resolve("r." + regionX + "." + regionZ + ".map");
            if (Files.exists(legacyFile)) file = legacyFile;
        }
        if (!Files.exists(file)) return positions;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long fileLength = raf.length();
            byte[] bytes = new byte[1024];
            for (int slot = 0; slot < 1024; slot++) {
                long offset = (long) slot * 1024;
                if (fileLength < offset + 1024) break;
                raf.seek(offset);
                raf.readFully(bytes);
                if (!hasMapColor(bytes)) continue;
                int chunkX = (regionX << 5) | (slot & 31);
                int chunkZ = (regionZ << 5) | (slot >> 5);
                positions.add(new ChunkPosition(dimension, chunkX, chunkZ));
            }
        } catch (IOException exception) {
            LOGGER.warn("Could not scan map region {} for chunk positions", file, exception);
        }
        return positions;
    }

    /** True when any stored color of the chunk differs from the empty pixel. */
    private static boolean hasMapColor(byte[] slot) {
        ByteBuffer buffer = ByteBuffer.wrap(slot);
        for (int offset = 0; offset < slot.length; offset += Long.BYTES) {
            if (buffer.getLong(offset) != 0L) return true;
        }
        return false;
    }

    /**
     * Drops a trailing partial record so a half-written {@code explorers.dat} cannot be read as
     * garbage. Records are fixed size, so anything past the last whole record is discarded.
     */
    private void repairExplorerFile(String dimension, Path file) {
        if (!repairedExplorerFiles.add(dimension)) return;
        try {
            long size = Files.size(file);
            long remainder = size % EXPLORER_RECORD_BYTES;
            if (remainder == 0) return;
            long repairedSize = size - remainder;
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
                raf.setLength(repairedSize);
            }
            LOGGER.warn("Explorer records for {} ended with {} unusable bytes; truncated {} to {} bytes",
                dimension, remainder, file, repairedSize);
        } catch (IOException exception) {
            LOGGER.warn("Could not repair explorer records for {}", dimension, exception);
        }
    }

    private Path getRegionFile(String dimension, int rx, int rz) {
        return getDimensionDirectory(dimension).resolve("r." + rx + "." + rz + ".map");
    }

    private Path getDimensionDirectory(String dimension) {
        String encodedDimension = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(dimension.getBytes(StandardCharsets.UTF_8));
        return storageDir.resolve("dim_" + encodedDimension);
    }

    private synchronized int[] loadChunk(String dimension, int chunkX, int chunkZ) {
        int rx = chunkX >> 5;
        int rz = chunkZ >> 5;
        int lx = chunkX & 31;
        int lz = chunkZ & 31;
        int offset = (lz * 32 + lx) * 1024;

        Path file = getRegionFile(dimension, rx, rz);
        // Before dimensions were part of storage keys, server map regions lived
        // directly in the storage root. Treat those legacy files as Overworld.
        if (!Files.exists(file) && "minecraft:overworld".equals(dimension)) {
            Path legacyFile = storageDir.resolve("r." + rx + "." + rz + ".map");
            if (Files.exists(legacyFile)) file = legacyFile;
        }
        if (!Files.exists(file)) return null;

        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            if (raf.length() >= offset + 1024) {
                raf.seek(offset);
                byte[] bytes = new byte[1024];
                raf.readFully(bytes);
                
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                int[] colors = new int[256];
                boolean empty = true;
                for (int i = 0; i < 256; i++) {
                    colors[i] = buf.getInt();
                    if (colors[i] != 0) {
                        empty = false;
                    }
                }
                if (empty) return null;
                
                return colors;
            }
        } catch (IOException e) {
            LOGGER.warn("Could not read map chunk {} {} {}", dimension, chunkX, chunkZ, e);
        }
        return null;
    }
}

package com.runterya.worldmap.client;

import com.runterya.worldmap.WorldMapConfig;

/**
 * Central place for the client-side cache limits.
 *
 * <p>Both caches are pure caches: region textures can be rebuilt from chunk data, and chunk
 * data can be read back from disk. Lowering the limits therefore only costs a little extra
 * rebuilding, which is what {@code lowMemoryMode} trades for a much smaller footprint.
 */
public final class ClientMemoryBudget {
    private static final int NORMAL_REGION_TEXTURES = 128;
    private static final int LOW_REGION_TEXTURES = 32;
    private static final int NORMAL_CACHED_CHUNKS = 32_768;
    private static final int LOW_CACHED_CHUNKS = 8_192;

    private ClientMemoryBudget() {}

    public static int maxRegionTextures() {
        return WorldMapConfig.isLowMemoryMode() ? LOW_REGION_TEXTURES : NORMAL_REGION_TEXTURES;
    }

    public static int maxCachedChunks() {
        return WorldMapConfig.isLowMemoryMode() ? LOW_CACHED_CHUNKS : NORMAL_CACHED_CHUNKS;
    }
}

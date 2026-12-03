package com.mozi1924.yefira.compat;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * Version-specific abstraction interface for Level and Registry operations.
 * Handles discrepancies such as ResourceLocation vs Identifier,
 * getMinSection() vs getMinSectionY(), and Biome registry extraction.
 */
public interface ILevelCompat {

    /**
     * Extracts the namespaced ID (e.g. "minecraft:overworld") from an active Level.
     */
    String getDimensionId(Level level);

    /**
     * Extracts the namespaced ID from a Level ResourceKey.
     */
    String getDimensionId(ResourceKey<Level> dimension);

    /**
     * Parses a dimension string into a Level ResourceKey.
     */
    ResourceKey<Level> parseDimensionKey(String dimStr);

    /**
     * Retrieves the namespaced ID of the biome at the given BlockPos.
     */
    String getBiomeId(Level level, BlockPos pos);

    /**
     * Returns the minimum chunk section coordinate on the Y axis.
     */
    int getMinSectionY(Level level);

    /**
     * Returns the maximum chunk section coordinate on the Y axis.
     */
    int getMaxSectionY(Level level);

    /**
     * Checks if the command source has administrative/operator permissions.
     */
    boolean hasAdminPermission(net.minecraft.commands.CommandSourceStack source);

    /**
     * Retrieves the 64 quart biomes (4x4x4) for the given section (secX, secY, secZ).
     * Returns an array of 64 namespaced biome IDs indexed as (qy &lt;&lt; 4) | (qz &lt;&lt; 2) | qx.
     */
    String[] getSectionQuartBiomes(Level level, int secX, int secY, int secZ);

    /**
     * Serializes a BlockEntity to raw uncompressed Minecraft NBT bytes ({@code NbtIo.write}
     * format over {@code be.saveWithId(...)}) if its registry type ID is in
     * {@code subscribedBlockEntityIds}, or returns {@code null} otherwise.
     */
    default byte[] serializeBlockEntityNbt(
            Level level,
            net.minecraft.world.level.block.entity.BlockEntity be,
            java.util.Set<String> subscribedBlockEntityIds
    ) {
        return null;
    }

    /**
     * Scans non-block static entities inside {@code selection} whose registry type ID is in
     * {@code subscribedEntityIds}, returning their UUID and raw Minecraft NBT bytes
     * ({@code NbtIo.write} format) for native Rust decoding.
     */
    default java.util.List<com.mozi1924.yefira.encoder.StaticEntitySnapshot> scanStaticEntities(
            Level level,
            com.mozi1924.yefira.selection.SelectionBox selection,
            java.util.Set<String> subscribedEntityIds
    ) {
        return java.util.Collections.emptyList();
    }

    /** Total pixel count ({@code 128 * 128 = 16,384}) of a vanilla filled map. */
    int MAP_PIXEL_COUNT = 16384;

    /**
     * Computes a zero-allocation 64-bit fingerprint for a raw 128x128 vanilla MapColor byte array.
     * Returns {@code 0L} if {@code colors} is null or has an invalid length; valid hashes are
     * guaranteed non-zero.
     */
    static long hashMapColors(byte[] colors) {
        if (colors == null || colors.length != MAP_PIXEL_COUNT) {
            return 0L;
        }
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < MAP_PIXEL_COUNT; i++) {
            h ^= (colors[i] & 0xFFL);
            h *= 0x100000001b3L;
        }
        return h == 0L ? 1L : h;
    }

    /**
     * Reads the raw 128x128 (16,384-byte) vanilla MapColor index array for {@code mapId}
     * from the active {@link Level} (works on both {@code ServerLevel} and {@code ClientLevel}),
     * or returns {@code null} if the map is not loaded in memory.
     */
    default byte[] getFilledMapColors(Level level, int mapId) {
        return null;
    }

    /**
     * Computes a zero-allocation 64-bit fingerprint directly over the loaded map's color array
     * without cloning, or returns {@code 0L} if the map is not loaded in memory.
     */
    default long getFilledMapColorsHash(Level level, int mapId) {
        return hashMapColors(getFilledMapColors(level, mapId));
    }

}

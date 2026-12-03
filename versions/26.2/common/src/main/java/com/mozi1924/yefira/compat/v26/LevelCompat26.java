package com.mozi1924.yefira.compat.v26;

import com.mozi1924.yefira.compat.ILevelCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

public class LevelCompat26 implements ILevelCompat {
    @Override
    public String getDimensionId(Level level) {
        return level.dimension().identifier().toString();
    }

    @Override
    public String getDimensionId(ResourceKey<Level> dimension) {
        return dimension.identifier().toString();
    }

    @Override
    public ResourceKey<Level> parseDimensionKey(String dimStr) {
        if (dimStr == null || dimStr.isBlank()) {
            return null;
        }
        try {
            // Unlike ResourceLocation.tryParse in older eras, Identifier.parse
            // throws on malformed input. A bad dimension in a saved selection
            // must not abort the whole selection load.
            Identifier dimId = Identifier.parse(dimStr);
            return ResourceKey.create(Registries.DIMENSION, dimId);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String getBiomeId(Level level, BlockPos pos) {
        return level.getBiome(pos).unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains");
    }

    @Override
    public int getMinSectionY(Level level) {
        return level.getMinSectionY();
    }

    @Override
    public int getMaxSectionY(Level level) {
        return level.getMaxSectionY();
    }

    @Override
    public boolean hasAdminPermission(net.minecraft.commands.CommandSourceStack source) {
        if (source.getServer() != null && !source.getServer().isDedicatedServer()) {
            if (source.getEntity() instanceof net.minecraft.server.level.ServerPlayer player) {
                return source.getServer().isSingleplayerOwner(player.nameAndId());
            }
        }
        return source.permissions() != null &&
                source.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
    }

    @Override
    public String[] getSectionQuartBiomes(Level level, int secX, int secY, int secZ) {
        String[] biomes = new String[64];
        net.minecraft.world.level.chunk.LevelChunk chunk = level.getChunk(secX, secZ);
        net.minecraft.world.level.chunk.LevelChunkSection section = null;
        if (chunk != null) {
            int secIdx = level.getSectionIndexFromSectionY(secY);
            net.minecraft.world.level.chunk.LevelChunkSection[] sections = chunk.getSections();
            if (secIdx >= 0 && secIdx < sections.length) {
                section = sections[secIdx];
            }
        }

        if (section != null && section.getBiomes() != null) {
            var palettedContainer = section.getBiomes();
            for (int qy = 0; qy < 4; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        int idx = (qy << 4) | (qz << 2) | qx;
                        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> holder = palettedContainer.get(qx, qy, qz);
                        String biomeId = holder.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains");
                        biomes[idx] = biomeId;
                    }
                }
            }
        } else {
            for (int qy = 0; qy < 4; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        int idx = (qy << 4) | (qz << 2) | qx;
                        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> holder = level.getNoiseBiome((secX << 2) + qx, (secY << 2) + qy, (secZ << 2) + qz);
                        String biomeId = holder.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains");
                        biomes[idx] = biomeId;
                    }
                }
            }
        }
        return biomes;
    }

    @Override
    public byte[] serializeBlockEntityNbt(
            Level level,
            net.minecraft.world.level.block.entity.BlockEntity be,
            java.util.Set<String> subscribedBlockEntityIds
    ) {
        if (level == null || be == null || subscribedBlockEntityIds == null || subscribedBlockEntityIds.isEmpty()) {
            return null;
        }
        var key = net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
        if (key == null || !subscribedBlockEntityIds.contains(key.toString())) {
            return null;
        }
        try {
            var writer = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                    net.minecraft.util.ProblemReporter.DISCARDING,
                    level.registryAccess()
            );
            be.saveWithId(writer);
            net.minecraft.nbt.CompoundTag tag = writer.buildResult();
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(256);
            net.minecraft.nbt.NbtIo.write(tag, new java.io.DataOutputStream(baos));
            return baos.toByteArray();
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public java.util.List<com.mozi1924.yefira.encoder.StaticEntitySnapshot> scanStaticEntities(
            Level level,
            com.mozi1924.yefira.selection.SelectionBox selection,
            java.util.Set<String> subscribedEntityIds
    ) {
        if (level == null || selection == null || subscribedEntityIds == null || subscribedEntityIds.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        BlockPos min = selection.getMin();
        BlockPos max = selection.getMax();
        net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(
                min.getX(), min.getY(), min.getZ(),
                max.getX() + 1.0, max.getY() + 1.0, max.getZ() + 1.0
        );
        java.util.List<net.minecraft.world.entity.Entity> entities = level.getEntities(
                (net.minecraft.world.entity.Entity) null,
                box,
                entity -> {
                    var key = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
                    return key != null && subscribedEntityIds.contains(key.toString());
                }
        );
        if (entities.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.List<com.mozi1924.yefira.encoder.StaticEntitySnapshot> out = new java.util.ArrayList<>(entities.size());
        for (net.minecraft.world.entity.Entity entity : entities) {
            try {
                var key = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
                String typeId = key != null ? key.toString() : "";
                var writer = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                        net.minecraft.util.ProblemReporter.DISCARDING,
                        entity.registryAccess()
                );
                if (!entity.saveAsPassenger(writer)) {
                    writer.putString("id", typeId);
                    entity.saveWithoutId(writer);
                }
                net.minecraft.nbt.CompoundTag tag = writer.buildResult();
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(256);
                net.minecraft.nbt.NbtIo.write(tag, new java.io.DataOutputStream(baos));
                out.add(new com.mozi1924.yefira.encoder.StaticEntitySnapshot(entity.getStringUUID(), baos.toByteArray()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @Override
    public byte[] getFilledMapColors(Level level, int mapId) {
        if (level == null) {
            return null;
        }
        net.minecraft.world.level.saveddata.maps.MapItemSavedData data =
                level.getMapData(new net.minecraft.world.level.saveddata.maps.MapId(mapId));
        if (data == null || data.colors == null || data.colors.length != MAP_PIXEL_COUNT) {
            return null;
        }
        return data.colors.clone();
    }

    @Override
    public long getFilledMapColorsHash(Level level, int mapId) {
        if (level == null) {
            return 0L;
        }
        net.minecraft.world.level.saveddata.maps.MapItemSavedData data =
                level.getMapData(new net.minecraft.world.level.saveddata.maps.MapId(mapId));
        return data == null ? 0L : ILevelCompat.hashMapColors(data.colors);
    }

}

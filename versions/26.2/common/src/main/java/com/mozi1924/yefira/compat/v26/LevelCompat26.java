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
    public String serializeBlockEntityJson(net.minecraft.world.level.block.entity.BlockEntity be) {
        if (be instanceof net.minecraft.world.level.block.entity.DecoratedPotBlockEntity pot) {
            net.minecraft.world.level.block.entity.PotDecorations dec = pot.getDecorations();
            return com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeDecoratedPot(
                    getItemKey(dec.back()),
                    getItemKey(dec.left()),
                    getItemKey(dec.right()),
                    getItemKey(dec.front())
            );
        }
        if (be instanceof net.minecraft.world.level.block.entity.SkullBlockEntity skull) {
            String path = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()).getPath();
            String kind = com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.resolveSkullKind(path);
            Integer rot = null;
            if (be.getBlockState().hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.ROTATION_16)) {
                rot = be.getBlockState().getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.ROTATION_16);
            }
            net.minecraft.world.item.component.ResolvableProfile resProfile = skull.getOwnerProfile();
            com.mojang.authlib.GameProfile profile = resProfile != null ? resProfile.partialProfile() : null;
            String name = null;
            String id = null;
            String skinBase64 = null;
            if (profile != null) {
                name = profile.name();
                if (profile.id() != null) {
                    id = profile.id().toString();
                }
                var props = profile.properties();
                if (props != null) {
                    var textures = props.get("textures");
                    if (textures != null && !textures.isEmpty()) {
                        for (var p : textures) {
                            skinBase64 = p.value();
                            break;
                        }
                    }
                }
            }
            return com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeSkull(
                    kind,
                    rot,
                    name,
                    id,
                    skinBase64
            );
        }
        if (be instanceof net.minecraft.world.level.block.entity.BannerBlockEntity banner) {
            String baseColor = banner.getBaseColor() != null ? banner.getBaseColor().getName() : "white";
            java.util.List<String[]> patterns = new java.util.ArrayList<>();
            var layers = banner.getPatterns();
            if (layers != null) {
                for (var layer : layers.layers()) {
                    String pat = layer.pattern().unwrapKey()
                            .map(k -> k.identifier().getPath())
                            .orElseGet(() -> layer.pattern().getRegisteredName());
                    String col = layer.color().getName();
                    patterns.add(new String[]{pat, col});
                }
            }
            return com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeBanner(baseColor, patterns);
        }
        if (be instanceof net.minecraft.world.level.block.entity.ShelfBlockEntity shelf) {
            var items = shelf.getItems();
            String[] slots = new String[3];
            for (int i = 0; i < Math.min(3, items.size()); i++) {
                net.minecraft.world.item.ItemStack stack = items.get(i);
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                var itemKey = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem());
                if (itemKey == null) {
                    continue;
                }
                String itemId = itemKey.toString();
                String path = itemKey.getPath();
                String embeddedBe = null;
                if (path.endsWith("_head") || path.endsWith("_skull")) {
                    String kind = com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.resolveSkullKind(path);
                    var resProfile = stack.get(net.minecraft.core.component.DataComponents.PROFILE);
                    com.mojang.authlib.GameProfile profile = resProfile != null ? resProfile.partialProfile() : null;
                    String pName = null;
                    String pId = null;
                    String skinBase64 = null;
                    if (profile != null) {
                        pName = profile.name();
                        if (profile.id() != null) pId = profile.id().toString();
                        var props = profile.properties();
                        if (props != null) {
                            var textures = props.get("textures");
                            if (textures != null) {
                                for (var p : textures) {
                                    skinBase64 = p.value();
                                    break;
                                }
                            }
                        }
                    }
                    embeddedBe = com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeSkull(kind, null, pName, pId, skinBase64);
                } else if (path.endsWith("_banner")) {
                    String baseColor = path.substring(0, path.length() - 7);
                    java.util.List<String[]> patterns = new java.util.ArrayList<>();
                    var layers = stack.get(net.minecraft.core.component.DataComponents.BANNER_PATTERNS);
                    if (layers != null) {
                        for (var layer : layers.layers()) {
                            String pat = layer.pattern().unwrapKey()
                                    .map(k -> k.identifier().getPath())
                                    .orElseGet(() -> layer.pattern().getRegisteredName());
                            patterns.add(new String[]{pat, layer.color().getName()});
                        }
                    }
                    embeddedBe = com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeBanner(baseColor, patterns);
                } else if ("decorated_pot".equals(path)) {
                    var dec = stack.get(net.minecraft.core.component.DataComponents.POT_DECORATIONS);
                    if (dec != null) {
                        embeddedBe = com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeDecoratedPot(
                                getItemKey(dec.back()),
                                getItemKey(dec.left()),
                                getItemKey(dec.right()),
                                getItemKey(dec.front())
                        );
                    }
                }
                Integer dyedColor = null;
                var dyed = stack.get(net.minecraft.core.component.DataComponents.DYED_COLOR);
                if (dyed != null) {
                    dyedColor = dyed.rgb();
                }
                String itemModelOverride = null;
                var itemModelId = stack.get(net.minecraft.core.component.DataComponents.ITEM_MODEL);
                if (itemModelId != null) {
                    String modelStr = itemModelId.toString();
                    if (!modelStr.equals(itemId)) {
                        itemModelOverride = modelStr;
                    }
                }
                java.util.Map<String, String> blockStateProps = null;
                var bsComp = stack.get(net.minecraft.core.component.DataComponents.BLOCK_STATE);
                if (bsComp != null && !bsComp.isEmpty()) {
                    blockStateProps = bsComp.properties();
                }
                slots[i] = com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeFramedItem(itemId, itemModelOverride, blockStateProps, embeddedBe, dyedColor);
            }
            return com.mozi1924.yefira.compat.blockentity.BlockEntitySerializer.serializeShelf(shelf.getAlignItemsToBottom(), slots);
        }
        return null;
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

    private static String getItemKey(java.util.Optional<net.minecraft.world.item.Item> opt) {
        if (opt != null && opt.isPresent()) {
            net.minecraft.world.item.Item item = opt.get();
            if (item != net.minecraft.world.item.Items.AIR && item != net.minecraft.world.item.Items.BRICK) {
                var key = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item);
                return key.toString();
            }
        }
        return "";
    }
}

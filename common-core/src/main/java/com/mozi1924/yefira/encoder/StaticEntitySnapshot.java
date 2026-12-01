package com.mozi1924.yefira.encoder;

/**
 * Snapshot of a non-block static entity (painting, item frame, etc.) inside a selection,
 * carrying its canonical UUID and raw Minecraft NBT bytes ({@code NbtIo.write} format).
 */
public record StaticEntitySnapshot(String uuid, byte[] nbtBytes) {
}

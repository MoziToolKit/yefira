package com.mozi1924.yefira.encoder;

/**
 * Immutable record capturing relative coordinates and raw uncompressed NBT payload of a BlockEntity.
 */
public record EntityEntry(int relX, int relY, int relZ, byte[] payload) {

    public EntityEntry(int relX, int relY, int relZ, byte[] payload) {
        this.relX = relX;
        this.relY = relY;
        this.relZ = relZ;
        this.payload = payload != null ? payload : new byte[0];
    }
}

package com.mozi1924.yefira.network;

import com.mozi1924.yefira.Yefira;
import com.mozi1924.yefira.compat.ClientThread;
import com.mozi1924.yefira.compat.ServerThread;
import com.mozi1924.yefira.compat.VersionCompat;
import com.mozi1924.yefira.encoder.BlockChangeEntry;
import com.mozi1924.yefira.encoder.CanonicalVoxelScanner;
import com.mozi1924.yefira.encoder.EntityEntry;
import com.mozi1924.yefira.encoder.NativeSync;
import com.mozi1924.yefira.encoder.StaticEntitySnapshot;
import com.mozi1924.yefira.selection.SelectionBox;
import com.mozi1924.yefira.selection.SelectionManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Coordinates game-thread baseline scanning and queued incremental block / block-entity delta
 * submission to the native Rust {@code LiveSyncServer}.
 */
final class BaselineAndDeltaStreamer {

    private static final int MAX_PENDING_DELTA_CHANGES = 262_144;
    private static final long CLIENT_SCAN_TIMEOUT_MILLIS = 30_000L;
    private static final long BASELINE_SCAN_TIMEOUT_SECONDS =
            TimeUnit.MILLISECONDS.toSeconds(CanonicalVoxelScanner.DEFAULT_MAX_SCAN_MILLIS) + 10L;

    private final Map<BlockPos, BlockChangeEntry> pendingDeltaChanges = new LinkedHashMap<>();
    private SelectionBox pendingDeltaSelection;
    private final Set<BlockPos> trackedEntityPositions = Collections.newSetFromMap(new ConcurrentHashMap<>());

    void streamBaseline(
            long handle,
            long clientId,
            Level level,
            SelectionBox selection,
            Set<String> subscribed,
            Set<String> subscribedBlockEntities,
            StaticEntitySyncTracker staticTracker,
            BooleanSupplier isRunning
    ) {
        if (handle == 0 || !isRunning.getAsBoolean() || level == null || selection == null) {
            return;
        }

        try {
            record CombinedBaselineScan(
                    CanonicalVoxelScanner.BaselineScanResult voxels,
                    List<StaticEntitySnapshot> staticEntities
            ) {}

            CompletableFuture<CombinedBaselineScan> scanFuture = new CompletableFuture<>();
            boolean clientLevel = level.isClientSide();
            Runnable scanTask = () -> {
                try {
                    String dimension = VersionCompat.level().getDimensionId(level);
                    CanonicalVoxelScanner.BaselineScanResult voxelScan = CanonicalVoxelScanner.scanBaseline(
                            level, selection, dimension,
                            () -> !isRunning.getAsBoolean(),
                            clientLevel ? CLIENT_SCAN_TIMEOUT_MILLIS : CanonicalVoxelScanner.DEFAULT_MAX_SCAN_MILLIS,
                            subscribedBlockEntities
                    );
                    List<StaticEntitySnapshot> staticEntities = subscribed.isEmpty()
                            ? Collections.emptyList()
                            : VersionCompat.level().scanStaticEntities(level, selection, subscribed);
                    scanFuture.complete(new CombinedBaselineScan(voxelScan, staticEntities));
                } catch (Throwable t) {
                    scanFuture.completeExceptionally(t);
                }
            };

            if (clientLevel) {
                ClientThread.executeChecked(scanTask);
            } else {
                ServerThread.executeChecked(scanTask);
            }

            CombinedBaselineScan combined = scanFuture.get(BASELINE_SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (combined == null || combined.voxels() == null || !isRunning.getAsBoolean()) {
                return;
            }
            CanonicalVoxelScanner.BaselineScanResult scan = combined.voxels();

            int numEntities = scan.entities != null ? scan.entities.size() : 0;
            int[] entityCoords = new int[numEntities * 3];
            byte[][] entityPayloads = new byte[numEntities][];
            for (int i = 0; i < numEntities; i++) {
                EntityEntry ee = scan.entities.get(i);
                entityCoords[i * 3] = ee.relX();
                entityCoords[i * 3 + 1] = ee.relY();
                entityCoords[i * 3 + 2] = ee.relZ();
                entityPayloads[i] = ee.payload();
            }

            NativeSync.nativeServerSubmitBaseline(
                    handle,
                    clientId,
                    scan.minPos.getX(), scan.minPos.getY(), scan.minPos.getZ(),
                    scan.sizeX, scan.sizeY, scan.sizeZ,
                    scan.dimension,
                    scan.voxelIndices,
                    scan.blockPalette.toArray(new String[0]),
                    scan.biomeIndices,
                    scan.biomePalette.toArray(new String[0]),
                    entityCoords,
                    entityPayloads
            );

            if (!subscribed.isEmpty()) {
                staticTracker.publishBaseline(
                        handle,
                        clientId,
                        level,
                        clientLevel,
                        combined.staticEntities(),
                        isRunning
                );
            }
        } catch (Exception e) {
            Yefira.LOGGER.error("Failed to stream baseline for client " + clientId, e);
        }
    }

    void queueDeltaUpdate(SelectionBox selection, BlockChangeEntry change) {
        synchronized (pendingDeltaChanges) {
            if (pendingDeltaSelection != null && !sameBounds(pendingDeltaSelection, selection)) {
                pendingDeltaChanges.clear();
            }
            pendingDeltaSelection = selection;
            pendingDeltaChanges.put(change.pos().immutable(), change);
            if (pendingDeltaChanges.size() > MAX_PENDING_DELTA_CHANGES) {
                pendingDeltaChanges.clear();
            }
        }
    }

    void flushQueuedDeltaUpdates(long handle) {
        List<BlockChangeEntry> changes;
        SelectionBox selection;
        synchronized (pendingDeltaChanges) {
            if (pendingDeltaChanges.isEmpty() || pendingDeltaSelection == null) {
                return;
            }
            selection = pendingDeltaSelection;
            changes = new ArrayList<>(pendingDeltaChanges.values());
            pendingDeltaChanges.clear();
            pendingDeltaSelection = null;
        }
        broadcastDeltaUpdate(handle, selection, changes);
    }

    boolean broadcastDeltaUpdate(long handle, SelectionBox selection, List<BlockChangeEntry> changes) {
        if (changes == null || changes.isEmpty()) {
            return true;
        }
        try {
            BlockPos min = selection.getMin();
            int numChanges = changes.size();
            int[] relCoords = new int[numChanges * 3];
            String[] stateStrings = new String[numChanges];

            for (int i = 0; i < numChanges; i++) {
                BlockChangeEntry c = changes.get(i);
                relCoords[i * 3] = c.pos().getX() - min.getX();
                relCoords[i * 3 + 1] = c.pos().getY() - min.getY();
                relCoords[i * 3 + 2] = c.pos().getZ() - min.getZ();
                stateStrings[i] = CanonicalVoxelScanner.normalizeCanonicalBlockState(c.state());
            }

            Level currentLevel = SelectionManager.getInstance().getCurrentLevel();
            List<Integer> entityCoordsList = new ArrayList<>();
            List<byte[]> entityPayloadsList = new ArrayList<>();

            if (currentLevel != null) {
                String[] rawSubscribedBe = NativeSync.nativeServerGetSubscribedBlockEntities(handle);
                Set<String> subscribedBlockEntities = Collections.emptySet();
                if (rawSubscribedBe != null && rawSubscribedBe.length > 0) {
                    subscribedBlockEntities = new HashSet<>(rawSubscribedBe.length);
                    for (String id : rawSubscribedBe) {
                        if (id != null && !id.isEmpty()) {
                            subscribedBlockEntities.add(id);
                        }
                    }
                }
                for (BlockChangeEntry c : changes) {
                    int rx = c.pos().getX() - min.getX();
                    int ry = c.pos().getY() - min.getY();
                    int rz = c.pos().getZ() - min.getZ();
                    boolean hasEntity = false;

                    if (c.state().hasBlockEntity() && !subscribedBlockEntities.isEmpty()) {
                        net.minecraft.world.level.block.entity.BlockEntity be = currentLevel.getBlockEntity(c.pos());
                        if (be != null) {
                            byte[] nbt = VersionCompat.level().serializeBlockEntityNbt(currentLevel, be, subscribedBlockEntities);
                            if (nbt != null && nbt.length > 0) {
                                hasEntity = true;
                                trackedEntityPositions.add(c.pos().immutable());
                                entityCoordsList.add(rx);
                                entityCoordsList.add(ry);
                                entityCoordsList.add(rz);
                                entityPayloadsList.add(nbt);
                            }
                        }
                    }

                    if (!hasEntity && trackedEntityPositions.remove(c.pos())) {
                        entityCoordsList.add(rx);
                        entityCoordsList.add(ry);
                        entityCoordsList.add(rz);
                        entityPayloadsList.add(null);
                    }
                }
            }

            int numEntities = entityPayloadsList.size();
            int[] entityCoords = new int[numEntities * 3];
            for (int i = 0; i < entityCoords.length; i++) {
                entityCoords[i] = entityCoordsList.get(i);
            }
            byte[][] entityPayloads = entityPayloadsList.toArray(new byte[0][]);

            NativeSync.nativeServerSubmitDeltas(handle, relCoords, stateStrings, entityCoords, entityPayloads);
            return true;
        } catch (Exception e) {
            Yefira.LOGGER.error("Error submitting delta update to native server", e);
            return false;
        }
    }

    void clear() {
        synchronized (pendingDeltaChanges) {
            pendingDeltaChanges.clear();
            pendingDeltaSelection = null;
        }
        trackedEntityPositions.clear();
    }

    private static boolean sameBounds(SelectionBox a, SelectionBox b) {
        return a.getMin().equals(b.getMin()) && a.getMax().equals(b.getMax());
    }
}

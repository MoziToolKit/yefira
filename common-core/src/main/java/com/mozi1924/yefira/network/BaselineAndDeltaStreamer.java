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
    private final Set<BlockPos> pendingBlockEntityMutations = new LinkedHashSet<>();
    private SelectionBox pendingDeltaSelection;
    private final Map<BlockPos, byte[]> trackedBlockEntityNbts = new ConcurrentHashMap<>();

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
            Map<BlockPos, byte[]> baselineBlockEntityNbts = new HashMap<>(numEntities);
            for (int i = 0; i < numEntities; i++) {
                EntityEntry ee = scan.entities.get(i);
                entityCoords[i * 3] = ee.relX();
                entityCoords[i * 3 + 1] = ee.relY();
                entityCoords[i * 3 + 2] = ee.relZ();
                entityPayloads[i] = ee.payload();
                if (ee.payload() != null && ee.payload().length > 0) {
                    BlockPos worldPos = new BlockPos(
                            scan.minPos.getX() + ee.relX(),
                            scan.minPos.getY() + ee.relY(),
                            scan.minPos.getZ() + ee.relZ()
                    );
                    baselineBlockEntityNbts.put(worldPos, ee.payload());
                }
            }
            trackedBlockEntityNbts.clear();
            trackedBlockEntityNbts.putAll(baselineBlockEntityNbts);

            List<StaticEntitySnapshot> staticList = combined.staticEntities();
            int numStatic = staticList != null ? staticList.size() : 0;
            String[] staticUuids = new String[numStatic];
            byte[][] staticNbts = new byte[numStatic][];
            for (int i = 0; i < numStatic; i++) {
                StaticEntitySnapshot snap = staticList.get(i);
                staticUuids[i] = snap.uuid();
                staticNbts[i] = snap.nbtBytes();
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
                    entityPayloads,
                    staticUuids,
                    staticNbts
            );

            if (!subscribed.isEmpty()) {
                staticTracker.recordBaselineAndPublishMaps(
                        handle,
                        clientId,
                        level,
                        clientLevel,
                        staticList,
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
                pendingBlockEntityMutations.clear();
            }
            pendingDeltaSelection = selection;
            pendingDeltaChanges.put(change.pos().immutable(), change);
            if (pendingDeltaChanges.size() > MAX_PENDING_DELTA_CHANGES) {
                pendingDeltaChanges.clear();
            }
        }
    }

    void queueBlockEntityMutation(SelectionBox selection, BlockPos pos) {
        synchronized (pendingDeltaChanges) {
            if (pendingDeltaSelection != null && !sameBounds(pendingDeltaSelection, selection)) {
                pendingDeltaChanges.clear();
                pendingBlockEntityMutations.clear();
            }
            pendingDeltaSelection = selection;
            pendingBlockEntityMutations.add(pos.immutable());
            if (pendingBlockEntityMutations.size() > MAX_PENDING_DELTA_CHANGES) {
                pendingBlockEntityMutations.clear();
            }
        }
    }

    void flushQueuedDeltaUpdates(long handle) {
        List<BlockChangeEntry> changes;
        List<BlockPos> beMutations;
        SelectionBox selection;
        synchronized (pendingDeltaChanges) {
            if ((pendingDeltaChanges.isEmpty() && pendingBlockEntityMutations.isEmpty())
                    || pendingDeltaSelection == null) {
                return;
            }
            selection = pendingDeltaSelection;
            changes = pendingDeltaChanges.isEmpty()
                    ? Collections.emptyList()
                    : new ArrayList<>(pendingDeltaChanges.values());
            beMutations = pendingBlockEntityMutations.isEmpty()
                    ? Collections.emptyList()
                    : new ArrayList<>(pendingBlockEntityMutations);
            pendingDeltaChanges.clear();
            pendingBlockEntityMutations.clear();
            pendingDeltaSelection = null;
        }
        broadcastDeltaUpdate(handle, selection, changes, beMutations);
    }

    boolean broadcastDeltaUpdate(long handle, SelectionBox selection, List<BlockChangeEntry> changes) {
        return broadcastDeltaUpdate(handle, selection, changes, Collections.emptyList());
    }

    boolean broadcastDeltaUpdate(
            long handle,
            SelectionBox selection,
            List<BlockChangeEntry> changes,
            List<BlockPos> blockEntityMutations
    ) {
        boolean hasBlockChanges = changes != null && !changes.isEmpty();
        boolean hasBeMutations = blockEntityMutations != null && !blockEntityMutations.isEmpty();
        if (!hasBlockChanges && !hasBeMutations) {
            return true;
        }
        try {
            BlockPos min = selection.getMin();
            int numChanges = hasBlockChanges ? changes.size() : 0;
            int[] relCoords = new int[numChanges * 3];
            String[] stateStrings = new String[numChanges];
            Set<BlockPos> processedBePositions = hasBlockChanges ? new HashSet<>(numChanges) : Collections.emptySet();

            for (int i = 0; i < numChanges; i++) {
                BlockChangeEntry c = changes.get(i);
                relCoords[i * 3] = c.pos().getX() - min.getX();
                relCoords[i * 3 + 1] = c.pos().getY() - min.getY();
                relCoords[i * 3 + 2] = c.pos().getZ() - min.getZ();
                stateStrings[i] = CanonicalVoxelScanner.normalizeCanonicalBlockState(c.state());
                processedBePositions.add(c.pos());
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
                if (hasBlockChanges) {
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
                                    trackedBlockEntityNbts.put(c.pos().immutable(), nbt);
                                    entityCoordsList.add(rx);
                                    entityCoordsList.add(ry);
                                    entityCoordsList.add(rz);
                                    entityPayloadsList.add(nbt);
                                }
                            }
                        }

                        if (!hasEntity && trackedBlockEntityNbts.remove(c.pos()) != null) {
                            entityCoordsList.add(rx);
                            entityCoordsList.add(ry);
                            entityCoordsList.add(rz);
                            entityPayloadsList.add(null);
                        }
                    }
                }

                if (hasBeMutations && !subscribedBlockEntities.isEmpty()) {
                    for (BlockPos pos : blockEntityMutations) {
                        if (processedBePositions.contains(pos) || !selection.contains(pos)) {
                            continue;
                        }
                        int rx = pos.getX() - min.getX();
                        int ry = pos.getY() - min.getY();
                        int rz = pos.getZ() - min.getZ();
                        net.minecraft.world.level.block.entity.BlockEntity be = currentLevel.getBlockEntity(pos);
                        byte[] nbt = be != null
                                ? VersionCompat.level().serializeBlockEntityNbt(currentLevel, be, subscribedBlockEntities)
                                : null;
                        if (nbt != null && nbt.length > 0) {
                            byte[] prev = trackedBlockEntityNbts.get(pos);
                            if (prev == null || !Arrays.equals(prev, nbt)) {
                                trackedBlockEntityNbts.put(pos.immutable(), nbt);
                                entityCoordsList.add(rx);
                                entityCoordsList.add(ry);
                                entityCoordsList.add(rz);
                                entityPayloadsList.add(nbt);
                            }
                        } else if (trackedBlockEntityNbts.remove(pos) != null) {
                            entityCoordsList.add(rx);
                            entityCoordsList.add(ry);
                            entityCoordsList.add(rz);
                            entityPayloadsList.add(null);
                        }
                    }
                }
            }

            if (numChanges == 0 && entityPayloadsList.isEmpty()) {
                return true;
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
            pendingBlockEntityMutations.clear();
            pendingDeltaSelection = null;
        }
        trackedBlockEntityNbts.clear();
    }

    private static boolean sameBounds(SelectionBox a, SelectionBox b) {
        return a.getMin().equals(b.getMin()) && a.getMax().equals(b.getMax());
    }
}

package com.mozi1924.yefira.network;

import com.mozi1924.yefira.Yefira;
import com.mozi1924.yefira.compat.ClientThread;
import com.mozi1924.yefira.compat.ILevelCompat;
import com.mozi1924.yefira.compat.ServerThread;
import com.mozi1924.yefira.compat.VersionCompat;
import com.mozi1924.yefira.encoder.NativeSync;
import com.mozi1924.yefira.encoder.StaticEntitySnapshot;
import com.mozi1924.yefira.selection.SelectionBox;
import net.minecraft.world.level.Level;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Tracks Protocol v5/v6 static entities (item frames, paintings) and referenced filled-map
 * color hashes inside the active selection, pushing baseline batches and incremental deltas
 * to the native Rust {@code LiveSyncServer}.
 */
final class StaticEntitySyncTracker {

    private static final int STATIC_ENTITY_POLL_INTERVAL_TICKS = 4;
    private static final int OFFLINE_INVALIDATION_POLL_INTERVAL_TICKS = 20;

    private final Map<String, byte[]> trackedStaticEntities = new ConcurrentHashMap<>();
    private final Map<Integer, Long> trackedMapHashes = new ConcurrentHashMap<>();
    private int staticEntityPollTickCounter = 0;
    private int offlinePollTickCounter = 0;

    void recordBaselineAndPublishMaps(
            long handle,
            long clientId,
            Level level,
            boolean clientLevel,
            List<StaticEntitySnapshot> staticEntities,
            BooleanSupplier isRunning
    ) {
        int numStatic = staticEntities != null ? staticEntities.size() : 0;
        Map<String, byte[]> nextTracked = new HashMap<>(numStatic);
        for (int i = 0; i < numStatic; i++) {
            StaticEntitySnapshot snap = staticEntities.get(i);
            nextTracked.put(snap.uuid(), snap.nbtBytes());
        }
        trackedStaticEntities.clear();
        trackedStaticEntities.putAll(nextTracked);

        int[] refMapIds = NativeSync.nativeServerGetReferencedMapIds(handle);
        if (refMapIds != null && refMapIds.length > 0) {
            Runnable mapTask = () -> publishReferencedMaps(level, handle, clientId, refMapIds, isRunning);
            if (clientLevel) {
                ClientThread.executeChecked(mapTask);
            } else {
                ServerThread.executeChecked(mapTask);
            }
        }
    }

    /**
     * Lightweight offline invalidation check while no DCC clients are connected:
     * if the server still holds a valid cached state_hash and any static entity in the selection
     * was added, removed, or modified, invalidate the hash so the next reconnect performs a fresh
     * baseline instead of a stale 0ms skip.
     */
    void pollOfflineInvalidation(
            long handle,
            Set<String> lastSubscribed,
            SelectionBox selection,
            Level level
    ) {
        if (handle == 0 || lastSubscribed == null || lastSubscribed.isEmpty()
                || selection == null || level == null || level.isClientSide()) {
            return;
        }
        if (++offlinePollTickCounter < OFFLINE_INVALIDATION_POLL_INTERVAL_TICKS) {
            return;
        }
        offlinePollTickCounter = 0;

        if (!NativeSync.nativeServerHasValidStateHash(handle)) {
            return;
        }

        try {
            List<StaticEntitySnapshot> current = VersionCompat.level().scanStaticEntities(level, selection, lastSubscribed);
            if (current.size() != trackedStaticEntities.size()) {
                NativeSync.nativeServerInvalidateStateHash(handle);
                return;
            }
            for (StaticEntitySnapshot snap : current) {
                byte[] prev = trackedStaticEntities.get(snap.uuid());
                if (prev == null || !Arrays.equals(prev, snap.nbtBytes())) {
                    NativeSync.nativeServerInvalidateStateHash(handle);
                    return;
                }
            }
        } catch (Exception e) {
            Yefira.LOGGER.debug("Error checking offline static entity invalidation", e);
        }
    }

    void pollDeltas(
            long handle,
            Set<String> subscribed,
            SelectionBox selection,
            Level level,
            BooleanSupplier isRunning
    ) {
        if (++staticEntityPollTickCounter < STATIC_ENTITY_POLL_INTERVAL_TICKS) {
            return;
        }
        staticEntityPollTickCounter = 0;

        if (subscribed.isEmpty()) {
            trackedStaticEntities.clear();
            trackedMapHashes.clear();
            return;
        }
        if (selection == null || level == null || level.isClientSide()) {
            return;
        }

        try {
            List<StaticEntitySnapshot> current = VersionCompat.level().scanStaticEntities(level, selection, subscribed);
            List<String> upsertUuids = new ArrayList<>();
            List<byte[]> upsertNbts = new ArrayList<>();
            Set<String> seenUuids = new HashSet<>(current.size());

            for (StaticEntitySnapshot snap : current) {
                String uuid = snap.uuid();
                byte[] nbt = snap.nbtBytes();
                seenUuids.add(uuid);
                byte[] prev = trackedStaticEntities.get(uuid);
                if (prev == null || !Arrays.equals(prev, nbt)) {
                    upsertUuids.add(uuid);
                    upsertNbts.add(nbt);
                    trackedStaticEntities.put(uuid, nbt);
                }
            }

            List<String> removalUuids = new ArrayList<>();
            Iterator<Map.Entry<String, byte[]>> it = trackedStaticEntities.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, byte[]> entry = it.next();
                if (!seenUuids.contains(entry.getKey())) {
                    removalUuids.add(entry.getKey());
                    it.remove();
                }
            }

            if (!upsertUuids.isEmpty() || !removalUuids.isEmpty()) {
                NativeSync.nativeServerPushStaticEntityDelta(
                        handle,
                        upsertUuids.toArray(new String[0]),
                        upsertNbts.toArray(new byte[0][]),
                        removalUuids.toArray(new String[0])
                );
            }

            int[] refMapIds = NativeSync.nativeServerGetReferencedMapIds(handle);
            if (refMapIds != null && refMapIds.length > 0) {
                publishReferencedMaps(level, handle, 0L, refMapIds, isRunning);
            }
        } catch (Exception e) {
            Yefira.LOGGER.error("Error polling static entity deltas", e);
        }
    }

    private void publishReferencedMaps(
            Level level,
            long handle,
            long clientId,
            int[] refMapIds,
            BooleanSupplier isRunning
    ) {
        if (handle == 0 || !isRunning.getAsBoolean() || level == null || refMapIds == null || refMapIds.length == 0) {
            return;
        }
        try {
            boolean isBroadcast = clientId <= 0L;
            if (isBroadcast && !trackedMapHashes.isEmpty()) {
                Set<Integer> activeIds = new HashSet<>(refMapIds.length);
                for (int id : refMapIds) {
                    activeIds.add(id);
                }
                trackedMapHashes.keySet().retainAll(activeIds);
            }

            int[] ids = new int[refMapIds.length];
            byte[][] payloads = new byte[refMapIds.length][];
            int count = 0;
            for (int mapId : refMapIds) {
                if (isBroadcast) {
                    // Zero-allocation hash check on the game thread before cloning 16 KB or crossing JNI.
                    long hash = VersionCompat.level().getFilledMapColorsHash(level, mapId);
                    if (hash == 0L || Long.valueOf(hash).equals(trackedMapHashes.get(mapId))) {
                        continue;
                    }
                    byte[] colors = VersionCompat.level().getFilledMapColors(level, mapId);
                    if (colors != null && colors.length == ILevelCompat.MAP_PIXEL_COUNT) {
                        trackedMapHashes.put(mapId, hash);
                        ids[count] = mapId;
                        payloads[count] = colors;
                        count++;
                    }
                } else {
                    byte[] colors = VersionCompat.level().getFilledMapColors(level, mapId);
                    if (colors != null && colors.length == ILevelCompat.MAP_PIXEL_COUNT) {
                        long hash = ILevelCompat.hashMapColors(colors);
                        if (hash != 0L) {
                            trackedMapHashes.put(mapId, hash);
                        }
                        ids[count] = mapId;
                        payloads[count] = colors;
                        count++;
                    }
                }
            }
            if (count > 0) {
                int[] sendIds = count == ids.length ? ids : Arrays.copyOf(ids, count);
                byte[][] sendPayloads = count == payloads.length ? payloads : Arrays.copyOf(payloads, count);
                NativeSync.nativeServerPublishMapData(handle, clientId, sendIds, sendPayloads);
            }
        } catch (Exception e) {
            Yefira.LOGGER.error("Error publishing filled map data", e);
        }
    }

    void clear() {
        trackedStaticEntities.clear();
        trackedMapHashes.clear();
    }
}

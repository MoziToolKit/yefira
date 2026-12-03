package com.mozi1924.yefira.network;

import com.mozi1924.yefira.Yefira;
import com.mozi1924.yefira.compat.ClientThread;
import com.mozi1924.yefira.compat.ServerThread;
import com.mozi1924.yefira.compat.VersionCompat;
import com.mozi1924.yefira.config.YefiraConfig;
import com.mozi1924.yefira.encoder.BlockChangeEntry;
import com.mozi1924.yefira.encoder.CanonicalVoxelScanner;
import com.mozi1924.yefira.encoder.EntityEntry;
import com.mozi1924.yefira.encoder.NativeSync;
import com.mozi1924.yefira.encoder.StaticEntitySnapshot;
import com.mozi1924.yefira.selection.SelectionBox;
import com.mozi1924.yefira.selection.SelectionManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import java.net.InetAddress;
import java.util.*;
import java.util.concurrent.*;

/**
 * Slimmed-down WebSocket Server Manager backed by high-performance native Rust core (mtk-sync and mtk-jni).
 * <p>
 * Handles Minecraft selection lifecycle, block change delta queuing, and voxel scanning,
 * while delegating all WebSocket network I/O, Protocol v4 framing, dynamic palettes,
 * chunking, sequence numbers, and client sessions to native Rust.
 */
public class WebSocketServerManager implements SelectionManager.SelectionChangeListener {

    private static final WebSocketServerManager INSTANCE = new WebSocketServerManager();
    private static String HOST = "127.0.0.1";
    private static int PORT = 21924;

    private static final int MAX_PENDING_DELTA_CHANGES = 262_144;
    private static final long CLIENT_SCAN_TIMEOUT_MILLIS = 30_000L;
    private static final long BASELINE_SCAN_TIMEOUT_SECONDS =
            TimeUnit.MILLISECONDS.toSeconds(CanonicalVoxelScanner.DEFAULT_MAX_SCAN_MILLIS) + 10L;

    private volatile long serverHandle = 0;
    private volatile boolean ipcActive = false;
    private volatile boolean wsActive = false;
    private volatile String currentIpcUrl = null;
    private volatile String currentWorldName = "";
    private volatile String currentMcVersion = "";
    private volatile String currentLoader = "";
    private volatile String currentDimension = "minecraft:overworld";
    private volatile String lastStartError = null;
    private volatile Thread eventPollerThread;
    private volatile ExecutorService streamingExecutor = createStreamingExecutor();

    private final Map<BlockPos, BlockChangeEntry> pendingDeltaChanges = new LinkedHashMap<>();
    private SelectionBox pendingDeltaSelection;
    private final Set<BlockPos> trackedEntityPositions = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<String, byte[]> trackedStaticEntities = new ConcurrentHashMap<>();
    private final Map<Integer, Long> trackedMapHashes = new ConcurrentHashMap<>();
    private int staticEntityPollTickCounter = 0;
    private static final int STATIC_ENTITY_POLL_INTERVAL_TICKS = 4;

    public static WebSocketServerManager getInstance() {
        return INSTANCE;
    }

    public static synchronized void setHost(String host) {
        if (host != null && !host.trim().isEmpty()) {
            HOST = host.trim();
        }
    }

    public static synchronized String getHost() {
        return HOST;
    }

    public static synchronized void setPort(int port) {
        if (port >= 1024 && port <= 65535) {
            PORT = port;
        }
    }

    public static synchronized int getPort() {
        if (INSTANCE.serverHandle != 0) {
            int nativePort = NativeSync.nativeServerGetPort(INSTANCE.serverHandle);
            if (nativePort > 0) {
                return nativePort;
            }
        }
        return PORT;
    }

    public synchronized boolean isRunning() {
        return serverHandle != 0 && NativeSync.nativeServerIsRunning(serverHandle);
    }

    public synchronized boolean isIpcRunning() {
        return isRunning() && NativeSync.nativeServerIsIpcRunning(serverHandle);
    }

    public synchronized boolean isWsRunning() {
        return isRunning() && NativeSync.nativeServerIsWsRunning(serverHandle);
    }

    public synchronized String getIpcUrl() {
        if (!isIpcRunning()) {
            return null;
        }
        if (currentIpcUrl == null) {
            currentIpcUrl = NativeSync.nativeServerGetIpcUrl(serverHandle);
        }
        return currentIpcUrl;
    }

    public synchronized int getConnectedCount() {
        return serverHandle != 0 ? NativeSync.nativeServerGetClientCount(serverHandle) : 0;
    }

    public synchronized int getIpcClientCount() {
        return serverHandle != 0 ? NativeSync.nativeServerGetIpcClientCount(serverHandle) : 0;
    }

    public synchronized int getWsClientCount() {
        return serverHandle != 0 ? NativeSync.nativeServerGetWsClientCount(serverHandle) : 0;
    }

    public String getLastStartError() {
        return lastStartError;
    }

    private WebSocketServerManager() {}

    private static ExecutorService createStreamingExecutor() {
        return Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "Yefira-NativeSync-Stream");
            t.setDaemon(true);
            return t;
        });
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(host.trim()).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean startIpcOnly(String worldName, String mcVersion, String loader, String dimension) {
        if (isRunning() && isIpcRunning()) {
            updateInstanceMetadata(worldName, mcVersion, loader, dimension);
            return true;
        }
        if (isRunning()) {
            // Upgrade a running WS-only handle to include IPC if needed.
            boolean wasWs = isWsRunning();
            stopServer();
            return startServerInternal(true, wasWs, HOST, PORT, worldName, mcVersion, loader, dimension);
        }
        return startServerInternal(true, false, HOST, PORT, worldName, mcVersion, loader, dimension);
    }

    public synchronized boolean startServer() {
        return startServer(HOST, PORT);
    }

    public synchronized boolean startServer(String host, int port) {
        lastStartError = null;
        setHost(host);
        setPort(port);

        if (isWsRunning()) {
            Yefira.LOGGER.info("WebSocket Server is already running on {}:{}", HOST, getPort());
            return true;
        }

        YefiraConfig cfg = YefiraConfig.getInstance();
        String token = cfg.getAuthToken();
        if (!isLoopbackHost(HOST) && (token == null || token.isBlank())) {
            lastStartError = "Non-loopback host " + HOST + " requires an Auth Token.";
            Yefira.LOGGER.error(
                    "Refusing to bind WebSocket Server to non-loopback host {} without authToken. "
                            + "Set /yefira config token <secret> or bind 127.0.0.1.",
                    HOST
            );
            return false;
        }

        if (isRunning()) {
            // Attach WebSocket listener to the running IPC server without interrupting IPC clients.
            NativeSync.nativeServerUpdateAuth(
                    serverHandle,
                    token,
                    cfg.isAllowLoopbackWithoutToken(),
                    cfg.isRequireTokenOnIpc()
            );
            if (!NativeSync.nativeServerStartWs(serverHandle, HOST, PORT)) {
                lastStartError = "Failed to bind " + HOST + ":" + PORT + " (port in use or invalid host).";
                Yefira.LOGGER.error("Failed to attach WebSocket listener on {}:{}", HOST, PORT);
                return false;
            }
            this.wsActive = true;
            Yefira.LOGGER.info("Native WebSocket Server started on {}:{} (IPC preserved)", HOST, getPort());
            return true;
        }

        return startServerInternal(
                false,
                true,
                HOST,
                PORT,
                currentWorldName,
                currentMcVersion,
                currentLoader,
                currentDimension
        );
    }

    public synchronized void stopWs() {
        if (!isRunning()) {
            return;
        }
        if (isIpcRunning()) {
            if (isWsRunning()) {
                NativeSync.nativeServerStopWs(serverHandle);
                this.wsActive = false;
                Yefira.LOGGER.info("Native WebSocket Server stopped (local IPC remains active).");
            }
        } else {
            stopServer();
        }
    }

    public synchronized boolean restartWs(String host, int port) {
        stopWs();
        return startServer(host, port);
    }

    public synchronized boolean applyAuthConfig() {
        lastStartError = null;
        if (!isRunning()) {
            return true;
        }
        YefiraConfig cfg = YefiraConfig.getInstance();
        String token = cfg.getAuthToken();
        if (isWsRunning() && !isLoopbackHost(HOST) && (token == null || token.isBlank())) {
            stopWs();
            lastStartError = "WebSocket stopped: non-loopback host " + HOST + " requires an Auth Token.";
            Yefira.LOGGER.warn("{}", lastStartError);
            return false;
        }
        NativeSync.nativeServerUpdateAuth(
                serverHandle,
                token,
                cfg.isAllowLoopbackWithoutToken(),
                cfg.isRequireTokenOnIpc()
        );
        return true;
    }

    public synchronized boolean startServerWithMetadata(
            boolean enableIpc,
            boolean enableWs,
            String host,
            int port,
            String worldName,
            String mcVersion,
            String loader,
            String dimension
    ) {
        if (isRunning()) {
            stopServer();
        }
        return startServerInternal(enableIpc, enableWs, host, port, worldName, mcVersion, loader, dimension);
    }

    private synchronized boolean startServerInternal(
            boolean enableIpc,
            boolean enableWs,
            String host,
            int port,
            String worldName,
            String mcVersion,
            String loader,
            String dimension
    ) {
        lastStartError = null;
        if (enableWs) {
            setHost(host);
            setPort(port);
        }
        this.currentWorldName = worldName != null ? worldName : "";
        this.currentMcVersion = mcVersion != null ? mcVersion : "";
        this.currentLoader = loader != null ? loader : "";
        this.currentDimension = (dimension != null && !dimension.isBlank()) ? dimension : "minecraft:overworld";

        if (!enableIpc && !enableWs) {
            lastStartError = "Neither IPC nor WebSocket transport is enabled.";
            return false;
        }

        if (!NativeSync.isAvailable()) {
            Throwable loadErr = NativeSync.getLoadError();
            String reason = loadErr != null ? loadErr.getMessage() : "native library not loaded";
            lastStartError = "Native mtk_jni unavailable (" + reason + ")";
            Yefira.LOGGER.error("Cannot start Sync Server: {}", lastStartError, loadErr);
            return false;
        }

        YefiraConfig cfg = YefiraConfig.getInstance();
        String token = cfg.getAuthToken();
        boolean allowLoopback = cfg.isAllowLoopbackWithoutToken();
        boolean requireTokenOnIpc = cfg.isRequireTokenOnIpc();

        if (enableWs && !isLoopbackHost(HOST) && (token == null || token.isBlank())) {
            lastStartError = "Non-loopback host " + HOST + " requires an Auth Token.";
            Yefira.LOGGER.error(
                    "Refusing to bind WebSocket Server to non-loopback host {} without authToken. "
                            + "Set /yefira config token <secret> or bind 127.0.0.1.",
                    HOST
            );
            return false;
        }

        try {
            serverHandle = NativeSync.nativeServerStart(
                    enableIpc,
                    this.currentWorldName,
                    this.currentMcVersion,
                    this.currentLoader,
                    this.currentDimension,
                    requireTokenOnIpc,
                    enableWs,
                    HOST,
                    PORT,
                    token,
                    allowLoopback
            );
            if (serverHandle == 0) {
                lastStartError = enableWs
                        ? "Failed to bind " + HOST + ":" + PORT + " (port in use or invalid host)."
                        : "Failed to start local IPC listener.";
                Yefira.LOGGER.error("Native Sync Server failed to start (ipc={}, ws={}:{})", enableIpc, HOST, PORT);
                return false;
            }

            this.ipcActive = enableIpc;
            this.wsActive = enableWs;
            this.currentIpcUrl = enableIpc ? NativeSync.nativeServerGetIpcUrl(serverHandle) : null;

            eventPollerThread = new Thread(this::pollNativeEventsLoop, "Yefira-NativeServer-Events");
            eventPollerThread.setDaemon(true);
            eventPollerThread.start();

            SelectionManager.getInstance().addListener(this);
            SelectionManager sm = SelectionManager.getInstance();
            if (sm.hasSelection() && sm.getCurrentLevel() != null) {
                onSelectionChanged(sm.getCurrentLevel(), sm.getCurrentSelection());
            }

            if (enableWs && enableIpc) {
                Yefira.LOGGER.info("Native Sync Server started (IPC: {}, WS: {}:{})", currentIpcUrl, HOST, getPort());
            } else if (enableIpc) {
                Yefira.LOGGER.info("Native Local IPC Server started ({})", currentIpcUrl);
            } else {
                Yefira.LOGGER.info("Native WebSocket Server started on {}:{}", HOST, getPort());
            }
            return true;
        } catch (Throwable t) {
            lastStartError = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
            Yefira.LOGGER.error("Failed to start native Sync Server", t);
            stopServer();
            return false;
        }
    }

    public synchronized void updateInstanceMetadata(String worldName, String mcVersion, String loader, String dimension) {
        if (worldName != null) {
            this.currentWorldName = worldName;
        }
        if (mcVersion != null) {
            this.currentMcVersion = mcVersion;
        }
        if (loader != null) {
            this.currentLoader = loader;
        }
        if (dimension != null && !dimension.isBlank()) {
            this.currentDimension = dimension;
        }
        if (serverHandle != 0 && isIpcRunning()) {
            NativeSync.nativeServerUpdateMetadata(
                    serverHandle,
                    this.currentWorldName,
                    this.currentMcVersion,
                    this.currentLoader,
                    this.currentDimension
            );
        }
    }

    public synchronized boolean restartServer(String host, int port) {
        return restartWs(host, port);
    }

    public synchronized boolean restartServer() {
        return restartWs(HOST, PORT);
    }

    public synchronized void stopServer() {
        SelectionManager.getInstance().removeListener(this);
        clearPendingDeltaChanges();

        if (eventPollerThread != null) {
            eventPollerThread.interrupt();
            eventPollerThread = null;
        }

        if (streamingExecutor != null) {
            streamingExecutor.shutdownNow();
            streamingExecutor = createStreamingExecutor();
        }

        if (serverHandle != 0) {
            try {
                NativeSync.nativeServerStop(serverHandle);
                Yefira.LOGGER.info("Native WebSocket Server stopped.");
            } catch (Exception e) {
                Yefira.LOGGER.error("Error stopping native WebSocket Server", e);
            } finally {
                serverHandle = 0;
                ipcActive = false;
                wsActive = false;
                currentIpcUrl = null;
            }
        }
    }

    private void pollNativeEventsLoop() {
        while (isRunning() && !Thread.currentThread().isInterrupted()) {
            try {
                NativeSync.ServerEvent[] events = NativeSync.nativeServerPollEvents(serverHandle);
                if (events != null && events.length > 0) {
                    for (NativeSync.ServerEvent ev : events) {
                        handleServerEvent(ev);
                    }
                }
                Thread.sleep(20);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                Yefira.LOGGER.error("Error polling native server events", e);
            }
        }
    }

    private void handleServerEvent(NativeSync.ServerEvent ev) {
        switch (ev.type) {
            case NativeSync.EVENT_CLIENT_CONNECTED:
                Yefira.LOGGER.info("DCC client connected: id={}", ev.clientId);
                break;
            case NativeSync.EVENT_CLIENT_DISCONNECTED:
                Yefira.LOGGER.info("DCC client disconnected: id={}, reason={}", ev.clientId, ev.message);
                break;
            case NativeSync.EVENT_BASELINE_REQUESTED:
            case NativeSync.EVENT_CLIENT_RESYNC: {
                Yefira.LOGGER.info("Baseline requested for client id={}", ev.clientId);
                SelectionManager sm = SelectionManager.getInstance();
                if (sm.hasSelection() && sm.getCurrentLevel() != null) {
                    streamingExecutor.submit(() -> streamBaseline(ev.clientId, sm.getCurrentLevel(), sm.getCurrentSelection()));
                }
                break;
            }
            case NativeSync.EVENT_WARNING:
                Yefira.LOGGER.warn("Native sync server warning: {}", ev.message);
                break;
            default:
                break;
        }
    }

    @Override
    public void onSelectionChanged(Level level, SelectionBox selection) {
        if (serverHandle == 0 || !isRunning() || level == null || selection == null) {
            return;
        }
        String dim = VersionCompat.level().getDimensionId(level);
        updateInstanceMetadata(null, null, null, dim);
        clearPendingDeltaChanges();
        broadcastBaseline(level, selection);
    }

    @Override
    public void onSelectionCleared() {
        clearPendingDeltaChanges();
        if (serverHandle != 0 && isRunning()) {
            NativeSync.nativeServerClearSelection(serverHandle);
        }
    }

    public void broadcastBaseline(Level level, SelectionBox selection) {
        if (serverHandle == 0 || !isRunning() || level == null || selection == null) {
            return;
        }
        streamingExecutor.submit(() -> streamBaseline(0L, level, selection));
    }

    public Set<String> getSubscribedEntities() {
        long handle = serverHandle;
        if (handle == 0 || !isRunning()) {
            return Collections.emptySet();
        }
        String[] raw = NativeSync.nativeServerGetSubscribedEntities(handle);
        if (raw == null || raw.length == 0) {
            return Collections.emptySet();
        }
        Set<String> set = new HashSet<>(raw.length);
        for (String id : raw) {
            if (id != null && !id.isEmpty()) {
                set.add(id);
            }
        }
        return set;
    }

    public void streamBaseline(long clientId, Level level, SelectionBox selection) {
        if (serverHandle == 0 || !isRunning() || level == null || selection == null) {
            return;
        }

        try {
            record CombinedBaselineScan(
                    CanonicalVoxelScanner.BaselineScanResult voxels,
                    List<StaticEntitySnapshot> staticEntities
            ) {}

            Set<String> subscribed = getSubscribedEntities();
            CompletableFuture<CombinedBaselineScan> scanFuture = new CompletableFuture<>();
            boolean clientLevel = level.isClientSide();
            Runnable scanTask = () -> {
                try {
                    String dimension = VersionCompat.level().getDimensionId(level);
                    CanonicalVoxelScanner.BaselineScanResult voxelScan = CanonicalVoxelScanner.scanBaseline(
                            level, selection, dimension,
                            () -> !isRunning(),
                            clientLevel ? CLIENT_SCAN_TIMEOUT_MILLIS : CanonicalVoxelScanner.DEFAULT_MAX_SCAN_MILLIS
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
            if (combined == null || combined.voxels() == null || !isRunning()) {
                return;
            }
            CanonicalVoxelScanner.BaselineScanResult scan = combined.voxels();

            int numEntities = scan.entities != null ? scan.entities.size() : 0;
            int[] entityCoords = new int[numEntities * 3];
            String[] entityJsons = new String[numEntities];
            for (int i = 0; i < numEntities; i++) {
                EntityEntry ee = scan.entities.get(i);
                entityCoords[i * 3] = ee.relX();
                entityCoords[i * 3 + 1] = ee.relY();
                entityCoords[i * 3 + 2] = ee.relZ();
                entityJsons[i] = ee.getJson();
            }

            NativeSync.nativeServerSubmitBaseline(
                    serverHandle,
                    clientId,
                    scan.minPos.getX(), scan.minPos.getY(), scan.minPos.getZ(),
                    scan.sizeX, scan.sizeY, scan.sizeZ,
                    scan.dimension,
                    scan.voxelIndices,
                    scan.blockPalette.toArray(new String[0]),
                    scan.biomeIndices,
                    scan.biomePalette.toArray(new String[0]),
                    entityCoords,
                    entityJsons
            );

            List<StaticEntitySnapshot> staticEntities = combined.staticEntities();
            if (!subscribed.isEmpty()) {
                int numStatic = staticEntities != null ? staticEntities.size() : 0;
                String[] staticUuids = new String[numStatic];
                byte[][] staticNbts = new byte[numStatic][];
                Map<String, byte[]> nextTracked = new HashMap<>(numStatic);
                for (int i = 0; i < numStatic; i++) {
                    StaticEntitySnapshot snap = staticEntities.get(i);
                    staticUuids[i] = snap.uuid();
                    staticNbts[i] = snap.nbtBytes();
                    nextTracked.put(snap.uuid(), snap.nbtBytes());
                }
                NativeSync.nativeServerPublishBaselineStaticEntities(
                        serverHandle,
                        clientId,
                        staticUuids,
                        staticNbts
                );
                trackedStaticEntities.clear();
                trackedStaticEntities.putAll(nextTracked);

                int[] refMapIds = NativeSync.nativeServerGetReferencedMapIds(serverHandle);
                if (refMapIds != null && refMapIds.length > 0) {
                    long handleSnapshot = serverHandle;
                    Runnable mapTask = () -> publishReferencedMaps(level, handleSnapshot, clientId, refMapIds);
                    if (clientLevel) {
                        ClientThread.executeChecked(mapTask);
                    } else {
                        ServerThread.executeChecked(mapTask);
                    }
                }
            }
        } catch (Exception e) {
            Yefira.LOGGER.error("Failed to stream baseline for client " + clientId, e);
        }
    }

    /**
     * Periodically polls subscribed static entities inside the active selection on the server tick
     * and pushes incremental upserts / removals to connected clients.
     */
    public void pollStaticEntityDeltas() {
        long handle = serverHandle;
        if (handle == 0 || !isRunning() || getConnectedCount() == 0) {
            return;
        }
        if (++staticEntityPollTickCounter < STATIC_ENTITY_POLL_INTERVAL_TICKS) {
            return;
        }
        staticEntityPollTickCounter = 0;

        Set<String> subscribed = getSubscribedEntities();
        if (subscribed.isEmpty()) {
            trackedStaticEntities.clear();
            trackedMapHashes.clear();
            return;
        }

        SelectionManager selMgr = SelectionManager.getInstance();
        SelectionBox selection = selMgr.getCurrentSelection();
        Level level = selMgr.getCurrentLevel();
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
                publishReferencedMaps(level, handle, 0L, refMapIds);
            }
        } catch (Exception e) {
            Yefira.LOGGER.error("Error polling static entity deltas", e);
        }
    }

    private void publishReferencedMaps(Level level, long handle, long clientId, int[] refMapIds) {
        if (handle == 0 || !isRunning() || level == null || refMapIds == null || refMapIds.length == 0) {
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
                    if (colors != null && colors.length == com.mozi1924.yefira.compat.ILevelCompat.MAP_PIXEL_COUNT) {
                        trackedMapHashes.put(mapId, hash);
                        ids[count] = mapId;
                        payloads[count] = colors;
                        count++;
                    }
                } else {
                    byte[] colors = VersionCompat.level().getFilledMapColors(level, mapId);
                    if (colors != null && colors.length == com.mozi1924.yefira.compat.ILevelCompat.MAP_PIXEL_COUNT) {
                        long hash = com.mozi1924.yefira.compat.ILevelCompat.hashMapColors(colors);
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

    public void queueDeltaUpdate(SelectionBox selection, BlockChangeEntry change) {
        if (serverHandle == 0 || !isRunning() || getConnectedCount() == 0) return;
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

    public void flushQueuedDeltaUpdates() {
        if (serverHandle == 0 || !isRunning() || getConnectedCount() == 0) return;
        List<BlockChangeEntry> changes;
        SelectionBox selection;
        synchronized (pendingDeltaChanges) {
            if (pendingDeltaChanges.isEmpty() || pendingDeltaSelection == null) return;
            selection = pendingDeltaSelection;
            changes = new ArrayList<>(pendingDeltaChanges.values());
            pendingDeltaChanges.clear();
            pendingDeltaSelection = null;
        }
        broadcastDeltaUpdate(selection, changes);
    }

    public boolean broadcastDeltaUpdate(SelectionBox selection, List<BlockChangeEntry> changes) {
        if (serverHandle == 0 || !isRunning() || getConnectedCount() == 0 || changes == null || changes.isEmpty()) {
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
            List<String> entityJsonsList = new ArrayList<>();

            if (currentLevel != null) {
                for (BlockChangeEntry c : changes) {
                    int rx = c.pos().getX() - min.getX();
                    int ry = c.pos().getY() - min.getY();
                    int rz = c.pos().getZ() - min.getZ();
                    boolean hasEntity = false;

                    if (c.state().hasBlockEntity()) {
                        net.minecraft.world.level.block.entity.BlockEntity be = currentLevel.getBlockEntity(c.pos());
                        if (be != null) {
                            String json = VersionCompat.level().serializeBlockEntityJson(be);
                            if (json != null && !json.isEmpty()) {
                                hasEntity = true;
                                trackedEntityPositions.add(c.pos().immutable());
                                entityCoordsList.add(rx);
                                entityCoordsList.add(ry);
                                entityCoordsList.add(rz);
                                entityJsonsList.add(json);
                            }
                        }
                    }

                    if (!hasEntity && trackedEntityPositions.remove(c.pos())) {
                        entityCoordsList.add(rx);
                        entityCoordsList.add(ry);
                        entityCoordsList.add(rz);
                        entityJsonsList.add(null);
                    }
                }
            }

            int numEntities = entityJsonsList.size();
            int[] entityCoords = new int[numEntities * 3];
            for (int i = 0; i < entityCoords.length; i++) {
                entityCoords[i] = entityCoordsList.get(i);
            }
            String[] entityJsons = entityJsonsList.toArray(new String[0]);

            NativeSync.nativeServerSubmitDeltas(serverHandle, relCoords, stateStrings, entityCoords, entityJsons);
            return true;
        } catch (Exception e) {
            Yefira.LOGGER.error("Error submitting delta update to native server", e);
            return false;
        }
    }

    public boolean sendSafe(byte[] data) {
        if (serverHandle != 0 && isRunning() && data != null && data.length > 0) {
            NativeSync.nativeServerBroadcastPacket(serverHandle, data);
            return true;
        }
        return false;
    }

    private void clearPendingDeltaChanges() {
        synchronized (pendingDeltaChanges) {
            pendingDeltaChanges.clear();
            pendingDeltaSelection = null;
        }
        trackedEntityPositions.clear();
        trackedStaticEntities.clear();
        trackedMapHashes.clear();
    }

    private static boolean sameBounds(SelectionBox a, SelectionBox b) {
        return a.getMin().equals(b.getMin()) && a.getMax().equals(b.getMax());
    }
}

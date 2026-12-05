package com.mozi1924.yefira.network;

import com.mozi1924.yefira.Yefira;
import com.mozi1924.yefira.compat.VersionCompat;
import com.mozi1924.yefira.config.YefiraConfig;
import com.mozi1924.yefira.encoder.BlockChangeEntry;
import com.mozi1924.yefira.encoder.NativeSync;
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
 * Manages local IPC and WebSocket transport lifecycles, selection listeners, and event polling,
 * delegating baseline/delta streaming to {@link BaselineAndDeltaStreamer} and static-entity/map
 * tracking to {@link StaticEntitySyncTracker}.
 */
public class WebSocketServerManager implements SelectionManager.SelectionChangeListener {

    private static final WebSocketServerManager INSTANCE = new WebSocketServerManager();
    private static String HOST = "127.0.0.1";
    private static int PORT = 21924;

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

    private final BaselineAndDeltaStreamer baselineAndDeltaStreamer = new BaselineAndDeltaStreamer();
    private final StaticEntitySyncTracker staticEntitySyncTracker = new StaticEntitySyncTracker();
    private volatile Set<String> lastSubscribedEntities = Collections.emptySet();
    private volatile Set<String> lastSubscribedBlockEntities = Collections.emptySet();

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
        if (!set.isEmpty()) {
            lastSubscribedEntities = Collections.unmodifiableSet(set);
        }
        return set;
    }

    public Set<String> getSubscribedBlockEntities() {
        long handle = serverHandle;
        if (handle == 0 || !isRunning()) {
            return Collections.emptySet();
        }
        String[] raw = NativeSync.nativeServerGetSubscribedBlockEntities(handle);
        if (raw == null || raw.length == 0) {
            return Collections.emptySet();
        }
        Set<String> set = new HashSet<>(raw.length);
        for (String id : raw) {
            if (id != null && !id.isEmpty()) {
                set.add(id);
            }
        }
        if (!set.isEmpty()) {
            lastSubscribedBlockEntities = Collections.unmodifiableSet(set);
        }
        return set;
    }

    public void streamBaseline(long clientId, Level level, SelectionBox selection) {
        baselineAndDeltaStreamer.streamBaseline(
                serverHandle,
                clientId,
                level,
                selection,
                getSubscribedEntities(),
                getSubscribedBlockEntities(),
                staticEntitySyncTracker,
                this::isRunning
        );
    }

    /**
     * Periodically polls subscribed static entities inside the active selection on the server tick
     * and pushes incremental upserts / removals and changed filled maps to connected clients.
     */
    public void pollStaticEntityDeltas() {
        long handle = serverHandle;
        if (handle == 0 || !isRunning()) {
            return;
        }
        SelectionManager selMgr = SelectionManager.getInstance();
        if (getConnectedCount() == 0) {
            staticEntitySyncTracker.pollOfflineInvalidation(
                    handle,
                    lastSubscribedEntities,
                    selMgr.getCurrentSelection(),
                    selMgr.getCurrentLevel()
            );
            return;
        }
        staticEntitySyncTracker.pollDeltas(
                handle,
                getSubscribedEntities(),
                selMgr.getCurrentSelection(),
                selMgr.getCurrentLevel(),
                this::isRunning
        );
    }

    public void queueDeltaUpdate(SelectionBox selection, BlockChangeEntry change) {
        long handle = serverHandle;
        if (handle == 0 || !isRunning()) return;
        if (getConnectedCount() == 0) {
            NativeSync.nativeServerInvalidateStateHash(handle);
            return;
        }
        baselineAndDeltaStreamer.queueDeltaUpdate(selection, change);
    }

    /**
     * Called from Level/ServerLevel mixins when a BlockEntity's NBT is marked dirty or synced
     * (e.g. sign edit, banner change, or modded ShowBlockEntity mutation) without a BlockState change.
     */
    public void onBlockEntityMutated(Level level, net.minecraft.core.BlockPos pos) {
        long handle = serverHandle;
        if (handle == 0 || !isRunning() || level == null || level.isClientSide() || pos == null) {
            return;
        }
        SelectionManager selectionManager = SelectionManager.getInstance();
        if (!selectionManager.hasSelection()) {
            return;
        }
        SelectionBox selection = selectionManager.getCurrentSelection();
        if (selection == null
                || selectionManager.getDimension() == null
                || !level.dimension().equals(selectionManager.getDimension())
                || !selection.contains(pos)) {
            return;
        }
        if (getConnectedCount() > 0) {
            baselineAndDeltaStreamer.queueBlockEntityMutation(selection, pos);
            return;
        }
        Set<String> lastBe = lastSubscribedBlockEntities;
        if (!lastBe.isEmpty() && NativeSync.nativeServerHasValidStateHash(handle)) {
            net.minecraft.world.level.block.entity.BlockEntity be = level.getBlockEntity(pos);
            if (be != null && VersionCompat.level().serializeBlockEntityNbt(level, be, lastBe) != null) {
                NativeSync.nativeServerInvalidateStateHash(handle);
            }
        }
    }

    public void flushQueuedDeltaUpdates() {
        long handle = serverHandle;
        if (handle == 0 || !isRunning() || getConnectedCount() == 0) return;
        baselineAndDeltaStreamer.flushQueuedDeltaUpdates(handle);
    }

    public boolean broadcastDeltaUpdate(SelectionBox selection, List<BlockChangeEntry> changes) {
        long handle = serverHandle;
        if (handle == 0 || !isRunning() || getConnectedCount() == 0 || changes == null || changes.isEmpty()) {
            return true;
        }
        return baselineAndDeltaStreamer.broadcastDeltaUpdate(handle, selection, changes);
    }

    public boolean sendSafe(byte[] data) {
        if (serverHandle != 0 && isRunning() && data != null && data.length > 0) {
            NativeSync.nativeServerBroadcastPacket(serverHandle, data);
            return true;
        }
        return false;
    }

    private void clearPendingDeltaChanges() {
        baselineAndDeltaStreamer.clear();
        staticEntitySyncTracker.clear();
    }
}

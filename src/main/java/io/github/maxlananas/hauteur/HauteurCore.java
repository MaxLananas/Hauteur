package io.github.maxlananas.hauteur;

import io.github.maxlananas.hauteur.pipeline.HauteurHandler;
import io.github.maxlananas.hauteur.pipeline.GeyserDiagnostics;
import io.github.maxlananas.hauteur.pipeline.PipelineSettings;
import io.github.maxlananas.hauteur.session.HauteurSession;
import io.github.maxlananas.hauteur.session.GeyserPlayerSession;
import io.github.maxlananas.hauteur.translate.CommandYRewrite;
import io.github.maxlananas.hauteur.world.ShiftedWorldManager;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.level.BedrockDimension;
import org.geysermc.geyser.level.WorldManager;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.mcprotocollib.network.NetworkConstants;
import org.geysermc.mcprotocollib.network.session.NetworkSession;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Owns per-player windowing state and installs everything: the pipeline handler (per session, after Geyser
 * connects downstream) and the shifted world manager (once, at startup). No Bukkit, ProtocolLib or
 * server-plugin dependency - this class only touches Geyser core, mcprotocollib and netty, which the
 * extension classloader resolves from Geyser's own jars (parent-first), so identity always matches.
 */
public final class HauteurCore implements PipelineSettings {
    /** What the packet-shape assumptions in docs/ have been verified against; shown by /hauteur doctor. */
    public static final String TESTED_AGAINST = "target: Geyser 2.12.2-SNAPSHOT / Java 26.3; live verification still required";

    private final HauteurExtension extension;
    private final Map<GeyserSession, HauteurSession> states = new ConcurrentHashMap<>();
    private volatile HauteurConfig config;
    /** Derived, allocation-free hot-path view of the config; rewritten only when config reloads. */
    private volatile CommandYRewrite.Config commandConfig;
    private volatile boolean worldManagerShifted;
    private volatile boolean running;
    /** Saved reflection handle for the bootstrap field we replaced, for clean restore. */
    private volatile Field worldManagerField;
    private volatile WorldManager originalWorldManager;
    /** Bootstrap-proxy mode (used when the concrete world-manager field type is not assignable to our wrapper). */
    private volatile Object originalBootstrap;
    private volatile Object bootstrapProxy;
    /** Periodic sweep of closed sessions; cancelled by {@link #stop()} so no task outlives the extension. */
    private volatile ScheduledFuture<?> sweeper;
    /** Conditional retry for the world-manager wrapper when the bootstrap publishes it after post-init (Spigot). */
    private volatile ScheduledFuture<?> worldManagerRetry;
    /** Guards the one-time "not ready yet" log so a retry loop does not spam it. */
    private volatile boolean worldManagerInstallDeferred;

    public HauteurCore(HauteurExtension extension) {
        this.extension = extension;
        HauteurConfig defaults = HauteurConfig.loadDefault();
        this.config = defaults;
        this.commandConfig = deriveCommandConfig(defaults);
    }

    public void start() {
        loadConfig();
        running = config.enabled;
        startSweeper();
        if (!running) {
            extension.logger().info("[Hauteur] disabled by configuration");
            return;
        }
        installShiftedWorldManager();
        extension.logger().info("[Hauteur] windowed height support active - players are translated into"
            + " the client's own Y range; see README for the exact limits and guarantees");
    }

    private void loadConfig() {
        Path dir = extension.dataFolder();
        Path file = dir.resolve("config.properties");
        try {
            if (!Files.exists(file)) {
                Files.createDirectories(dir);
                migrateLegacyConfig(dir, file);
            }
            if (!Files.exists(file)) {
                Files.writeString(file, HauteurConfig.sampleFileContents());
            }
            config = HauteurConfig.load(file);
        } catch (IOException e) {
            extension.logger().warning("[Hauteur] could not read " + file + ", using defaults: " + e.getMessage());
            config = HauteurConfig.loadDefault();
        }
        commandConfig = deriveCommandConfig(config);
        for (String warning : config.warnings) {
            extension.logger().warning("[Hauteur] config: " + warning);
        }
    }

    /**
     * Copies the 1.0.x configuration ({@code extensions/skywindow/config.properties}) into the new data folder
     * the first time Hauteur starts. The old file is left in place, so rolling back the jar keeps working.
     */
    private void migrateLegacyConfig(Path dir, Path file) throws IOException {
        Path legacy = dir.resolveSibling("skywindow").resolve("config.properties");
        if (Files.isRegularFile(legacy)) {
            Files.copy(legacy, file);
            extension.logger().info("[Hauteur] migrated configuration from " + legacy + " to " + file
                + " (the old file is kept)");
        }
    }

    /**
     * Config reload without disturbing live sessions. Handlers read configuration through this core on every
     * packet; the chunk-cache budget is re-applied to every tracked session; enabling re-attaches the pipeline
     * for players already connected; disabling detaches every pipeline but keeps the session states so that a
     * later re-enable does not depend on a reconnect.
     */
    public void reload() {
        loadConfig();
        for (HauteurSession state : states.values()) {
            state.chunkCache().resize(config.chunkCacheMaxChunks, config.chunkCacheMaxMegabytes * 1024L * 1024L);
        }
        running = config.enabled;
        if (running) {
            installShiftedWorldManager();
            attachAll();
        } else {
            cancelWorldManagerInstallRetry();
            worldManagerInstallDeferred = false;
            detachAll();
            unwrapWorldManager();
        }
    }

    public void stop() {
        running = false;
        ScheduledFuture<?> task = sweeper;
        sweeper = null;
        if (task != null) {
            task.cancel(false);
        }
        cancelWorldManagerInstallRetry();
        worldManagerInstallDeferred = false;
        detachAll();
        states.clear();
        unwrapWorldManager();
    }

    public boolean running() {
        return running;
    }

    /**
     * Periodic safety net: sessions that died between initialize and join never fire
     * SessionDisconnectEvent (Geyser only fires it once auth/client data exist), which would leak
     * their state entries on servers with abandoned login attempts. Sweeping closed sessions keeps
     * the map bounded regardless of event-path gaps.
     */
    private void startSweeper() {
        if (sweeper != null) {
            return;
        }
        try {
            sweeper = GeyserImpl.getInstance().getScheduledThread().scheduleWithFixedDelay(() -> {
                try {
                    for (Map.Entry<GeyserSession, HauteurSession> e : states.entrySet()) {
                        if (e.getKey().isClosed()) {
                            HauteurSession orphan = states.remove(e.getKey());
                            if (orphan != null) {
                                orphan.resetChunkCache();
                            }
                        }
                    }
                } catch (Throwable t) {
                    // Swallowed so the periodic task keeps running, but reported: a sweep that fails on every run
                    // leaves orphaned sessions behind, and nothing else would show it.
                    extension.logger().warning("[Hauteur] session sweep failed; orphaned sessions may stay: " + t);
                }
            }, 60, 60, TimeUnit.SECONDS);
        } catch (Throwable t) {
            // Executor unavailable: states are still cleaned by the disconnect event path. Say so once.
            extension.logger().warning("[Hauteur] could not schedule the session sweep; relying on disconnect events: "
                + t);
        }
    }

    /** Removes every pipeline handler. Session states are kept; the handler's removal resets the offset. */
    private void detachAll() {
        for (Map.Entry<GeyserSession, HauteurSession> e : states.entrySet()) {
            HauteurSession state = e.getValue();
            state.setAttached(false);
            var channel = state.channel();
            if (channel != null && channel.isActive()) {
                channel.eventLoop().execute(() -> {
                    if (channel.pipeline().get(HauteurHandler.HANDLER_NAME) != null) {
                        channel.pipeline().remove(HauteurHandler.HANDLER_NAME);
                    }
                });
            }
        }
    }

    /** Re-attaches the pipeline for every open session that is currently tracked. */
    private void attachAll() {
        for (Map.Entry<GeyserSession, HauteurSession> e : states.entrySet()) {
            GeyserSession session = e.getKey();
            HauteurSession state = e.getValue();
            if (session.isClosed() || state.attached()) {
                continue;
            }
            state.refreshWindow();
            tryAttach(session, state, 0);
        }
    }

    public HauteurConfig config() {
        return config;
    }

    public CommandYRewrite.Config commandConfig() {
        return commandConfig;
    }

    private static CommandYRewrite.Config deriveCommandConfig(HauteurConfig config) {
        return new CommandYRewrite.Config(!config.rewriteCommands.isEmpty(), config.rewriteCommands);
    }

    public HauteurSession state(GeyserSession session) {
        return states.get(session);
    }

    /** Manual exact-window move for {@code /hauteur window <realY>} (builder tooling). */
    public boolean forceWindow(GeyserSession session, double realY) {
        HauteurSession state = states.get(session);
        var channel = state == null ? null : state.channel();
        if (channel == null || !channel.isActive()) {
            return false;
        }
        var handler = channel.pipeline().get(HauteurHandler.HANDLER_NAME);
        if (handler instanceof HauteurHandler h) {
            h.forceWindow(realY);
            return true;
        }
        return false;
    }

    public int currentOffset(GeyserSession session) {
        HauteurSession state = states.get(session);
        return state == null ? 0 : state.offset();
    }

    public boolean worldManagerShifted() {
        if (!this.worldManagerShifted) {
            return false;
        }
        // Verify the wrapper is still actually installed (defensive: external bootstrap/field replacement,
        // or a stale proxy/field left behind by a failed unwrap). Fail closed: if we cannot confirm the wrapper
        // is active, non-zero windowing must not proceed.
        try {
            GeyserImpl geyser = GeyserImpl.getInstance();
            if (geyser == null) {
                return false;
            }
            Object bootstrap = geyser.getBootstrap();
            if (bootstrap == null) {
                return false;
            }
            Object proxy = this.bootstrapProxy;
            Object originalBoot = this.originalBootstrap;
            if (proxy != null && originalBoot != null) {
                return bootstrap == proxy;
            }
            Field field = this.worldManagerField;
            if (field == null) {
                return false;
            }
            Object current = field.get(bootstrap);
            return current instanceof ShiftedWorldManager;
        } catch (Throwable t) {
            return false;
        }
    }

    public void onSessionInitialized(GeyserConnection connection) {
        GeyserSession session = cast(connection);
        if (session == null || session.isClosed()) {
            return;
        }
        // Session init happens after server startup, so this is the deterministic fallback when the platform
        // published the world manager after post-init (the Spigot case).
        if (running && !worldManagerShifted) {
            installShiftedWorldManager();
        }
        // State is created even while disabled, so that enabling the extension later can attach it.
        HauteurConfig cfg = config;
        states.computeIfAbsent(session, s -> new HauteurSession(
            () -> recomputeWindow(s), cfg.chunkCacheMaxChunks, cfg.chunkCacheMaxMegabytes * 1024L * 1024L));
    }

    public void onSessionJoined(GeyserConnection connection) {
        GeyserSession session = cast(connection);
        HauteurSession state = session == null ? null : states.get(session);
        if (state == null) {
            return;
        }
        if (running && !worldManagerShifted) {
            installShiftedWorldManager();
        }
        state.refreshWindow();
        tryAttach(session, state, 0);
    }

    public void onSessionDisconnected(GeyserConnection connection) {
        GeyserSession session = cast(connection);
        if (session == null) {
            return;
        }
        HauteurSession state = states.remove(session);
        if (state != null) {
            state.resetChunkCache();
        }
    }

    private void tryAttach(GeyserSession session, HauteurSession state, int attempt) {
        if (!running || state.attached() || session.isClosed()) {
            return;
        }
        long delayMs = attempt < 10 ? 100L : 500L;
        GeyserImpl geyser = GeyserImpl.getInstance();
        if (geyser == null) {
            state.setDegraded(true);
            extension.logger().warning("[Hauteur] Geyser is not running; no attach for this player");
            return;
        }
        try {
            geyser.getScheduledThread().schedule(
                () -> installOrRetry(session, state, attempt), delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // Geyser's scheduler is shutting down (a retry raced with disable): there is nothing left to attach to.
        }
    }

    private void installOrRetry(GeyserSession session, HauteurSession state, int attempt) {
        if (!running || state.attached() || session.isClosed()) {
            return;
        }
        if (attempt > 100) {
            state.setDegraded(true); // surfaced by /hauteur info and doctor; nothing else ever sets it
            extension.logger().warning("[Hauteur] could not attach to "
                + LogSanitizer.playerName(session.bedrockUsername())
                + " (downstream pipeline not found); this player stays in real space - no windowing"
                + " and no collision-read protection for them");
            return;
        }
        Channel channel = downstreamChannel(session);
        if (channel == null || !channel.isActive() || !channel.isOpen()) {
            tryAttach(session, state, attempt + 1);
            return;
        }
        channel.eventLoop().execute(() -> {
            if (!installHandler(session, state, channel)) {
                tryAttach(session, state, attempt + 1);
            }
        });
    }

    /** Runs on the channel event loop. */
    private boolean installHandler(GeyserSession session, HauteurSession state, Channel channel) {
        var pipeline = channel.pipeline();
        if (pipeline.get(HauteurHandler.HANDLER_NAME) != null) {
            return true;
        }
        if (pipeline.get(NetworkConstants.CODEC_NAME) == null || pipeline.get(NetworkConstants.MANAGER_NAME) == null) {
            return false;
        }
        ChannelHandlerContext managerContext = pipeline.context(NetworkConstants.MANAGER_NAME);
        pipeline.addAfter(NetworkConstants.CODEC_NAME, HauteurHandler.HANDLER_NAME,
            new HauteurHandler(new GeyserPlayerSession(session), state, this,
                new GeyserDiagnostics(GeyserImpl.getInstance().getLogger()), managerContext));
        return true;
    }

    private static Channel downstreamChannel(GeyserSession session) {
        var downstream = session.getDownstream();
        if (downstream == null) {
            return null;
        }
        var clientSession = downstream.getSession();
        return clientSession instanceof NetworkSession networkSession ? networkSession.getChannel() : null;
    }

    private HauteurSession.WindowConfig recomputeWindow(GeyserSession session) {
        try {
            // The cache may already be configured in client space: the dimension registry is the
            // authoritative source of the server bounds, including after a respawn.
            var javaDimension = session.getDimensionType();
            int javaMinY = javaDimension.minY();
            int javaMaxY = javaMinY + javaDimension.height();
            BedrockDimension dimension = session.getBedrockDimension();
            return HauteurSession.WindowConfig.of(javaMinY, javaMaxY,
                dimension.minY(), dimension.height(), config.maxOffsetBlocks);
        } catch (Throwable t) {
            extension.logger().warning("[Hauteur] could not read dimension bounds for "
                + LogSanitizer.playerName(session.bedrockUsername()) + ": " + t + " (keeping the previous window)");
            return null;
        }
    }

    /** Result of a single world-manager slot inspection. */
    enum WorldManagerSlotState { READY, ALREADY_WRAPPED, NOT_READY }

    static final class WorldManagerSlot {
        final Field field;
        final WorldManager current; // null when NOT_READY
        final WorldManagerSlotState state;

        WorldManagerSlot(Field field, WorldManager current, WorldManagerSlotState state) {
            this.field = field;
            this.current = current;
            this.state = state;
        }
    }

    /**
     * Finds the bootstrap's world-manager field and classifies its current value. A null value means the
     * platform has not published the manager yet (e.g. Geyser-Spigot sets it after GeyserImpl.start()).
     */
    static WorldManagerSlot inspectWorldManagerSlot(Object bootstrap) throws ReflectiveOperationException {
        Field field = findWorldManagerField(bootstrap.getClass());
        field.setAccessible(true);
        Object current = field.get(bootstrap);
        if (current == null) {
            return new WorldManagerSlot(field, null, WorldManagerSlotState.NOT_READY);
        }
        if (current instanceof ShiftedWorldManager wrapper) {
            return new WorldManagerSlot(field, wrapper, WorldManagerSlotState.ALREADY_WRAPPED);
        }
        if (current instanceof WorldManager manager) {
            return new WorldManagerSlot(field, manager, WorldManagerSlotState.READY);
        }
        throw new IllegalStateException("unexpected world manager: " + current);
    }

    /**
     * Geyser keeps its {@link WorldManager} on the platform bootstrap, usually in a private field, so
     * this is the extension's single guarded reflection point. If the field cannot be found or written,
     * Hauteur still removes block/placement desync (packet layer) but keeps the documented limitation that
     * session-aware direct world reads (collision corrections) may still disagree on platforms where
     * the manager is consulted; the log says so explicitly.
     *
     * <p>On Geyser-Spigot the world manager is published after {@code GeyserImpl.start()} returns, which is
     * after the post-initialize event this extension listens to. A {@code null} field is therefore "not ready
     * yet", not an incompatibility: we retry on the next session and on a short conditional check until the
     * bootstrap publishes a manager or the extension stops.</p>
     *
     * <p>Two install modes are used: direct field replacement when the slot type accepts our
     * {@link ShiftedWorldManager}, and a bootstrap {@link java.lang.reflect.Proxy} that intercepts
     * {@code getWorldManager()} when the slot is typed as a concrete platform subclass (e.g.
     * Geyser-Spigot's {@code GeyserSpigotWorldManager}). The proxy mode keeps core reads shifted
     * through {@code GeyserImpl.worldManager()} without requiring a subclass of the platform type.</p>
     */
    private synchronized void installShiftedWorldManager() {
        try {
            GeyserImpl geyser = GeyserImpl.getInstance();
            Object bootstrap = geyser == null ? null : geyser.getBootstrap();
            if (bootstrap == null) {
                worldManagerShifted = false;
                scheduleWorldManagerInstallRetry("bootstrap not ready yet");
                return;
            }

            // Proxy mode already active: the proxy's getWorldManager() returns our wrapper.
            if (bootstrapProxy != null && originalBootstrap != null && bootstrap == bootstrapProxy) {
                worldManagerShifted = true;
                worldManagerInstallDeferred = false;
                cancelWorldManagerInstallRetry();
                return;
            }

            WorldManagerSlot slot = inspectWorldManagerSlot(bootstrap);
            switch (slot.state) {
                case ALREADY_WRAPPED -> {
                    ShiftedWorldManager shifted = (ShiftedWorldManager) slot.current;
                    clearBootstrapProxyState(geyser);
                    // Re-wrap with THIS core's offset function. The existing wrapper may belong to a stale core
                    // instance (e.g. failed unwrap on stop + extension reload) whose session map is empty, which would
                    // make direct reads ignore the active window while the packet layer windows — dangerous desync.
                    ShiftedWorldManager ours = rewrapOwned(shifted, this::currentOffset);
                    // Re-read under the same synchronized block: only replace a field that is still that wrapper.
                    Object latest = slot.field.get(bootstrap);
                    if (latest != slot.current) {
                        // Something changed concurrently; retry on next opportunity.
                        worldManagerShifted = false;
                        scheduleWorldManagerInstallRetry("world manager changed while adopting wrapper");
                        return;
                    }
                    if (slot.field.getType().isAssignableFrom(ShiftedWorldManager.class)) {
                        slot.field.set(bootstrap, ours);
                        this.worldManagerField = slot.field;
                        this.originalWorldManager = ours.delegate();
                        this.bootstrapProxy = null;
                        this.originalBootstrap = null;
                        worldManagerShifted = true;
                        worldManagerInstallDeferred = false;
                        cancelWorldManagerInstallRetry();
                        return;
                    } else {
                        // Unexpected shape (should not happen: we just read our wrapper from this field).
                        installBootstrapWorldManagerProxy(geyser, bootstrap, ours);
                        worldManagerShifted = true;
                        worldManagerInstallDeferred = false;
                        cancelWorldManagerInstallRetry();
                        return;
                    }
                }
                case NOT_READY -> {
                    clearBootstrapProxyState(geyser);
                    worldManagerShifted = false;
                    scheduleWorldManagerInstallRetry("world manager not published yet");
                    return;
                }
                case READY -> {
                    // Re-read under the same synchronized block: only replace a field that is still the original.
                    Object latest = slot.field.get(bootstrap);
                    if (latest instanceof ShiftedWorldManager) {
                        installShiftedWorldManager(); // will take the ALREADY_WRAPPED branch
                        return;
                    }
                    if (latest != slot.current) {
                        worldManagerShifted = false;
                        scheduleWorldManagerInstallRetry("world manager changed while installing");
                        return;
                    }
                    ShiftedWorldManager wrapper = new ShiftedWorldManager(slot.current, this::currentOffset,
                        ShiftedWorldManager.readsRealWorld(slot.current));
                    if (slot.field.getType().isAssignableFrom(ShiftedWorldManager.class)) {
                        try {
                            clearBootstrapProxyState(geyser);
                            slot.field.set(bootstrap, wrapper);
                            this.worldManagerField = slot.field;
                            this.originalWorldManager = slot.current;
                            this.bootstrapProxy = null;
                            this.originalBootstrap = null;
                            extension.logger().info("[Hauteur] world manager wrapped: session-aware direct reads now follow the window");
                        } catch (Throwable fieldSetFail) {
                            // Fall back to bootstrap proxy (unexpected concrete-type/module issue).
                            installBootstrapWorldManagerProxy(geyser, bootstrap, wrapper);
                            extension.logger().info("[Hauteur] world manager wrapped (bootstrap proxy fallback): session-aware direct reads now follow the window");
                        }
                    } else {
                        installBootstrapWorldManagerProxy(geyser, bootstrap, wrapper);
                        extension.logger().info("[Hauteur] world manager wrapped (bootstrap proxy): session-aware direct reads now follow the window");
                    }
                    worldManagerShifted = true;
                    worldManagerInstallDeferred = false;
                    cancelWorldManagerInstallRetry();
                }
            }
        } catch (Throwable t) {
            worldManagerShifted = false;
            cancelWorldManagerInstallRetry();
            extension.logger().warning("[Hauteur] could not wrap the platform world manager (" + t
                + "); high-altitude movement corrections from Geyser-side direct world reads may still occur -"
                + " run /hauteur doctor after updating Geyser");
        }
    }

    private void scheduleWorldManagerInstallRetry(String reason) {
        if (!running || worldManagerShifted) {
            return;
        }
        if (!worldManagerInstallDeferred) {
            worldManagerInstallDeferred = true;
            extension.logger().info("[Hauteur] world manager not wrapped yet (" + reason
                + "); Hauteur will install the wrapper when it becomes available (session init/join or conditional retry)");
        }
        if (worldManagerRetry != null) {
            return;
        }
        GeyserImpl geyser = GeyserImpl.getInstance();
        if (geyser == null) {
            return;
        }
        try {
            final java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
            worldManagerRetry = geyser.getScheduledThread().scheduleWithFixedDelay(() -> {
                try {
                    if (!running || worldManagerShifted) {
                        cancelWorldManagerInstallRetry();
                        return;
                    }
                    int n = attempts.incrementAndGet();
                    if (n == 1 || n % 50 == 0) {
                        extension.logger().info("[Hauteur] world-manager wrap retry #" + n
                            + (worldManagerShifted ? " (already wrapped)" : ""));
                    }
                    if (n > 150) { // ~30s
                        extension.logger().warning("[Hauteur] world manager still not published after conditional retries;"
                            + " Hauteur will keep trying on session init/join; run /hauteur doctor to confirm");
                        cancelWorldManagerInstallRetry();
                        return;
                    }
                    installShiftedWorldManager();
                } catch (Throwable ignored) {
                    // installShiftedWorldManager already logs real failures; keep the retry alive
                }
            }, 200, 200, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            // No scheduler: session-init/join will still try.
        }
    }

    private void cancelWorldManagerInstallRetry() {
        ScheduledFuture<?> task = worldManagerRetry;
        worldManagerRetry = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    /**
     * Rebuilds a wrapper around the real delegate with a new offset function. Used when adopting an
     * already-wrapped slot so a stale wrapper (from a previous core instance whose session map is empty)
     * cannot keep serving offset 0 while this core windows sessions.
     */
    static ShiftedWorldManager rewrapOwned(ShiftedWorldManager existing, java.util.function.ToIntFunction<GeyserSession> offsetFor) {
        WorldManager delegate = existing.delegate();
        while (delegate instanceof ShiftedWorldManager nested) {
            delegate = nested.delegate();
        }
        return new ShiftedWorldManager(delegate, offsetFor, ShiftedWorldManager.readsRealWorld(delegate));
    }

    /**
     * Match by type, not name: platforms declare this with platform-specific names and subclasses
     * (Geyser-Spigot uses {@code private GeyserSpigotWorldManager geyserWorldManager}). Final fields
     * are skipped: we do not fight immutability that Geyser relies on elsewhere.
     */
    private void unwrapWorldManager() {
        // Proxy mode: restore the original bootstrap on GeyserImpl.
        Object proxy = this.bootstrapProxy;
        Object originalBoot = this.originalBootstrap;
        if (proxy != null && originalBoot != null) {
            try {
                GeyserImpl geyser = GeyserImpl.getInstance();
                if (geyser != null && geyser.getBootstrap() == proxy) {
                    setFinalField(geyser, "bootstrap", originalBoot);
                }
                // Restored (or proxy was no longer installed) - safe to forget.
                this.bootstrapProxy = null;
                this.originalBootstrap = null;
                this.originalWorldManager = null;
                this.worldManagerField = null;
                worldManagerShifted = false;
                return;
            } catch (Throwable t) {
                extension.logger().warning("[Hauteur] could not restore the proxied bootstrap: " + t
                    + " — wrapper may remain active; restart the server if collisions/block reads look wrong");
                // Keep state so a future attempt can retry; mark as not shifted so status is honest.
                worldManagerShifted = false;
                return;
            }
        }

        Field field = worldManagerField;
        WorldManager original = originalWorldManager;
        if (field == null || original == null) {
            return;
        }
        try {
            Object bootstrap = GeyserImpl.getInstance().getBootstrap();
            if (bootstrap != null && field.get(bootstrap) instanceof ShiftedWorldManager) {
                field.set(bootstrap, original);
            }
            this.worldManagerField = null;
            this.originalWorldManager = null;
            worldManagerShifted = false;
        } catch (Throwable t) {
            // A leftover wrapper is not harmless on a reload: the process keeps running. The next enable adopts it
            // (see installShiftedWorldManager), so this is reported rather than fatal.
            extension.logger().warning("[Hauteur] could not restore the platform world manager: " + t
                + " — wrapper may remain active; restart the server if collisions/block reads look wrong");
            worldManagerShifted = false;
        }
    }

    /**
     * Installs a bootstrap proxy that returns {@code wrapper} from {@code getWorldManager()}. Used when the
     * platform's concrete world-manager field cannot accept a {@link ShiftedWorldManager} instance because it is
     * typed as a platform-specific subclass (e.g. Geyser-Spigot's {@code GeyserSpigotWorldManager}).
     */
    private void installBootstrapWorldManagerProxy(GeyserImpl geyser, Object bootstrap, ShiftedWorldManager wrapper)
        throws ReflectiveOperationException {
        if (bootstrapProxy != null && originalBootstrap != null && geyser.getBootstrap() == bootstrapProxy) {
            return; // already installed
        }
        Class<?>[] interfaces = allInterfaces(bootstrap.getClass());
        Object proxy = java.lang.reflect.Proxy.newProxyInstance(
            bootstrap.getClass().getClassLoader(),
            interfaces,
            (proxyObj, method, args) -> {
                if (method.getName().equals("getWorldManager") && (args == null || args.length == 0)) {
                    return wrapper;
                }
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "equals" -> proxyObj == args[0];
                        case "hashCode" -> System.identityHashCode(proxyObj);
                        case "toString" -> "HauteurBootstrapProxy(" + bootstrap + ")";
                        default -> method.invoke(bootstrap, args);
                    };
                }
                try {
                    return method.invoke(bootstrap, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause() != null ? e.getCause() : e;
                }
            });
        setFinalField(geyser, "bootstrap", proxy);
        this.originalBootstrap = bootstrap;
        this.bootstrapProxy = proxy;
        this.originalWorldManager = wrapper.delegate();
        this.worldManagerField = null;
    }

    private static Class<?>[] allInterfaces(Class<?> type) {
        java.util.LinkedHashSet<Class<?>> out = new java.util.LinkedHashSet<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Class<?> itf : c.getInterfaces()) {
                collectInterfaces(itf, out);
            }
        }
        // Ensure the GeyserBootstrap interface is present even if class hierarchy is unusual.
        try {
            collectInterfaces(Class.forName("org.geysermc.geyser.GeyserBootstrap"), out);
        } catch (Throwable ignored) {
            // not on classpath in unit tests; not fatal
        }
        return out.toArray(new Class<?>[0]);
    }

    private static void collectInterfaces(Class<?> itf, java.util.Set<Class<?>> out) {
        if (itf == null || !out.add(itf)) {
            return;
        }
        for (Class<?> parent : itf.getInterfaces()) {
            collectInterfaces(parent, out);
        }
    }

    private static void setFinalField(Object target, String fieldName, Object value) throws ReflectiveOperationException {
        Field f = findDeclaredField(target.getClass(), fieldName);
        f.setAccessible(true);
        try {
            Field theUnsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Object unsafe = theUnsafe.get(null);
            long offset = (long) unsafe.getClass().getMethod("objectFieldOffset", Field.class).invoke(unsafe, f);
            unsafe.getClass().getMethod("putObject", Object.class, long.class, Object.class)
                .invoke(unsafe, target, offset, value);
        } catch (Throwable unsafeFail) {
            try {
                f.set(target, value);
            } catch (Throwable reflectionFail) {
                reflectionFail.addSuppressed(unsafeFail);
                if (reflectionFail instanceof ReflectiveOperationException re) {
                    throw re;
                }
                throw new ReflectiveOperationException("cannot set field " + fieldName + " on " + target.getClass().getName(), reflectionFail);
            }
        }
    }

    private static Field findDeclaredField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // keep walking
            }
        }
        throw new NoSuchFieldException(name + " on " + type.getName());
    }

    private void clearBootstrapProxyState(GeyserImpl geyser) {
        Object proxy = this.bootstrapProxy;
        Object originalBoot = this.originalBootstrap;
        if (proxy == null || originalBoot == null) {
            this.bootstrapProxy = null;
            this.originalBootstrap = null;
            return;
        }
        if (geyser != null) {
            try {
                if (geyser.getBootstrap() == proxy) {
                    setFinalField(geyser, "bootstrap", originalBoot);
                }
            } catch (Throwable t) {
                extension.logger().warning("[Hauteur] could not clear stale bootstrap proxy: " + t
                    + " — wrapper may remain active");
                return; // keep state for a future retry
            }
        }
        this.bootstrapProxy = null;
        this.originalBootstrap = null;
    }

    private static Field findWorldManagerField(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (WorldManager.class.isAssignableFrom(f.getType())
                    && !Modifier.isStatic(f.getModifiers())
                    && !Modifier.isFinal(f.getModifiers())) {
                    return f;
                }
            }
        }
        throw new IllegalStateException("no settable WorldManager field found on " + type.getName());
    }

    private static GeyserSession cast(GeyserConnection connection) {
        return connection instanceof GeyserSession session ? session : null;
    }
}

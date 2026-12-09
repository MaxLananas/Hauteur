package io.github.maxlananas.hauteur.session;

import io.github.maxlananas.hauteur.translate.WindowedChunks;
import io.github.maxlananas.hauteur.window.WindowRules;
import org.cloudburstmc.math.vector.Vector3i;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * All mutable Hauteur state for one Bedrock player. Nothing here is global: every field belongs to a
 * single GeyserSession and is discarded with it.
 *
 * <p>Threading. The window switch runs as one task under the handler's freeze lock, on the channel event
 * loop. Fields written there are {@code volatile} so that the outbound path, which can run on Geyser's
 * tick thread, can read them. Fields that only the event loop touches are plain. {@link ChunkCache} is
 * synchronized because session and reload threads clear it. {@code ghostRevertPositions} is concurrent
 * because outbound writes add to it while the event loop drains it.</p>
 */
public final class HauteurSession {

    /** Immutable snapshot of the dimension bounds the window math needs. Recomputed at login/respawn. */
    public record WindowConfig(boolean needed, int javaMinY, int javaMaxY, int clientMinY, int clientHeight, int minOffset, int maxOffset) {
        public static WindowConfig of(int javaMinY, int javaMaxY, int clientMinY, int clientHeight, int maxOffsetOverride) {
            int autoMax = WindowRules.maxUsefulOffset(javaMaxY, clientMinY, clientHeight);
            boolean needed = WindowRules.windowingNeeded(javaMinY, javaMaxY, clientMinY, clientHeight);
            int maxOffset = 0;
            int minOffset = 0;
            if (needed) {
                minOffset = WindowRules.minUsefulOffset(javaMinY, clientMinY);
                maxOffset = Math.max(0, autoMax);
                if (maxOffsetOverride > 0) {
                    int cap = WindowRules.floorToSection(maxOffsetOverride);
                    minOffset = Math.max(minOffset, -cap);
                    maxOffset = Math.min(cap, maxOffset);
                }
            }
            return new WindowConfig(needed, javaMinY, javaMaxY, clientMinY, clientHeight, minOffset, maxOffset);
        }

        public WindowedChunks.Params chunkParams(int offset) {
            return WindowedChunks.Params.of(offset, javaMinY, javaMaxY - javaMinY, clientMinY, clientHeight);
        }

        /** Whether a client-space Y is inside the window the Bedrock client can display. */
        public boolean clientYVisible(int clientY) {
            return clientY >= clientMinY && clientY < clientMinY + clientHeight;
        }

        /** A real Y a player may be moved to: finite, and inside the real dimension [javaMinY, javaMaxY). */
        public boolean acceptsRealY(double realY) {
            return Double.isFinite(realY) && realY >= javaMinY && realY < javaMaxY;
        }
    }

    /**
     * Callback so the state can recompute its snapshot from live session data without owning the session.
     * Returns null when the dimension cannot be read right now; the caller then keeps its previous snapshot.
     */
    public interface WindowConfigSource {
        WindowConfig recompute();
    }

    private static final int WATCH_RING_LIMIT = 192;
    /**
     * Distinct dropped destroys kept for the re-check after a freeze. Estimated, not measured: a Vector3i and its
     * set entry are about 56 bytes, so 256 of them are about 16 KB per session. Past the limit a position is not
     * re-checked; that is counted in {@link Stat#GHOST_OVERFLOWS}, not dropped silently.
     */
    public static final int GHOST_REVERT_LIMIT = 256;

    /**
     * Counters shown by {@code /hauteur stats}. Every counter is addressed through this enum, so a reset covers all
     * of them by construction: a counter cannot be added without also being reset.
     */
    public enum Stat {
        IN_TRANSLATED, OUT_TRANSLATED, CHUNK_WINDOWED, CHUNK_REPLAYS, WINDOW_SWITCHES, DROPPED_WHILE_FROZEN,
        CHUNK_ANOMALIES, ACTIONS_HELD, HELD_OVERFLOW, CHUNK_UNCACHEABLE, JOURNAL_OVERFLOWS, TRANSFORM_FAILURES,
        FREEZE_COUNT, FREEZE_NANOS,
        /** Chunks evicted to fit the cache budget; they are not replayed on a switch. */
        CHUNK_EVICTED_BUDGET,
        /** Dropped destroys that could not be recorded for the re-check because the list was full. */
        GHOST_OVERFLOWS
    }

    private final WindowConfigSource windowConfigSource;
    /**
     * Packet classes whose transform failed during this session, mapped to the first error. Quarantine is per
     * session: a new connection starts with none, and /hauteur doctor reports this player's list only.
     */
    private final Map<String, String> quarantine = new ConcurrentHashMap<>();

    /** The downstream channel once attached; used to detach cleanly on disable/reload. */
    private volatile io.netty.channel.Channel channel;
    private volatile WindowConfig window;
    /**
     * True when the cached window snapshot may predate Geyser's own dimension setup: {@code ChunkUtils.loadDimension}
     * runs in the login/respawn translators, i.e. after this handler sees those packets. The window is therefore
     * re-derived at the next chunk or position packet, never trusted from the login packet itself.
     */
    private volatile boolean windowDirty = true;
    /** Current height offset O: client Y = real Y - O. Written only by the window switch. */
    private final Map<Integer, Integer> teleportFrames = new LinkedHashMap<>();

    /** Store the frame Geyser used; the 26.3 teleport acknowledgement may be delayed across switches. */
    public synchronized void rememberTeleportFrame(int id, int frameOffset) {
        if (teleportFrames.size() >= 1024) {
            teleportFrames.remove(teleportFrames.keySet().iterator().next());
        }
        teleportFrames.put(id, frameOffset);
    }

    public synchronized Integer takeTeleportFrame(int id) {
        return teleportFrames.remove(id);
    }

    public synchronized void clearTeleportFrames() {
        teleportFrames.clear();
    }

    private volatile int offset;
    private volatile boolean attached;
    /** True from the flip of a window switch until its freeze ends. Outbound writes are held or dropped meanwhile. */
    private volatile boolean frozen;
    private volatile long lastSwitchAtMs;
    private volatile boolean watch;
    /** Incremented on every freeze start and reset; a scheduled unfreeze acts only if its epoch is still current. */
    private volatile long freezeEpoch;
    /** Offset the client's frame was built with when the current freeze started. */
    private volatile int frozenFrameOffset;
    /**
     * Anchor for frame resolution: the player's last known real Y. It is set by the switch trigger (the
     * authoritative server position for teleports, the client's own position otherwise) and advanced by each
     * held packet that resolves.
     */
    private volatile double lastSeenRealY;
    /** Nanotime at which the current freeze started; bounds how far the player can plausibly have travelled. */
    private volatile long switchStartNanos;

    /** Original chunks plus journaled block changes, for replay during a window switch. Synchronized internally. */
    private final ChunkCache chunkCache;
    /** Dropped destroys to re-check after a freeze. Guarded by this: see {@link #recordGhostRevert}. */
    private final Set<Vector3i> ghostRevertPositions = new LinkedHashSet<>();
    private final Deque<String> watchRing = new ArrayDeque<>(WATCH_RING_LIMIT);

    private volatile int playerJavaId = -1;
    private final AtomicBoolean switchQueued = new AtomicBoolean();
    /** True after attach exhausted its retries: the session runs untranslated; surfaced in info/doctor. */
    private volatile boolean degraded;
    /** Incremented on login/respawn; a switch or ghost queued before a world change must not act on the new world. */
    private volatile long worldGeneration;
    /** Cooldown multiplier (1..8) while switches keep arriving back-to-back (anti oscillation storm). */
    private volatile int switchBackoff = 1;
    /** Last completed freeze duration, and running totals for the stats view. */
    private volatile long lastFreezeNanos;
    /** Per-session counters, indexed by {@link Stat#ordinal()}. Write through {@link #count}, read through {@link #total}. */
    private final LongAdder[] counters = new LongAdder[Stat.values().length];
    /** Totals captured by the last {@link #resetStats()}, indexed like {@link #counters}. */
    private final long[] baseline = new long[Stat.values().length];
    private volatile boolean statsReset;
    /** Chunk evictions of the cache already reflected in {@link Stat#CHUNK_EVICTED_BUDGET}. Guarded by this. */
    private long budgetEvictionsCounted;

    // Accessors. Writers are the handler (transitions, on the channel's event loop, under freezeLock), HauteurCore
    // (attach and detach, and the reload path) and the watch command. The fields are volatile, so readers see the
    // latest value, but a setter is not a lock: multi-field transitions still need freezeLock.

    public io.netty.channel.Channel channel() {
        return channel;
    }

    public void setChannel(io.netty.channel.Channel value) {
        this.channel = value;
    }

    public WindowConfig window() {
        return window;
    }

    public boolean windowDirty() {
        return windowDirty;
    }

    public void setWindowDirty(boolean value) {
        this.windowDirty = value;
    }

    public int offset() {
        return offset;
    }

    public void setOffset(int value) {
        this.offset = value;
    }

    public boolean attached() {
        return attached;
    }

    public void setAttached(boolean value) {
        this.attached = value;
    }

    public boolean frozen() {
        return frozen;
    }

    public void setFrozen(boolean value) {
        this.frozen = value;
    }

    public long lastSwitchAtMs() {
        return lastSwitchAtMs;
    }

    public void setLastSwitchAtMs(long value) {
        this.lastSwitchAtMs = value;
    }

    public boolean watch() {
        return watch;
    }

    public void setWatch(boolean value) {
        this.watch = value;
    }

    public long freezeEpoch() {
        return freezeEpoch;
    }

    public int frozenFrameOffset() {
        return frozenFrameOffset;
    }

    public void setFrozenFrameOffset(int value) {
        this.frozenFrameOffset = value;
    }

    public double lastSeenRealY() {
        return lastSeenRealY;
    }

    public void setLastSeenRealY(double value) {
        this.lastSeenRealY = value;
    }

    public long switchStartNanos() {
        return switchStartNanos;
    }

    public void setSwitchStartNanos(long value) {
        this.switchStartNanos = value;
    }

    public int playerJavaId() {
        return playerJavaId;
    }

    public void setPlayerJavaId(int value) {
        this.playerJavaId = value;
    }

    public boolean degraded() {
        return degraded;
    }

    public void setDegraded(boolean value) {
        this.degraded = value;
    }

    public long worldGeneration() {
        return worldGeneration;
    }

    public int switchBackoff() {
        return switchBackoff;
    }

    public void setSwitchBackoff(int value) {
        this.switchBackoff = value;
    }

    public long lastFreezeNanos() {
        return lastFreezeNanos;
    }

    public void setLastFreezeNanos(long value) {
        this.lastFreezeNanos = value;
    }

    /** Next freeze epoch. Called under freezeLock only. */
    public long nextFreezeEpoch() {
        return ++freezeEpoch;
    }

    /** Next world generation. Synchronised: it is bumped from login/respawn and read by queued work. */
    public synchronized long nextWorldGeneration() {
        return ++worldGeneration;
    }

    /** Adds one to a stats counter. */
    public void count(Stat stat) {
        counters[stat.ordinal()].increment();
    }

    /** Adds {@code delta} to a stats counter. */
    public void add(Stat stat, long delta) {
        counters[stat.ordinal()].add(delta);
    }

    /** Lifetime total of a stats counter. */
    public long total(Stat stat) {
        return counters[stat.ordinal()].sum();
    }

    /** Total since the last {@link #resetStats()}, or since the session started when there was none. */
    public synchronized long sinceReset(Stat stat) {
        return total(stat) - baseline[stat.ordinal()];
    }

    /** Whether {@code /hauteur stats reset} has run in this session. */
    public boolean statsReset() {
        return statsReset;
    }

    /** Captures every counter as the new baseline. Covers all of {@link Stat}, by construction. */
    public synchronized void resetStats() {
        for (Stat stat : Stat.values()) {
            baseline[stat.ordinal()] = total(stat);
        }
        statsReset = true;
    }

    /**
     * Copies the cache's budget evictions into the session counters. Called after each cache write, and before a
     * report, so that a reload that shrinks the budget is counted too.
     */
    public synchronized void countBudgetEvictions() {
        long total = chunkCache.budgetEvictions();
        if (total > budgetEvictionsCounted) {
            add(Stat.CHUNK_EVICTED_BUDGET, total - budgetEvictionsCounted);
            budgetEvictionsCounted = total;
        }
    }

    /** The chunk cache. It synchronises itself; callers need no lock of their own. */
    public ChunkCache chunkCache() {
        return chunkCache;
    }

    /** The switch-queued latch: set by the first requester, cleared by the switch itself. */
    public AtomicBoolean switchQueued() {
        return switchQueued;
    }

    /** Outcome of {@link #recordGhostRevert}. */
    public enum GhostRecord { RECORDED, DUPLICATE, FULL }

    /**
     * Records a dropped destroy for the re-check after the freeze. The duplicate test, the size test and the add
     * happen under one lock: the outbound path (tick thread) and the drain (event loop) can race, and a separate
     * check-then-add could exceed {@link #GHOST_REVERT_LIMIT}.
     */
    public synchronized GhostRecord recordGhostRevert(Vector3i position) {
        if (ghostRevertPositions.contains(position)) {
            return GhostRecord.DUPLICATE;
        }
        if (ghostRevertPositions.size() >= GHOST_REVERT_LIMIT) {
            return GhostRecord.FULL;
        }
        ghostRevertPositions.add(position);
        return GhostRecord.RECORDED;
    }

    /** Takes the recorded dropped destroys and empties the list, in one step. */
    public synchronized List<Vector3i> takeGhostReverts() {
        List<Vector3i> taken = new ArrayList<>(ghostRevertPositions);
        ghostRevertPositions.clear();
        return taken;
    }

    public synchronized void clearGhostReverts() {
        ghostRevertPositions.clear();
    }

    public synchronized int ghostRevertCount() {
        return ghostRevertPositions.size();
    }

    public HauteurSession(WindowConfigSource windowConfigSource, int maxChunks, long maxBytes) {
        this.windowConfigSource = windowConfigSource;
        this.chunkCache = new ChunkCache(maxChunks, maxBytes);
        for (int i = 0; i < counters.length; i++) {
            counters[i] = new LongAdder();
        }
    }

    /**
     * Re-derives the window from live session data. When the source cannot answer (it returns null), the
     * previous snapshot is kept: a transient read failure must not switch windowing off while the client is
     * shifted, because the packets would then pass untranslated in the wrong frame.
     */
    public boolean refreshWindow() {
        WindowConfig next = windowConfigSource.recompute();
        if (next == null) {
            return false;
        }
        this.window = next;
        return true;
    }

    /** A respawn invalidates the old world's bounds before the new registry entry is loaded. */
    public void clearWindow() {
        window = null;
    }

    public void resetChunkCache() {
        chunkCache.clear();
    }

    /** Records a packet type that failed to transform. The first error for a type is kept. */
    public void recordQuarantine(String typeName, String reason) {
        quarantine.putIfAbsent(typeName, reason);
    }

    /** Packet types quarantined in this session, with their first error. A live, read-only view. */
    public Map<String, String> quarantine() {
        return Collections.unmodifiableMap(quarantine);
    }

    public synchronized void pushWatchLine(String line) {
        if (watchRing.size() >= WATCH_RING_LIMIT) {
            watchRing.pollFirst();
        }
        watchRing.addLast(line);
    }

    public synchronized List<String> watchSnapshot() {
        return new ArrayList<>(watchRing);
    }
}

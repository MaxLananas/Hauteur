package io.github.maxlananas.hauteur.session;

import org.geysermc.mcprotocollib.protocol.data.game.level.LightUpdateData;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityInfo;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;
import org.junit.jupiter.api.Test;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ChunkCache and WindowConfig behaviour that the pipeline relies on. Chunk-packet instances are not
 * needed: the cache API under test takes them by reference only, so the tests use null payloads where
 * the cache must never dereference them... which is itself a property we assert (the cache is
 * transport-agnostic bookkeeping, no packet parsing happens inside it).
 */
class HauteurSessionTest {

    @Test
    void windowConfigDisablesItselfWhenTheWorldFits() {
        // extended-height client and a vanilla-sized world
        HauteurSession.WindowConfig w = HauteurSession.WindowConfig.of(-64, 320, -512, 1024, 0);
        assertFalse(w.needed());
        assertEquals(0, w.maxOffset());

        // world taller than the client window
        HauteurSession.WindowConfig bte = HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 0);
        assertTrue(bte.needed());
        assertEquals(1440, bte.maxOffset());

        // override caps the offset; capping to 0 or below turns windowing off entirely (identity)
        HauteurSession.WindowConfig capped = HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 512);
        assertTrue(capped.needed());
        assertEquals(512, capped.maxOffset());
    }

    @Test
    void overrideAboveTheUsefulMaximumIsClampedToIt() {
        // floorToSection(1952 + 512 - 1024) = 1440: an override cannot raise the offset past it
        HauteurSession.WindowConfig w = HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 99_999);
        assertTrue(w.needed());
        assertEquals(1440, w.maxOffset());
    }

    @Test
    void windowingCanReachBelowClientFloor() {
        HauteurSession.WindowConfig w = HauteurSession.WindowConfig.of(-64, 192, 0, 256, 0);
        assertTrue(w.needed());
        assertEquals(-64, w.minOffset());
        assertEquals(0, w.maxOffset());
        assertTrue(HauteurSession.WindowConfig.of(-64, 192, 0, 256, 512).needed());
        assertEquals(-32, HauteurSession.WindowConfig.of(-64, 192, 0, 256, 32).minOffset());
    }

    @Test
    void chunkParamsUseRealDimensionSectionCount() {
        HauteurSession.WindowConfig bte = HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 0);
        var params = bte.chunkParams(1440);
        assertEquals(1440, params.offset());
        assertEquals(-64, params.javaMinY());
        assertEquals(126, params.sectionCount()); // (1952+64)/16
    }

    @Test
    void changingDimensionDoesNotReuseOldBoundsWhenLookupFails() {
        AtomicReference<HauteurSession.WindowConfig> source = new AtomicReference<>(
            HauteurSession.WindowConfig.of(-64, 320, 0, 256, 0));
        HauteurSession state = new HauteurSession(source::get, 16, 1 << 20);
        assertTrue(state.refreshWindow());
        state.clearWindow();
        source.set(null);
        assertFalse(state.refreshWindow());
        assertNull(state.window());
        source.set(HauteurSession.WindowConfig.of(0, 512, 0, 128, 0));
        assertTrue(state.refreshWindow());
        assertEquals(128, state.window().clientHeight());
        assertEquals(512, state.window().javaMaxY());
    }

    @Test
    void stateRefreshAndResetRoundTrip() {
        HauteurSession state = new HauteurSession(
            () -> HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 0), 16, 1 << 20);
        state.refreshWindow();
        assertTrue(state.window().needed());
        // cache starts empty and survives resets
        assertEquals(0, state.chunkCache().size());
        state.resetChunkCache();
        assertEquals(0, state.chunkCache().size());
    }

    @Test
    void forceWindowAcceptsOnlyFiniteRealYInsideTheDimension() {
        // The real dimension is [-64, 1952). The command must not move a player outside it.
        HauteurSession.WindowConfig w = HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 0);
        assertTrue(w.acceptsRealY(-64), "the lowest block is accepted");
        assertTrue(w.acceptsRealY(1951.9), "a fraction below the top is inside");
        assertTrue(w.acceptsRealY(0));
        assertFalse(w.acceptsRealY(-64.001), "just below the bottom is outside");
        assertFalse(w.acceptsRealY(1952), "the top is exclusive");
        assertFalse(w.acceptsRealY(Double.NaN), "NaN is not a position");
        assertFalse(w.acceptsRealY(Double.POSITIVE_INFINITY));
        assertFalse(w.acceptsRealY(Double.NEGATIVE_INFINITY));
    }

    @Test
    void budgetEvictionsReachTheSessionCounterExactlyOnce() {
        HauteurSession state = new HauteurSession(
            () -> HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 0), 64, 1 << 20);
        for (int i = 0; i < 6; i++) {
            state.chunkCache().put(new ClientboundLevelChunkWithLightPacket(i, 0, new byte[1000], Map.of(),
                new BlockEntityInfo[0],
                new LightUpdateData(new BitSet(), new BitSet(), new BitSet(), new BitSet(), List.of(), List.of())));
        }
        state.chunkCache().resize(2, 1 << 20);
        state.countBudgetEvictions();
        state.countBudgetEvictions();
        assertEquals(4, state.sinceReset(HauteurSession.Stat.CHUNK_EVICTED_BUDGET));
    }

    @Test
    void failedRereadKeepsThePreviousWindowInsteadOfSwitchingWindowingOff() {
        // A transient dimension-read failure must not turn windowing off while the client is shifted.
        AtomicReference<HauteurSession.WindowConfig> next =
            new AtomicReference<>(HauteurSession.WindowConfig.of(-64, 1952, -512, 1024, 0));
        HauteurSession state = new HauteurSession(next::get, 16, 1 << 20);
        state.refreshWindow();
        assertTrue(state.window().needed());

        next.set(null);
        state.refreshWindow();
        assertTrue(state.window().needed());
        assertEquals(1440, state.window().maxOffset());
    }

    @Test
    void windowStaysUnsetUntilTheDimensionHasBeenReadOnce() {
        HauteurSession state = new HauteurSession(() -> null, 16, 1 << 20);
        state.refreshWindow();
        assertNull(state.window());
    }

    @Test
    void quarantineIsPerSessionAndKeepsTheFirstError() {
        HauteurSession first = new HauteurSession(() -> null, 64, 1 << 20);
        HauteurSession second = new HauteurSession(() -> null, 64, 1 << 20);
        first.recordQuarantine("ClientboundX", "inbound: first");
        first.recordQuarantine("ClientboundX", "inbound: second");
        assertEquals(Map.of("ClientboundX", "inbound: first"), first.quarantine());
        assertTrue(second.quarantine().isEmpty(), "a different session must not inherit the quarantine");
        assertThrows(UnsupportedOperationException.class, () -> first.quarantine().put("Other", "x"));
    }

    @Test
    void statsResetCoversEveryCounter() {
        HauteurSession state = new HauteurSession(() -> null, 64, 1 << 20);
        for (HauteurSession.Stat stat : HauteurSession.Stat.values()) {
            state.add(stat, 5);
        }
        assertFalse(state.statsReset());
        state.resetStats();
        assertTrue(state.statsReset());
        for (HauteurSession.Stat stat : HauteurSession.Stat.values()) {
            assertEquals(0, state.sinceReset(stat), stat.name() + " must be reset");
            state.count(stat);
            assertEquals(1, state.sinceReset(stat), stat.name());
            assertEquals(6, state.total(stat), stat.name() + " keeps its lifetime total");
        }
    }

    @Test
    void transitionAccessorsRoundTripAndCountersAdvance() {
        HauteurSession state = new HauteurSession(() -> null, 8, 1 << 20);
        state.setOffset(48);
        state.setFrozen(true);
        state.setLastSeenRealY(12.5);
        assertEquals(48, state.offset());
        assertTrue(state.frozen());
        assertEquals(12.5, state.lastSeenRealY());

        // The increments return the new value, as ++field did, and never repeat it.
        long first = state.nextFreezeEpoch();
        long second = state.nextFreezeEpoch();
        assertEquals(first + 1, second);
        assertEquals(second, state.freezeEpoch());

        long gen = state.worldGeneration();
        assertEquals(gen + 1, state.nextWorldGeneration());
        assertEquals(gen + 1, state.worldGeneration());
    }

    @Test
    void droppedDestroysAreRecordedOnceAndCappedUnderContention() throws Exception {
        HauteurSession state = new HauteurSession(() -> null, 64, 1 << 20);
        org.cloudburstmc.math.vector.Vector3i same = org.cloudburstmc.math.vector.Vector3i.from(1, 2, 3);
        assertEquals(HauteurSession.GhostRecord.RECORDED, state.recordGhostRevert(same));
        assertEquals(HauteurSession.GhostRecord.DUPLICATE, state.recordGhostRevert(same));
        assertEquals(List.of(same), state.takeGhostReverts());
        assertEquals(0, state.ghostRevertCount());

        // Eight threads race for more positions than the limit. A check-then-add without one lock let
        // the list grow past the limit; the cap must hold exactly.
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger recorded = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<?>> tasks = new java.util.ArrayList<>();
        for (int t = 0; t < 8; t++) {
            int base = t * 1000;
            tasks.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < 1000; i++) {
                    if (state.recordGhostRevert(org.cloudburstmc.math.vector.Vector3i.from(base + i, 0, 0))
                        == HauteurSession.GhostRecord.RECORDED) {
                        recorded.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        go.countDown();
        for (java.util.concurrent.Future<?> task : tasks) {
            task.get();
        }
        pool.shutdown();
        assertEquals(HauteurSession.GHOST_REVERT_LIMIT, recorded.get());
        assertEquals(HauteurSession.GHOST_REVERT_LIMIT, state.ghostRevertCount());
    }
}

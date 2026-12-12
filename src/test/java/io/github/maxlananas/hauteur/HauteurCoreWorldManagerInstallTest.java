package io.github.maxlananas.hauteur;

import io.github.maxlananas.hauteur.world.ShiftedWorldManager;
import org.geysermc.geyser.level.WorldManager;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.GameMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Regression tests for the world-manager wrapper install. On Geyser-Spigot the world manager field exists but
 * is null during the post-initialize event (the plugin sets it after GeyserImpl.start() returns). That is a
 * "not ready yet" condition, not an incompatibility, so the extension must retry instead of giving up.
 */
class HauteurCoreWorldManagerInstallTest {

    /** Minimal concrete WorldManager for reflection tests. */
    static final class DummyWorldManager extends WorldManager {
        @Override
        public int getBlockAt(GeyserSession session, int x, int y, int z) {
            return 0;
        }

        @Override
        public boolean hasOwnChunkCache() {
            return true;
        }

        @Override
        public GameMode getDefaultGameMode(GeyserSession session) {
            return null;
        }
    }

    /** Mirrors a Spigot bootstrap whose world manager has not been published yet. */
    static final class BootstrapWithNullManager {
        private DummyWorldManager worldManager;
    }

    /** Mirrors a bootstrap that already has its world manager. */
    static final class BootstrapWithManager {
        private WorldManager worldManager = new DummyWorldManager();
    }

    /** Mirrors a bootstrap whose field type is the concrete platform type (as on Spigot). */
    static final class BootstrapWithConcreteTypedField {
        private DummyWorldManager geyserWorldManager;
    }

    static final class BootstrapWithAlreadyWrappedManager {
        private WorldManager worldManager = new ShiftedWorldManager(new DummyWorldManager(), session -> 0, session -> true);
    }

    static final class BootstrapWithUnexpectedType {
        private String worldManager = "not a world manager";
    }

    static final class BootstrapWithoutManagerField {
        private int somethingElse;
    }

    @Test
    void nullManagerFieldIsNotReadyNotAnError() throws Exception {
        BootstrapWithNullManager bootstrap = new BootstrapWithNullManager();
        HauteurCore.WorldManagerSlot slot = HauteurCore.inspectWorldManagerSlot(bootstrap);

        assertEquals(HauteurCore.WorldManagerSlotState.NOT_READY, slot.state);
        assertNull(slot.current);
    }

    @Test
    void concreteTypedNullManagerFieldIsNotReady() throws Exception {
        // Regression: Geyser-Spigot declares the field as a concrete GeyserSpigotWorldManager, not WorldManager.
        BootstrapWithConcreteTypedField bootstrap = new BootstrapWithConcreteTypedField();
        HauteurCore.WorldManagerSlot slot = HauteurCore.inspectWorldManagerSlot(bootstrap);

        assertEquals(HauteurCore.WorldManagerSlotState.NOT_READY, slot.state);
        assertNull(slot.current);
    }

    @Test
    void publishedManagerIsReady() throws Exception {
        BootstrapWithManager bootstrap = new BootstrapWithManager();
        HauteurCore.WorldManagerSlot slot = HauteurCore.inspectWorldManagerSlot(bootstrap);

        assertEquals(HauteurCore.WorldManagerSlotState.READY, slot.state);
        assertSame(bootstrap.worldManager, slot.current);
    }

    @Test
    void alreadyWrappedManagerIsRecognized() throws Exception {
        BootstrapWithAlreadyWrappedManager bootstrap = new BootstrapWithAlreadyWrappedManager();
        HauteurCore.WorldManagerSlot slot = HauteurCore.inspectWorldManagerSlot(bootstrap);

        assertEquals(HauteurCore.WorldManagerSlotState.ALREADY_WRAPPED, slot.state);
        assertSame(bootstrap.worldManager, slot.current);
    }

    @Test
    void unexpectedFieldTypeIsRejected() {
        BootstrapWithUnexpectedType bootstrap = new BootstrapWithUnexpectedType();
        assertThrows(IllegalStateException.class, () -> HauteurCore.inspectWorldManagerSlot(bootstrap));
    }

    @Test
    void missingFieldIsRejected() {
        BootstrapWithoutManagerField bootstrap = new BootstrapWithoutManagerField();
        assertThrows(IllegalStateException.class, () -> HauteurCore.inspectWorldManagerSlot(bootstrap));
    }

    @Test
    void nullThenPublishedManagerIsDetectedOnNextInspection() throws Exception {
        // The actual Spigot lifecycle: post-init sees null, then the plugin publishes the manager.
        BootstrapWithConcreteTypedField bootstrap = new BootstrapWithConcreteTypedField();

        HauteurCore.WorldManagerSlot before = HauteurCore.inspectWorldManagerSlot(bootstrap);
        assertEquals(HauteurCore.WorldManagerSlotState.NOT_READY, before.state);

        DummyWorldManager published = new DummyWorldManager();
        before.field.set(bootstrap, published);

        HauteurCore.WorldManagerSlot after = HauteurCore.inspectWorldManagerSlot(bootstrap);
        assertEquals(HauteurCore.WorldManagerSlotState.READY, after.state);
        assertSame(published, after.current);
    }

    @Test
    void concreteTypedPublishedManagerNeedsProxyInstallMode() throws Exception {
        // Regression: Geyser-Spigot publishes a GeyserSpigotWorldManager into a field typed as that concrete
        // class. Hauteur cannot assign a ShiftedWorldManager (which extends WorldManager, not the concrete
        // subclass) to that field, so the install must use bootstrap-proxy mode instead of direct field set.
        BootstrapWithConcreteTypedField bootstrap = new BootstrapWithConcreteTypedField();
        DummyWorldManager published = new DummyWorldManager();
        bootstrap.geyserWorldManager = published;

        HauteurCore.WorldManagerSlot slot = HauteurCore.inspectWorldManagerSlot(bootstrap);
        assertEquals(HauteurCore.WorldManagerSlotState.READY, slot.state);
        assertSame(published, slot.current);
        assertFalse(slot.field.getType().isAssignableFrom(ShiftedWorldManager.class),
            "concrete platform field must not accept a ShiftedWorldManager; proxy mode is required");
    }

    @Test
    void readySlotCanBeWrappedAndRestored() throws Exception {
        // End-to-end at the reflection level: null -> ready (publish) -> wrap -> inspect sees wrapped -> unwrap.
        BootstrapWithManager bootstrap = new BootstrapWithManager();
        WorldManager original = bootstrap.worldManager;

        HauteurCore.WorldManagerSlot ready = HauteurCore.inspectWorldManagerSlot(bootstrap);
        assertEquals(HauteurCore.WorldManagerSlotState.READY, ready.state);

        ShiftedWorldManager wrapper = new ShiftedWorldManager(ready.current, session -> 16, session -> true);
        ready.field.set(bootstrap, wrapper);

        HauteurCore.WorldManagerSlot wrapped = HauteurCore.inspectWorldManagerSlot(bootstrap);
        assertEquals(HauteurCore.WorldManagerSlotState.ALREADY_WRAPPED, wrapped.state);
        assertSame(original, ((ShiftedWorldManager) wrapped.current).delegate());

        // Simulate unwrap.
        wrapped.field.set(bootstrap, ((ShiftedWorldManager) wrapped.current).delegate());
        HauteurCore.WorldManagerSlot restored = HauteurCore.inspectWorldManagerSlot(bootstrap);
        assertEquals(HauteurCore.WorldManagerSlotState.READY, restored.state);
        assertSame(original, restored.current);
    }

    @Test
    void rewrapOwnedReplacesStaleOffsetFunctionAndKeepsRealDelegate() throws Exception {
        // Regression: a stale wrapper left by a failed unwrap/reload may carry an offset function
        // bound to an old core instance whose session map is empty (always returns 0). Adopting it
        // as-is would make direct reads ignore the active window while the packet layer windows.
        DummyWorldManager original = new DummyWorldManager();
        ShiftedWorldManager stale = new ShiftedWorldManager(original, session -> 999, session -> true);

        java.util.concurrent.atomic.AtomicInteger called = new java.util.concurrent.atomic.AtomicInteger(-1);
        ShiftedWorldManager ours = HauteurCore.rewrapOwned(stale, session -> { called.set(16); return 16; });

        // Must unwrap to the real delegate, not wrap the stale wrapper.
        assertSame(original, ours.delegate());
        // The new wrapper must be a distinct object.
        org.junit.jupiter.api.Assertions.assertNotSame(stale, ours);

        // Sanity: the stale wrapper still points at the old offset function (would be dangerous if reused).
        assertSame(original, stale.delegate());
    }

    @Test
    void rewrapOwnedUnwrapsDoubleWrappedDelegate() throws Exception {
        DummyWorldManager original = new DummyWorldManager();
        ShiftedWorldManager inner = new ShiftedWorldManager(original, session -> 1, session -> true);
        ShiftedWorldManager outer = new ShiftedWorldManager(inner, session -> 2, session -> true);

        ShiftedWorldManager ours = HauteurCore.rewrapOwned(outer, session -> 16);

        assertSame(original, ours.delegate());
    }
}

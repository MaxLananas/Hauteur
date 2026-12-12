package io.github.maxlananas.hauteur.pipeline;

import io.github.maxlananas.hauteur.HauteurConfig;
import io.github.maxlananas.hauteur.session.HauteurSession;
import io.github.maxlananas.hauteur.translate.CommandYRewrite;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.math.vector.Vector3d;
import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PlayerAction;
import org.geysermc.mcprotocollib.protocol.data.game.level.LightUpdateData;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityInfo;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundRespawnPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundTeleportEntityPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundAcceptTeleportationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockUpdatePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundMovePlayerPosPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPlayerActionPacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end checks of {@link HauteurHandler} on an {@link EmbeddedChannel}. The pipeline is laid out as in
 * production: {@code hauteur} sits before Geyser's manager handler. Server packets enter through
 * {@code writeInbound}; packets the handler forwards to Geyser come out of {@code readInbound}; client
 * packets enter through {@code writeOutbound} and reach the server through {@code readOutbound}.
 *
 * <p>The dimension is a legacy-window case: Java [-64, 320) against a client window [0, 256). The window
 * is needed, and the largest useful offset is 64.</p>
 */
class HauteurHandlerTest {

    private static final String MANAGER = "manager";
    private static final int PLAYER_ID = 42;
    /** Real Y above the top client edge margin (256 - 64 = 192): triggers a switch to offset 64. */
    private static final double HIGH_REAL_Y = 200;
    private static final int TARGET_OFFSET = 64;
    /**
     * Freeze length in the test clock. Netty's EmbeddedChannel runs every scheduled task that is due on each
     * write, so a zero-length freeze would end inside the switch that started it. The clock is frozen (see
     * Rig) and advanced explicitly, so the freeze lasts exactly as long as the test says.
     */
    private static final long FREEZE_MS = 500;

    /** Fixed-state player: the test controls what the pipeline can observe about the Geyser session. */
    private static final class FakeSession implements PlayerSession {
        boolean spawned = true;
        boolean hasEntity = true;
        final List<String> messages = new ArrayList<>();
        int chunkMinY;
        int chunkHeight;
        boolean deferWorldSetup;
        final List<Runnable> worldTasks = new ArrayList<>();
        int rehomeFrom = Integer.MIN_VALUE;
        int rehomeTo = Integer.MIN_VALUE;
        int rehomeCalls = 0;

        @Override
        public void afterWorldPacket(Runnable task) {
            if (deferWorldSetup) {
                worldTasks.add(task);
            } else {
                task.run();
            }
        }

        @Override
        public void setChunkBounds(int minY, int height) {
            chunkMinY = minY;
            chunkHeight = height;
        }

        @Override
        public String bedrockUsername() {
            return "Tester";
        }

        @Override
        public boolean isSpawned() {
            return spawned;
        }

        @Override
        public boolean hasPlayerEntity() {
            return hasEntity;
        }

        @Override
        public Vector3f playerPosition() {
            return Vector3f.from(0, HIGH_REAL_Y, 0);
        }

        @Override
        public float playerYaw() {
            return 90f;
        }

        @Override
        public float playerPitch() {
            return 5f;
        }

        @Override
        public void sendMessage(String message) {
            messages.add(message);
        }

        @Override
        public int blockAt(int x, int y, int z) {
            return 0;
        }

        @Override
        public void rehomeEntities(int fromOffset, int toOffset) {
            rehomeCalls++;
            rehomeFrom = fromOffset;
            rehomeTo = toOffset;
        }
    }

    private static final class RecordingDiagnostics implements Diagnostics {
        final List<String> infos = new ArrayList<>();
        final List<String> errors = new ArrayList<>();

        @Override
        public void info(String message) {
            infos.add(message);
        }

        @Override
        public void error(String message, Throwable cause) {
            errors.add(message);
        }
    }

    private static final class FakeSettings implements PipelineSettings {
        final HauteurConfig config = HauteurConfig.loadDefault();
        boolean running = true;
        boolean worldManagerShifted = true;

        FakeSettings() {
            config.freezeMs = FREEZE_MS;
        }

        @Override
        public boolean running() {
            return running;
        }

        @Override
        public HauteurConfig config() {
            return config;
        }

        @Override
        public CommandYRewrite.Config commandConfig() {
            return new CommandYRewrite.Config(false, Set.of());
        }

        @Override
        public boolean worldManagerShifted() {
            return worldManagerShifted;
        }
    }

    private static final class RecordingManager extends ChannelDuplexHandler {
        final List<Object> received = new ArrayList<>();

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            received.add(msg);
            ctx.fireChannelRead(msg);
        }
    }

    /** One wired pipeline plus the handles the scenarios inspect. */
    private static final class Rig {
        final EmbeddedChannel channel = new EmbeddedChannel();
        final RecordingManager manager = new RecordingManager();
        final HauteurSession state;
        final FakeSession session = new FakeSession();
        final FakeSettings settings = new FakeSettings();
        final RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        final HauteurHandler handler;
        private HauteurSession.WindowConfig window;

        Rig(HauteurSession.WindowConfig window) {
            this.window = window;
            this.state = new HauteurSession(() -> this.window, 64, 1 << 20);
            this.state.setPlayerJavaId(PLAYER_ID);
            channel.freezeTime(); // scheduled tasks run only when endFreeze() advances the clock
            channel.pipeline().addLast(MANAGER, manager);
            ChannelHandlerContext managerContext = channel.pipeline().context(MANAGER);
            this.handler = new HauteurHandler(session, state, settings, diagnostics, managerContext);
            channel.pipeline().addFirst(HauteurHandler.HANDLER_NAME, handler);
        }

        /** Client-to-server movement at the given client-space Y, as the Bedrock client sends it. */
        ServerboundMovePlayerPosPacket move(double clientY) {
            return new ServerboundMovePlayerPosPacket(true, false, 0.5, clientY, 0.5);
        }

        /** Sends a client movement through the pipeline; returns what reached the server, if anything. */
        Object sendMove(ServerboundMovePlayerPosPacket packet) {
            channel.writeOutbound(packet);
            return channel.readOutbound();
        }

        /** Ends the freeze: advances the test clock past it and runs the scheduled unfreeze. */
        void endFreeze() {
            channel.advanceTimeBy(FREEZE_MS, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
        }

        /** Drains every packet the handler forwarded to Geyser. */
        List<Object> drainInbound() {
            List<Object> out = new ArrayList<>();
            Object o;
            while ((o = channel.readInbound()) != null) {
                out.add(o);
            }
            return out;
        }
    }

    private static HauteurSession.WindowConfig windowNeeded() {
        // Java [-64, 320) against the legacy client window [0, 256): needed, maxOffset 64.
        return HauteurSession.WindowConfig.of(-64, 320, 0, 256, 0);
    }

    private static HauteurSession.WindowConfig windowNotNeeded() {
        // The client range contains the complete Java dimension.
        return HauteurSession.WindowConfig.of(-64, 320, -64, 384, 0);
    }

    private static ClientboundLevelChunkWithLightPacket chunk(int x, int z) {
        return new ClientboundLevelChunkWithLightPacket(x, z, new byte[64], Map.of(), new BlockEntityInfo[0],
            new LightUpdateData(new BitSet(), new BitSet(), new BitSet(), new BitSet(), List.of(), List.of()));
    }

    @Test
    void respawnWaitsForGeyserDimensionSetupBeforeForwardingChunks() {
        Rig rig = new Rig(windowNeeded());
        rig.session.deferWorldSetup = true;
        rig.manager.received.clear();
        var respawn = new ClientboundRespawnPacket(null, false, false);
        rig.channel.writeInbound(respawn);
        rig.channel.writeInbound(chunk(2, 3));
        assertEquals(1, rig.manager.received.size());
        assertSame(respawn, rig.manager.received.get(0));
        assertNull(rig.state.window(), "old dimension must not be reused");

        // The fake Geyser executor finishes translating the respawn and exposes the new End-like bounds.
        rig.window = HauteurSession.WindowConfig.of(-64, 320, 0, 128, 0);
        assertEquals(1, rig.session.worldTasks.size());
        rig.session.worldTasks.remove(0).run();
        rig.channel.runPendingTasks();
        // First successful read is confirmed once more before release (guards against late dimension updates).
        assertEquals(1, rig.manager.received.size(), "chunk must stay queued until the dimension setup is confirmed");
        assertEquals(1, rig.session.worldTasks.size(), "confirmation pass must be scheduled");
        rig.session.worldTasks.remove(0).run();
        rig.channel.runPendingTasks();
        assertEquals(128, rig.session.chunkHeight);
        assertEquals(2, rig.manager.received.size());
        var forwarded = (ClientboundLevelChunkWithLightPacket) rig.manager.received.get(1);
        assertEquals(8 * 8, forwarded.getChunkData().length, "chunk uses the new 128-high client bounds");
        assertEquals(128, rig.state.window().clientHeight());
    }

    @Test
    void unavailableDimensionClosesInsteadOfForwardingUntranslatedPackets() {
        Rig rig = new Rig(windowNeeded());
        rig.session.deferWorldSetup = true;
        rig.manager.received.clear();
        rig.channel.writeInbound(new ClientboundRespawnPacket(null, false, false));
        rig.channel.writeInbound(chunk(2, 3));
        rig.window = null;
        // Dimension never becomes available: drain the bounded retry attempts, then the handler must close.
        for (int i = 0; i < 30 && !rig.session.worldTasks.isEmpty(); i++) {
            rig.session.worldTasks.remove(0).run();
        }
        rig.channel.runPendingTasks();
        assertFalse(rig.channel.isActive(), "session must close rather than forward untranslated queued packets");
        assertEquals(1, rig.manager.received.size(), "queued chunk must not reach Geyser unshifted");
    }

    @Test
    void detachedHandlerDoesNotReapplyAStaleDimensionSetup() {
        Rig rig = new Rig(windowNeeded());
        rig.session.deferWorldSetup = true;
        rig.channel.writeInbound(new ClientboundRespawnPacket(null, false, false));
        rig.channel.pipeline().remove(rig.handler);
        rig.session.worldTasks.remove(0).run();
        rig.channel.runPendingTasks();
        assertFalse(rig.state.attached());
        assertEquals(256, rig.session.chunkHeight, "stale callback must not change cache bounds");
    }

    @Test
    void respawnToPassthroughDimensionRestoresRealChunkBounds() {
        // Regression: after windowing in a tall dimension (e.g. Nullscape End), returning to a
        // passthrough dimension (e.g. vanilla Overworld) must restore the real chunk cache bounds.
        // Otherwise Geyser keeps the previous client-window bounds and the dimension is broken.
        Rig rig = new Rig(windowNeeded());
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();
        assertEquals(TARGET_OFFSET, rig.state.offset());
        assertEquals(0, rig.session.chunkMinY);
        assertEquals(256, rig.session.chunkHeight);

        rig.session.deferWorldSetup = true;
        rig.channel.writeInbound(new ClientboundRespawnPacket(null, false, false));
        rig.window = windowNotNeeded(); // vanilla overworld: [-64,320) inside [-64,320)
        while (!rig.session.worldTasks.isEmpty()) {
            rig.session.worldTasks.remove(0).run();
        }
        rig.channel.runPendingTasks();

        assertEquals(0, rig.state.offset(), "offset must reset on dimension change");
        assertFalse(rig.state.window().needed(), "new dimension should be passthrough");
        assertEquals(-64, rig.session.chunkMinY, "passthrough dimension must restore real minY");
        assertEquals(384, rig.session.chunkHeight, "passthrough dimension must restore real height");
    }

    @Test
    void delayedTeleportAcknowledgementUsesTheFrameOfTheOriginalTeleport() {
        Rig rig = new Rig(windowNeeded());
        var teleport = new ClientboundPlayerPositionPacket(17, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of());
        rig.channel.writeInbound(teleport);
        var forwarded = (ClientboundPlayerPositionPacket) rig.channel.readInbound();
        assertEquals(136, forwarded.getPosition().getY(), 0.0);
        assertEquals(64, rig.state.offset());
        rig.state.setOffset(-64); // the delayed Geyser confirmation outlived another window switch
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 136, 0, 0, 0));
        var ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0);
        assertEquals(17, ack.getId());
    }

    @Test
    void delayedTeleportAckAfterDimensionChangeUsesOriginalFrame() {
        Rig rig = new Rig(windowNeeded());
        var teleport = new ClientboundPlayerPositionPacket(17, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of());
        rig.channel.writeInbound(teleport);
        var forwarded = (ClientboundPlayerPositionPacket) rig.channel.readInbound();
        assertEquals(136, forwarded.getPosition().getY(), 0.0);
        assertEquals(64, rig.state.offset());

        // Dimension change resets offset to 0 but must NOT discard the pending teleport frame.
        rig.session.deferWorldSetup = true;
        rig.channel.writeInbound(new ClientboundRespawnPacket(null, false, false));
        while (!rig.session.worldTasks.isEmpty()) {
            rig.session.worldTasks.remove(0).run();
        }
        rig.channel.runPendingTasks();
        assertEquals(0, rig.state.offset(), "dimension change resets offset");

        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 136, 0, 0, 0));
        var ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0, "delayed ack must use the original frame, not post-respawn offset 0");
    }

    @Test
    void teleportAckWithoutRememberedFrameFallsBackToCurrentOffset() {
        Rig rig = new Rig(windowNeeded());
        rig.state.setOffset(64);
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(99, 0, 136, 0, 0, 0));
        var ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0, "unknown id falls back to current offset");
    }

    @Test
    void teleportFrameIsConsumedAfterAcknowledgement() {
        Rig rig = new Rig(windowNeeded());
        var teleport = new ClientboundPlayerPositionPacket(17, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of());
        rig.channel.writeInbound(teleport);
        rig.channel.readInbound(); // drain
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 136, 0, 0, 0));
        ServerboundAcceptTeleportationPacket ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0);

        // Same id again: frame was consumed, so fallback to current offset (64).
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 136, 0, 0, 0));
        ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0, "second ack uses current offset after frame consumed");
        // Now change offset to prove it really used current offset, not a stale frame.
        rig.state.setOffset(0);
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 136, 0, 0, 0));
        ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(136, ack.getY(), 0.0, "after consumption, only current offset applies");
    }

    @Test
    void multipleDelayedTeleportAcksUseTheirOriginalFramesAcrossSwitches() {
        Rig rig = new Rig(windowNeeded());

        // Teleport 1 at offset 64 (real Y=200 -> client Y=136).
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(1, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        var fwd1 = (ClientboundPlayerPositionPacket) rig.channel.readInbound();
        assertEquals(136, fwd1.getPosition().getY(), 0.0);
        assertEquals(64, rig.state.offset());

        // Teleport 2 after a switch to offset 128 (real Y=320 -> client Y=192).
        rig.state.setOffset(128);
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(2, Vector3d.from(0, 320, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        var fwd2 = (ClientboundPlayerPositionPacket) rig.channel.readInbound();
        assertEquals(192, fwd2.getPosition().getY(), 0.0);
        assertEquals(128, rig.state.offset());

        // Acks arrive late and out of order, after another offset change.
        rig.state.setOffset(0);
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(2, 0, 192, 0, 0, 0));
        var ack2 = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(320, ack2.getY(), 0.0, "ack for teleport 2 must use frame 128");
        assertEquals(2, ack2.getId());

        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(1, 0, 136, 0, 0, 0));
        var ack1 = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack1.getY(), 0.0, "ack for teleport 1 must use frame 64");
        assertEquals(1, ack1.getId());
    }

    @Test
    void reusedTeleportIdUsesLatestFrame() {
        Rig rig = new Rig(windowNeeded());

        // Teleport id 17 at offset 64.
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(17, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        rig.channel.readInbound();
        assertEquals(64, rig.state.offset());

        // Ack consumes the frame.
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 136, 0, 0, 0));
        var ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0);

        // Same ID reused by server for a new teleport in a different frame.
        rig.state.setOffset(128);
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(17, Vector3d.from(0, 320, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        var fwd = (ClientboundPlayerPositionPacket) rig.channel.readInbound();
        assertEquals(192, fwd.getPosition().getY(), 0.0, "new teleport must use current offset");

        // Delayed ack for the reused id must map back with the new frame (128), not stale/empty.
        rig.state.setOffset(0);
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(17, 0, 192, 0, 0, 0));
        ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(320, ack.getY(), 0.0, "reused teleport id must use latest remembered frame");
    }

    @Test
    void teleportIdReusedBeforeAckOverwritesFrame() {
        Rig rig = new Rig(windowNeeded());
        // First teleport with id 5 at offset 64 (real Y=200 -> client Y=136).
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(5, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        rig.channel.readInbound();
        // Same id reused before ack, now at offset 128 (real Y=320 -> client Y=192).
        rig.state.setOffset(128);
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(5, Vector3d.from(0, 320, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        rig.channel.readInbound();

        // Ack arrives after another switch; must use the latest frame for id 5 (128).
        rig.state.setOffset(0);
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(5, 0, 192, 0, 0, 0));
        var ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(320, ack.getY(), 0.0, "reused id before ack must use latest frame (server receives real Y)");
    }

    @Test
    void delayedAckAfterDimensionChangeAndReconnectUsesOnlyLiveSessionState() {
        Rig rig = new Rig(windowNeeded());

        // Teleport before dimension change.
        rig.channel.writeInbound(new ClientboundPlayerPositionPacket(7, Vector3d.from(0, 200, 0), Vector3d.ZERO,
            0f, 0f, List.of()));
        rig.channel.readInbound();
        assertEquals(64, rig.state.offset());

        // Dimension change: frame must survive (offset resets).
        rig.session.deferWorldSetup = true;
        rig.channel.writeInbound(new ClientboundRespawnPacket(null, false, false));
        while (!rig.session.worldTasks.isEmpty()) {
            rig.session.worldTasks.remove(0).run();
        }
        rig.channel.runPendingTasks();
        assertEquals(0, rig.state.offset());

        // Ack still uses original pre-respawn frame.
        rig.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(7, 0, 136, 0, 0, 0));
        var ack = (ServerboundAcceptTeleportationPacket) rig.channel.readOutbound();
        assertEquals(200, ack.getY(), 0.0, "pre-respawn ack must survive dimension change");

        // Simulate reconnect: old handler removed, session state reset (as on disconnect).
        rig.channel.pipeline().remove(rig.handler);
        rig.state.resetChunkCache();
        rig.state.clearTeleportFrames();
        rig.state.setOffset(0);

        // New session/handler after reconnect must not reuse stale frame.
        Rig fresh = new Rig(windowNeeded());
        fresh.state.setOffset(0);
        fresh.channel.writeOutbound(new ServerboundAcceptTeleportationPacket(7, 0, 136, 0, 0, 0));
        ServerboundAcceptTeleportationPacket freshAck = (ServerboundAcceptTeleportationPacket) fresh.channel.readOutbound();
        assertEquals(136, freshAck.getY(), 0.0, "after reconnect new session must not apply stale teleport frame");
    }

    @Test
    void activeDimensionUsesClientBoundsAndDetachRestoresJavaBounds() {
        Rig rig = new Rig(windowNeeded());
        assertEquals(0, rig.session.chunkMinY);
        assertEquals(256, rig.session.chunkHeight);
        rig.channel.pipeline().remove(rig.handler);
        assertEquals(-64, rig.session.chunkMinY);
        assertEquals(384, rig.session.chunkHeight);
    }

    @Test
    void movementPassesUnchangedAtOffsetZero() {
        Rig rig = new Rig(windowNeeded());
        ServerboundMovePlayerPosPacket low = rig.move(100);

        assertSame(low, rig.sendMove(low));
        assertEquals(0, rig.state.offset());
        assertTrue(rig.drainInbound().isEmpty());
    }

    @Test
    void lowMovementSwitchesToNegativeOffset() {
        Rig rig = new Rig(windowNeeded());
        ServerboundMovePlayerPosPacket trigger = rig.move(10);
        assertSame(trigger, rig.sendMove(trigger));
        assertEquals(-64, rig.state.offset());
        var snap = (ClientboundTeleportEntityPacket) rig.drainInbound().get(0);
        assertEquals(74, snap.getPosition().getY(), 1e-9);
    }

    @Test
    void highMovementSwitchesWindowAndSnapsClientToItsClientY() {
        Rig rig = new Rig(windowNeeded());
        ServerboundMovePlayerPosPacket trigger = rig.move(HIGH_REAL_Y);

        // The triggering packet was sent in real space (offset 0 when written), so it passes unchanged.
        assertSame(trigger, rig.sendMove(trigger));
        assertEquals(TARGET_OFFSET, rig.state.offset());
        assertTrue(rig.state.frozen(), "the switch freezes movement until the freeze ends");
        assertEquals(1, rig.state.total(HauteurSession.Stat.WINDOW_SWITCHES));

        List<Object> injected = rig.drainInbound();
        assertEquals(1, injected.size(), "one snap, no chunk to replay");
        var snap = (ClientboundTeleportEntityPacket) injected.get(0);
        assertEquals(PLAYER_ID, snap.getId());
        assertEquals(HIGH_REAL_Y - TARGET_OFFSET, snap.getPosition().getY(), 1e-9,
            "snap is placed at clientY = realY - offset");
    }

    @Test
    void switchReplayAndSnapPassThroughTheManager() {
        Rig rig = new Rig(windowNeeded());
        rig.channel.writeInbound(chunk(0, 0));
        rig.drainInbound();
        rig.manager.received.clear();
        rig.sendMove(rig.move(HIGH_REAL_Y));
        assertEquals(2, rig.manager.received.size());
        assertTrue(rig.manager.received.get(0) instanceof ClientboundLevelChunkWithLightPacket);
        assertTrue(rig.manager.received.get(1) instanceof ClientboundTeleportEntityPacket);
    }

    @Test
    void noWindowingWhenWorldManagerWrapperMissing() {
        Rig rig = new Rig(windowNeeded());
        rig.settings.worldManagerShifted = false;
        rig.session.spawned = true;
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.channel.runPendingTasks();
        rig.endFreeze();

        assertEquals(0, rig.state.offset(), "must not apply a non-zero window offset without the world manager wrapper");
        assertTrue(rig.state.degraded(), "session must be marked degraded");
        assertTrue(rig.diagnostics.errors.stream().anyMatch(m -> m.contains("refusing non-zero window offset")),
                "must log explicit refusal");
    }

    @Test
    void wrapperLostWhileOffsetActiveForcesRecoveryToRealSpace() {
        Rig rig = new Rig(windowNeeded());
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();
        assertEquals(TARGET_OFFSET, rig.state.offset(), "precondition: windowing active");
        assertFalse(rig.state.degraded(), "precondition: not degraded");

        // Simulate wrapper loss (failed unwrap/reload/access) while a non-zero offset is already active.
        rig.settings.worldManagerShifted = false;

        // Same real position would normally keep the same target offset (target == previous == 64).
        // The handler must not stay silently at a non-zero offset without the wrapper.
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();

        assertEquals(0, rig.state.offset(), "must recover to real space when wrapper is lost while offset is active");
        assertTrue(rig.state.degraded(), "session must be marked degraded after wrapper loss");

        // A subsequent attempt to enter a non-zero window must also be refused.
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.channel.runPendingTasks();
        rig.endFreeze();
        assertEquals(0, rig.state.offset(), "must not re-enter windowed mode after recovery without wrapper");
    }

    @Test
    void movementHeldAcrossSwitchIsReplayedInTheNewFrame() {
        Rig rig = new Rig(windowNeeded());
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.drainInbound();

        // The client moved after the snap, so its Y is in the new frame (136 + 1 = 137). The packet must
        // be held while the freeze lasts, not sent.
        assertNull(rig.sendMove(rig.move(137)));

        rig.endFreeze(); // held packets are flushed
        assertFalse(rig.state.frozen());
        var replayed = (ServerboundMovePlayerPosPacket) rig.channel.readOutbound();
        assertEquals(HIGH_REAL_Y + 1, replayed.getY(), 1e-9,
            "the held packet is replayed at its real Y (137 + offset 64)");
    }

    private static ServerboundPlayerActionPacket dig(int x, int y, int z) {
        return new ServerboundPlayerActionPacket(PlayerAction.START_DIGGING, Vector3i.from(x, y, z), Direction.UP, 0);
    }

    /** Client Y 100 is visible in both candidate frames of the window (previous 0, current 64). */
    private static final int DIG_Y = 100;

    @Test
    void droppedDestroysAreRevertedAfterTheFreezeUpToTheLimit() {
        Rig rig = new Rig(windowNeeded());
        rig.settings.config.freezeHoldActions = false; // dropped, so each one must be recorded for the re-check
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.drainInbound();
        int dugs = 10;
        for (int x = 0; x < dugs; x++) {
            rig.channel.writeOutbound(dig(x, DIG_Y, 0));
        }
        assertNull(rig.channel.readOutbound(), "a dropped destroy is not forwarded");
        rig.endFreeze();
        Set<Integer> reverted = new HashSet<>();
        for (Object o : rig.drainInbound()) {
            if (o instanceof ClientboundBlockUpdatePacket update) {
                reverted.add(update.getEntry().getPosition().getX());
            }
        }
        assertEquals(dugs, reverted.size(), "every dropped destroy is re-checked, not only the first eight");
        assertEquals(0, rig.state.sinceReset(HauteurSession.Stat.GHOST_OVERFLOWS));
    }

    @Test
    void destroysBeyondTheRevertListAreCountedNotSilentlyLost() {
        Rig rig = new Rig(windowNeeded());
        rig.settings.config.freezeHoldActions = false;
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.drainInbound();
        int dugs = HauteurSession.GHOST_REVERT_LIMIT + 44;
        for (int x = 0; x < dugs; x++) {
            rig.channel.writeOutbound(dig(x, DIG_Y, 0));
        }
        assertEquals(HauteurSession.GHOST_REVERT_LIMIT, rig.state.ghostRevertCount());
        assertEquals(44, rig.state.sinceReset(HauteurSession.Stat.GHOST_OVERFLOWS));
        // The same block dug again while the freeze lasts is one entry, not an overflow.
        rig.channel.writeOutbound(dig(0, DIG_Y, 0));
        assertEquals(44, rig.state.sinceReset(HauteurSession.Stat.GHOST_OVERFLOWS));
    }

    @Test
    void detachReturnsClientToRealSpaceReplayingChunksBeforeTheSnap() {
        Rig rig = new Rig(windowNeeded());
        rig.channel.writeInbound(chunk(0, 0)); // cached: windowing applies
        assertEquals(1, rig.drainInbound().size());

        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.drainInbound(); // switch replay + snap at the shifted frame
        rig.endFreeze();
        assertEquals(TARGET_OFFSET, rig.state.offset());

        rig.channel.pipeline().remove(rig.handler);

        assertEquals(0, rig.state.offset());
        assertFalse(rig.state.attached());
        List<Object> onDetach = rig.drainInbound();
        assertEquals(2, onDetach.size(), "one chunk replay, then one snap");
        var replayedChunk = (ClientboundLevelChunkWithLightPacket) onDetach.get(0);
        assertEquals(0, replayedChunk.getX());
        assertEquals(0, replayedChunk.getZ());
        var snap = (ClientboundTeleportEntityPacket) onDetach.get(1);
        assertEquals(PLAYER_ID, snap.getId());
        assertEquals(HIGH_REAL_Y, snap.getPosition().getY(), 1e-9, "snap returns to the last real Y at offset 0");
    }

    @Test
    void detachOnClosedChannelSendsNothing() {
        Rig rig = new Rig(windowNeeded());
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.drainInbound();
        rig.endFreeze();

        // Closing deregisters the channel, which removes the handler: handlerRemoved runs on a dead channel.
        rig.channel.close();

        assertFalse(rig.state.attached(), "the handler was detached by the close");
        assertTrue(rig.drainInbound().isEmpty(), "a closed channel has no client to correct");
        assertTrue(rig.diagnostics.errors.isEmpty());
    }

    @Test
    void noSwitchWhenWindowingIsNotNeeded() {
        Rig rig = new Rig(windowNotNeeded());
        ServerboundMovePlayerPosPacket high = rig.move(HIGH_REAL_Y);

        assertSame(high, rig.sendMove(high));
        assertEquals(0, rig.state.offset());
        assertEquals(0, rig.state.total(HauteurSession.Stat.WINDOW_SWITCHES));
        assertTrue(rig.drainInbound().isEmpty());
    }

    @Test
    void noSwitchWhenExtensionIsNotRunning() {
        Rig rig = new Rig(windowNeeded());
        rig.settings.running = false;
        ServerboundMovePlayerPosPacket high = rig.move(HIGH_REAL_Y);

        assertSame(high, rig.sendMove(high));
        assertEquals(0, rig.state.offset());
        assertTrue(rig.drainInbound().isEmpty());
    }

    @Test
    void noSwitchWithoutAPlayerEntity() {
        Rig rig = new Rig(windowNeeded());
        rig.session.hasEntity = false;
        ServerboundMovePlayerPosPacket high = rig.move(HIGH_REAL_Y);

        assertSame(high, rig.sendMove(high));
        assertEquals(0, rig.state.offset(), "no entity, so no snap and no switch");
        assertTrue(rig.drainInbound().isEmpty());
    }

    @Test
    void nonFiniteClientYIsDroppedAndNeverBecomesTheAnchor() {
        Rig rig = new Rig(windowNeeded());

        assertNull(rig.sendMove(rig.move(Double.NaN)), "no real Y can be derived, so nothing is sent");
        assertNull(rig.sendMove(rig.move(Double.POSITIVE_INFINITY)));
        assertEquals(0, rig.state.offset());
        assertEquals(0.0, rig.state.lastSeenRealY(), "the anchor is unchanged");
        assertEquals(0, rig.state.total(HauteurSession.Stat.WINDOW_SWITCHES));
        assertTrue(rig.drainInbound().isEmpty());
    }

    @Test
    void forceWindowAcceptsOnlyPositionsInsideTheDimension() {
        Rig rig = new Rig(windowNeeded());

        rig.handler.forceWindow(Double.NaN);
        rig.handler.forceWindow(Double.POSITIVE_INFINITY);
        rig.handler.forceWindow(400); // above javaMaxY (320)
        assertEquals(0, rig.state.offset(), "invalid targets never move the window or snap the client");
        assertTrue(rig.drainInbound().isEmpty());

        // Positive control: a valid target does move the window, so the rejections above are meaningful.
        rig.handler.forceWindow(HIGH_REAL_Y);
        assertEquals(TARGET_OFFSET, rig.state.offset());
        assertEquals(1, rig.state.total(HauteurSession.Stat.WINDOW_SWITCHES));
    }

    @Test
    void switchWithoutSpawnedClientDoesNotSnap() {
        Rig rig = new Rig(windowNeeded());
        rig.session.spawned = false;

        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();

        assertEquals(TARGET_OFFSET, rig.state.offset(), "the window still switches");
        assertTrue(rig.drainInbound().isEmpty(), "but a not-yet-spawned client is not snapped");
    }

    @Test
    void switchRehomesTrackedEntitiesIntoNewWindow() {
        Rig rig = new Rig(windowNeeded());

        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();

        assertEquals(TARGET_OFFSET, rig.state.offset());
        assertEquals(1, rig.session.rehomeCalls, "a window switch must re-home existing entities once");
        assertEquals(0, rig.session.rehomeFrom);
        assertEquals(TARGET_OFFSET, rig.session.rehomeTo);
    }

    @Test
    void detachRehomesTrackedEntitiesBackToRealSpace() {
        Rig rig = new Rig(windowNeeded());
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();
        int callsAfterSwitch = rig.session.rehomeCalls;

        rig.channel.pipeline().remove(HauteurHandler.HANDLER_NAME);

        assertEquals(0, rig.state.offset());
        assertEquals(callsAfterSwitch + 1, rig.session.rehomeCalls);
        assertEquals(TARGET_OFFSET, rig.session.rehomeFrom);
        assertEquals(0, rig.session.rehomeTo);
    }

    @Test
    void switchBackDownRehomesTrackedEntitiesToLowerWindow() {
        Rig rig = new Rig(windowNeeded());
        rig.sendMove(rig.move(HIGH_REAL_Y));
        rig.endFreeze();
        assertEquals(TARGET_OFFSET, rig.state.offset());

        // Client Y -10 in a frame offset by 64 means real Y 54: below the window, so the policy allows
        // an immediate corrective switch. The centred target for real Y 54 in this [-64,320) dimension
        // is offset -64 (not 0), which keeps the player inside the client window.
        rig.sendMove(rig.move(-10));
        rig.endFreeze();

        assertEquals(-64, rig.state.offset(), "window should switch to the centred target for low real Y");
        assertEquals(2, rig.session.rehomeCalls, "one re-home per switch");
        assertEquals(TARGET_OFFSET, rig.session.rehomeFrom);
        assertEquals(-64, rig.session.rehomeTo);
    }
}

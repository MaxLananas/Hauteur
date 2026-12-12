package io.github.maxlananas.hauteur.pipeline;

import io.github.maxlananas.hauteur.HauteurConfig;
import io.github.maxlananas.hauteur.LogSanitizer;
import io.github.maxlananas.hauteur.session.ChunkCache;
import io.github.maxlananas.hauteur.session.HauteurSession;
import io.github.maxlananas.hauteur.translate.InboundYTransforms;
import io.github.maxlananas.hauteur.translate.OutboundYTransforms;
import io.github.maxlananas.hauteur.translate.WindowedChunks;
import io.github.maxlananas.hauteur.window.SwitchPolicy;
import io.github.maxlananas.hauteur.window.WindowRules;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import org.cloudburstmc.math.vector.Vector3d;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftPacket;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PlayerAction;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PositionElement;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockChangeEntry;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundRespawnPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundEntityPositionSyncPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundTeleportEntityPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEntityDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockUpdatePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundForgetLevelChunkPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSectionBlocksUpdatePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundAcceptTeleportationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundMovePlayerPosPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundMovePlayerPosRotPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPlayerActionPacket;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single translation choke point for one Bedrock player. Installed on Geyser's Java-side pipeline directly
 * after mcprotocollib's {@code codec} handler, so inbound packets arrive decoded in real space and outbound
 * packets are seen right before serialization in client space. All absolute-Y translation for the session
 * happens here, once.
 *
 * <p>Inbound runs on the channel event loop. Outbound {@code write} can run on any thread (Geyser's tick
 * loop included). Every window switch, freeze transition and outbound write that could interact with a
 * freeze runs under {@link #freezeLock}, so a held packet is never overtaken by a later packet on the same
 * stream, and the unfreeze flush is atomic with respect to new writes.</p>
 *
 * <p>Freeze protocol. A switch flips the offset, replays the cached chunks in the new frame, and (for
 * switches not caused by a server teleport) snaps the client. Until the freeze ends, outbound packets are
 * classified by {@link OutboundYTransforms#frozenDisposition}: non-positional packets pass, movement and
 * block actions are held, and anything else is dropped. Held packets are replayed in the frame that
 * {@link FrameResolver} finds plausible, or dropped if no frame is. The anchor is the last known real Y,
 * set by the switch trigger and advanced by each resolved movement. Docs: docs/ARCHITECTURE.md.</p>
 *
 * <p>Failure policy. A transform exception quarantines its packet class for the session. While the
 * offset is non-zero, packets of a quarantined class are dropped (fail closed), because forwarding them
 * untranslated would place them in the wrong frame. At offset zero they pass, which is already the right
 * frame. Nothing throws out of a packet path.</p>
 */
public final class HauteurHandler extends ChannelDuplexHandler {
    public static final String HANDLER_NAME = "hauteur";

    /** Combined cap for the held queue: 400 ms of freeze cannot legitimately produce more. */
    private static final int HELD_QUEUE_LIMIT = 48;

    private final PlayerSession session;
    private final HauteurSession state;
    private final PipelineSettings core;
    private final Diagnostics logger;
    private final HeldQueue held;
    /** Serializes freeze transitions with outbound writes; see the class javadoc. */
    private final Object freezeLock = new Object();
    /**
     * Packet classes whose transform failed; written from the event loop and from the outbound path, which can run
     * on another thread, hence a concurrent set created eagerly.
     */
    private final Set<Class<?>> quarantined = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean loggedTransformError = new AtomicBoolean();
    // Event-loop confined:
    private ChannelHandlerContext ctx;
    /** Packets arriving while Geyser processes a login/respawn on its separate tick executor. */
    private final Deque<Object> pendingWorldPackets = new ArrayDeque<>();
    private boolean worldBarrier;
    private static final int MAX_PENDING_WORLD_PACKETS = 8192;

    public HauteurHandler(PlayerSession session, HauteurSession state, PipelineSettings core,
                        Diagnostics logger, ChannelHandlerContext managerContext) {
        this.session = Objects.requireNonNull(session);
        this.state = Objects.requireNonNull(state);
        this.core = Objects.requireNonNull(core);
        this.logger = Objects.requireNonNull(logger);
        Objects.requireNonNull(managerContext); // fail early if the downstream manager is absent
        // Built here, not in the field initializer: the overflow lambda must capture a fully assigned state.
        this.held = new HeldQueue(HELD_QUEUE_LIMIT, () -> state.count(HauteurSession.Stat.HELD_OVERFLOW));
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        state.setChannel(ctx.channel());
        state.setAttached(true);
        state.setDegraded(false);
        // If the login phase already passed while attach() was still retrying, pick up the dimension
        // bounds now; the position packets that follow drive the rest.
        state.refreshWindow();
        configureChunkBounds();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        state.setAttached(false);
        try {
            returnToRealSpace(ctx);
        } catch (Throwable t) {
            logger.error("[Hauteur] could not return the client to real height while detaching", t);
        }
        state.setChannel(null);
        resetTransition();
        state.resetChunkCache();
        state.clearTeleportFrames();
        releasePendingWorldPackets();
    }

    private void releasePendingWorldPackets() {
        worldBarrier = false;
        Object packet;
        while ((packet = pendingWorldPackets.pollFirst()) != null) {
            ReferenceCountUtil.release(packet);
        }
    }

    /**
     * Detaching while the client is shifted (disable, reload, or removal on a live channel) would leave the
     * client in a frame that no handler translates any more: its next movement would reach the server at the
     * shifted Y. The client gets its real-space view back before the handler goes: cached chunks are replayed
     * at offset 0 and the player is snapped to the last real Y. A closed channel has no client to correct,
     * so nothing is sent.
     */
    private void returnToRealSpace(ChannelHandlerContext ctx) {
        HauteurSession.WindowConfig w = state.window();
        if (w == null || !w.needed()) {
            return;
        }
        synchronized (freezeLock) {
            session.setChunkBounds(w.javaMinY(), w.javaMaxY() - w.javaMinY());
            if (!ctx.channel().isActive()) {
                return;
            }
            double realY = state.lastSeenRealY();
            int previousOffset = state.offset();
            boolean wasShifted = previousOffset != 0;
            held.clearAndComplete(); // released before the snap: their promises complete, the frame is gone
            state.clearGhostReverts();
            state.setFrozen(false);
            state.setOffset(0);
            state.setFrozenFrameOffset(0);
            if (session.hasPlayerEntity()) {
                replayWorld(w, 0, true);
                if (wasShifted) {
                    session.rehomeEntities(previousOffset, 0);
                    if (session.isSpawned() && Double.isFinite(realY)) {
                        injectPlayerSnap(realY, 0);
                    }
                }
            }
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (worldBarrier) {
            if (pendingWorldPackets.size() >= MAX_PENDING_WORLD_PACKETS) {
                ReferenceCountUtil.release(msg);
                releasePendingWorldPackets();
                logger.error("[Hauteur] too many packets while waiting for dimension setup; closing the session", null);
                ctx.close();
            } else {
                pendingWorldPackets.addLast(msg);
            }
            return;
        }
        if (!(msg instanceof MinecraftPacket packet)) {
            ctx.fireChannelRead(msg);
            return;
        }
        try {
            if (quarantined.contains(packet.getClass())) {
                forwardUntranslatedOrDrop(ctx, packet);
                return;
            }
            handleInbound(ctx, packet);
        } catch (Throwable t) {
            quarantine("inbound", packet, t);
            forwardUntranslatedOrDrop(ctx, packet);
        }
    }

    private void handleInbound(ChannelHandlerContext ctx, MinecraftPacket packet) {
        if (packet instanceof ClientboundLoginPacket login) {
            state.setPlayerJavaId(login.getEntityId());
            startNewWorld();
            forwardWorldPacket(ctx, login);
            return;
        }
        if (packet instanceof ClientboundRespawnPacket) {
            // A dimension change replaces the world wholesale; drop cached chunks and re-derive.
            startNewWorld();
            forwardWorldPacket(ctx, packet);
            return;
        }
        if (packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            handleChunk(ctx, chunk);
            return;
        }
        if (packet instanceof ClientboundForgetLevelChunkPacket forget) {
            state.chunkCache().forget(forget.getX(), forget.getZ());
            ctx.fireChannelRead(forget);
            return;
        }
        if (packet instanceof ClientboundBlockUpdatePacket
            || packet instanceof ClientboundSectionBlocksUpdatePacket
            || packet instanceof ClientboundBlockEntityDataPacket) {
            journal(packet);
        }
        if (packet instanceof ClientboundPlayerPositionPacket position) {
            refreshWindowIfDirty();
            inboundAuthoritative(ctx, packet, position.getPosition().getY(),
                position.getRelatives().contains(PositionElement.Y));
            return;
        }
        if (packet instanceof ClientboundTeleportEntityPacket teleport && teleport.getId() == state.playerJavaId()) {
            inboundAuthoritative(ctx, packet, teleport.getPosition().getY(),
                teleport.getRelatives().contains(PositionElement.Y));
            return;
        }
        if (packet instanceof ClientboundEntityPositionSyncPacket sync && sync.getId() == state.playerJavaId()) {
            Vector3d pos = sync.getEndPosition();
            if (pos == null && sync.getSteps() != null && !sync.getSteps().isEmpty()) {
                pos = sync.getSteps().get(sync.getSteps().size() - 1).position();
            }
            if (pos != null) {
                inboundAuthoritative(ctx, packet, pos.getY(), false);
            } else {
                translateInbound(ctx, packet);
            }
            return;
        }
        translateInbound(ctx, packet);
    }

    /**
     * NetworkSession queues login/respawn on Geyser's tick executor. Subsequent channel reads can
     * arrive before that task has updated dimension bounds. Queue them until the setup task and our
     * cache reconfiguration have both completed, preserving their order and frame.
     */
    private void forwardWorldPacket(ChannelHandlerContext ctx, MinecraftPacket packet) {
        worldBarrier = true;
        ctx.fireChannelRead(packet);
        String targetWorld = "";
        if (core.config().logSwitches || packet instanceof ClientboundRespawnPacket || packet instanceof ClientboundLoginPacket) {
            String targetDim = "";
            try {
                if (packet instanceof ClientboundRespawnPacket respawn) {
                    targetDim = String.valueOf(respawn.getCommonPlayerSpawnInfo().getDimension());
                    targetWorld = String.valueOf(respawn.getCommonPlayerSpawnInfo().getWorldName());
                } else if (packet instanceof ClientboundLoginPacket login) {
                    targetDim = String.valueOf(login.getCommonPlayerSpawnInfo().getDimension());
                    targetWorld = String.valueOf(login.getCommonPlayerSpawnInfo().getWorldName());
                }
            } catch (Throwable ignored) {
                // diagnostic only
            }
            if (core.config().logSwitches) {
                logger.info("[Hauteur] dimension barrier set (" + shortName(packet)
                    + (targetDim.isEmpty() ? "" : ", target=" + targetDim)
                    + (targetWorld.isEmpty() ? "" : ", world=" + targetWorld)
                    + ", offset=" + state.offset()
                    + ", sessionDim=" + session.dimensionName()
                    + ", sessionWorld=" + session.worldName() + ")");
            }
        }
        long generation = state.worldGeneration();
        try {
            scheduleWorldBarrierSetup(ctx, packet, generation, 0, targetWorld);
        } catch (Throwable t) {
            logger.error("[Hauteur] could not schedule dimension setup", t);
            releasePendingWorldPackets();
            ctx.close();
        }
    }

    private void scheduleWorldBarrierSetup(ChannelHandlerContext ctx, MinecraftPacket packet, long generation, int attempt, String targetWorld) {
        session.afterWorldPacket(() -> {
            boolean ready = false;
            boolean stale = false;
            try {
                synchronized (freezeLock) {
                    if (!state.attached() || generation != state.worldGeneration()) {
                        stale = true;
                    } else if (state.refreshWindow()) {
                        configureChunkBounds();
                        state.setWindowDirty(false);
                        ready = true;
                    }
                }
            } catch (Throwable t) {
                logger.error("[Hauteur] could not configure the new dimension", t);
            }
            final boolean dimensionReady = ready;
            final boolean dimensionStale = stale;
            if (!dimensionReady && !dimensionStale && attempt < 20) {
                // Dimension bounds may not be visible yet (race with Geyser's respawn handling). Retry briefly.
                try {
                    scheduleWorldBarrierSetup(ctx, packet, generation, attempt + 1, targetWorld);
                    return;
                } catch (Throwable t) {
                    // fall through to release/fail below
                }
            }
            // Confirm once after the first successful read: on cross-dimension respawns Geyser may
            // update the session dimension slightly after the respawn packet is forwarded.
            if (dimensionReady && !dimensionStale && attempt == 0) {
                try {
                    scheduleWorldBarrierSetup(ctx, packet, generation, attempt + 1, targetWorld);
                    return;
                } catch (Throwable t) {
                    // fall through to release with the data we have
                }
            }
            try {
                ctx.executor().execute(() -> {
                    if (!state.attached() || !ctx.channel().isActive()) {
                        releasePendingWorldPackets();
                        return;
                    }
                    if (dimensionStale || generation != state.worldGeneration()) {
                        // A newer world transition owns the barrier and its queue.
                        return;
                    }
                    if (!dimensionReady) {
                        logger.error("[Hauteur] dimension bounds unavailable after login/respawn; closing to avoid corrupting the stream", null);
                        releasePendingWorldPackets();
                        ctx.close();
                        return;
                    }
                    int queued = pendingWorldPackets.size();
                    worldBarrier = false;
                    while (!worldBarrier && !pendingWorldPackets.isEmpty()) {
                        Object queuedPacket = pendingWorldPackets.removeFirst();
                        try {
                            if (core.config().logSwitches && (queuedPacket instanceof ClientboundPlayerPositionPacket
                                    || queuedPacket instanceof ClientboundTeleportEntityPacket
                                    || queuedPacket instanceof ClientboundEntityPositionSyncPacket
                                    || queuedPacket instanceof ClientboundRespawnPacket)) {
                                logger.info("[Hauteur] replaying queued packet: " + shortName(queuedPacket));
                            }
                            channelRead(ctx, queuedPacket);
                        } catch (Throwable t) {
                            logger.error("[Hauteur] replay of queued packet failed after dimension barrier: " + shortName(queuedPacket), t);
                            try {
                                ctx.fireChannelRead(queuedPacket);
                            } catch (Throwable t2) {
                                logger.error("[Hauteur] could not forward queued packet after replay failure: " + shortName(queuedPacket), t2);
                            }
                        }
                    }
                    if (core.config().logSwitches) {
                        HauteurSession.WindowConfig w = state.window();
                        String dim = (w == null) ? "null" : (w.needed()
                            ? ("windowed java=" + w.javaMinY() + ".." + w.javaMaxY() + " client=" + w.clientMinY() + "+" + w.clientHeight())
                            : ("passthrough java=" + w.javaMinY() + ".." + w.javaMaxY() + " client=" + w.clientMinY() + "+" + w.clientHeight()));
                        logger.info("[Hauteur] dimension barrier released (" + shortName(packet) + ", queued=" + queued
                            + ", offset=" + state.offset() + ", " + dim
                            + ", sessionDim=" + session.dimensionName()
                            + ", sessionWorld=" + session.worldName()
                            + (targetWorld.isEmpty() ? "" : ", targetWorld=" + targetWorld) + ")");
                    }
                });
            } catch (Throwable t) {
                logger.error("[Hauteur] could not finish dimension setup", t);
                releasePendingWorldPackets();
                ctx.close();
            }
        });
    }

    private void handleChunk(ChannelHandlerContext ctx, ClientboundLevelChunkWithLightPacket chunk) {
        refreshWindowIfDirty();
        // Cache the ORIGINAL real-space payload whenever windowing applies, so a switch never re-queries the
        // server and never accumulates translation error. Where the real dimension already fits the client
        // window, nothing is cached and the feature stays idle.
        HauteurSession.WindowConfig w = state.window();
        boolean applies = w != null && w.needed();
        if (applies && !state.chunkCache().put(chunk)) {
            state.count(HauteurSession.Stat.CHUNK_UNCACHEABLE);
            if (state.watch()) {
                watch("IN", "LevelChunkWithLight", "larger than the cache budget; not replayable on switch");
            }
        }
        state.countBudgetEvictions();
        int offset = state.offset();
        if (applies) {
            WindowedChunks.Outcome windowed = WindowedChunks.window(chunk, w.chunkParams(offset));
            if (windowed.anomaly()) {
                state.count(HauteurSession.Stat.CHUNK_ANOMALIES);
            } else {
                state.count(HauteurSession.Stat.CHUNK_WINDOWED);
            }
            if (state.watch()) {
                watch("IN", "LevelChunkWithLight", "resliced by " + offset
                    + (windowed.anomaly() ? " (normalized)" : ""));
            }
            ctx.fireChannelRead(windowed.packet());
            return;
        }
        ctx.fireChannelRead(chunk);
    }

    /**
     * Server-authoritative positions (player teleports, position syncs). The packet itself is the
     * client-visible teleport, so no snap is injected: the switch happens first, then the packet is
     * translated in the new frame.
     */
    private void inboundAuthoritative(ChannelHandlerContext ctx, MinecraftPacket packet, double rawY, boolean relativeY) {
        if (core.config().logSwitches && (packet instanceof ClientboundPlayerPositionPacket
                || packet instanceof ClientboundTeleportEntityPacket
                || packet instanceof ClientboundEntityPositionSyncPacket)) {
            HauteurSession.WindowConfig w = state.window();
            String player = session.hasPlayerEntity() ? (session.playerPosition().getX() + "," + session.playerPosition().getY() + "," + session.playerPosition().getZ()) : "na";
            String posDetail = "";
            if (packet instanceof ClientboundPlayerPositionPacket p) {
                posDetail = " pos=" + p.getPosition() + " id=" + p.getId()
                    + " rel=" + p.getRelatives();
            } else if (packet instanceof ClientboundTeleportEntityPacket p) {
                posDetail = " x=" + p.getPosition().getX() + " z=" + p.getPosition().getZ() + " id=" + p.getId()
                    + " rel=" + p.getRelatives();
            } else if (packet instanceof ClientboundEntityPositionSyncPacket p) {
                Vector3d ep = p.getEndPosition();
                if (ep == null && p.getSteps() != null && !p.getSteps().isEmpty()) ep = p.getSteps().get(p.getSteps().size() - 1).position();
                if (ep != null) posDetail = " x=" + ep.getX() + " z=" + ep.getZ();
            }
            logger.info("[Hauteur] pos " + shortName(packet) + " y=" + rawY + " relY=" + relativeY + posDetail
                + " offset=" + state.offset()
                + " window=" + (w == null ? "null" : (w.needed() ? "needed" : "passthrough"))
                + " applies=" + appliesToPlayer()
                + " spawned=" + session.isSpawned()
                + " player=" + player);
        }
        if (appliesToPlayer()) {
            double realY = relativeY ? state.lastSeenRealY() + rawY : rawY;
            // A non-finite Y is never an anchor: it would poison the frame resolver and any later snap.
            if (Double.isFinite(realY)) {
                synchronized (freezeLock) {
                    state.setLastSeenRealY(realY);
                }
                requestSwitch(realY, true);
            }
        }
        translateInbound(ctx, packet);
    }

    private void translateInbound(ChannelHandlerContext ctx, MinecraftPacket packet) {
        int offset = state.offset();
        if (packet instanceof ClientboundPlayerPositionPacket position && appliesToPlayer()) {
            state.rememberTeleportFrame(position.getId(), offset);
        }
        if (offset == 0 || !appliesToPlayer()) {
            ctx.fireChannelRead(packet);
            return;
        }
        try {
            Object translated = InboundYTransforms.apply(packet, offset);
            if (translated != packet) {
                state.count(HauteurSession.Stat.IN_TRANSLATED);
                if (state.watch()) {
                    watch("IN", shortName(packet), "y-" + offset);
                }
            }
            ctx.fireChannelRead(translated);
        } catch (Throwable t) {
            // Never forward an unshifted packet while a window offset is active: that would corrupt
            // the client's coordinate frame. Drop and log instead.
            logger.error("[Hauteur] inbound transform failed for " + shortName(packet) + " (dropped, offset=" + offset + "): " + t, t);
        }
    }

    /** Records block and block-entity changes in the chunk journal, in real coordinates, before translation. */
    private void journal(MinecraftPacket packet) {
        HauteurSession.WindowConfig w = state.window();
        if (w == null || !w.needed()) {
            return;
        }
        ChunkCache.Record worst = ChunkCache.Record.NOT_CACHED;
        if (packet instanceof ClientboundBlockUpdatePacket p) {
            worst = worse(worst, state.chunkCache().recordBlock(p.getEntry()));
        } else if (packet instanceof ClientboundSectionBlocksUpdatePacket p) {
            for (BlockChangeEntry entry : p.getEntries()) {
                worst = worse(worst, state.chunkCache().recordBlock(entry));
            }
        } else if (packet instanceof ClientboundBlockEntityDataPacket p) {
            worst = worse(worst, state.chunkCache().recordBlockEntity(p));
        }
        state.countBudgetEvictions();
        if (worst == ChunkCache.Record.EVICTED_JOURNAL_OVERFLOW) {
            state.count(HauteurSession.Stat.JOURNAL_OVERFLOWS);
            if (state.watch()) {
                watch("IN", shortName(packet), "chunk journal overflow; chunk evicted");
            }
        }
    }

    private static ChunkCache.Record worse(ChunkCache.Record a, ChunkCache.Record b) {
        return b == ChunkCache.Record.EVICTED_JOURNAL_OVERFLOW || a == ChunkCache.Record.EVICTED_JOURNAL_OVERFLOW
            ? ChunkCache.Record.EVICTED_JOURNAL_OVERFLOW
            : b == ChunkCache.Record.RECORDED ? ChunkCache.Record.RECORDED : a;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof MinecraftPacket packet)) {
            ctx.write(msg, promise);
            return;
        }
        try {
            if (quarantined.contains(packet.getClass())) {
                if (passesUntranslated()) {
                    ctx.write(packet, promise);
                } else {
                    dropForFailure(packet, promise);
                }
                return;
            }
            synchronized (freezeLock) {
                if (packet instanceof ServerboundAcceptTeleportationPacket ack && appliesToPlayer()) {
                    Integer frame = state.takeTeleportFrame(ack.getId());
                    int originalOffset = frame != null ? frame : state.offset();
                    ctx.write(ack.withY(ack.getY() + originalOffset), promise);
                } else if (state.frozen()) {
                    writeFrozen(ctx, packet, promise);
                } else {
                    writeLive(ctx, packet, promise);
                }
            }
        } catch (Throwable t) {
            quarantine("outbound", packet, t);
            if (passesUntranslated()) {
                ctx.write(packet, promise);
            } else {
                dropForFailure(packet, promise);
            }
        }
    }

    private void writeLive(ChannelHandlerContext ctx, MinecraftPacket packet, ChannelPromise promise) {
        // Movement is the hottest outbound type (20-30/s per player); it is handled inline so the switch
        // evaluation reuses the exact sum that is translated.
        if (packet instanceof ServerboundMovePlayerPosPacket pos) {
            writeMovement(ctx, pos.getY(), promise, pos, false);
            return;
        }
        if (packet instanceof ServerboundMovePlayerPosRotPacket posRot) {
            writeMovement(ctx, posRot.getY(), promise, posRot, true);
            return;
        }
        int offset = state.offset();
        if (offset != 0 && appliesToPlayer()) {
            Object translated = OutboundYTransforms.apply(packet, offset, core.commandConfig());
            if (translated != packet) {
                state.count(HauteurSession.Stat.OUT_TRANSLATED);
                if (state.watch()) {
                    watch("OUT", shortName(packet), "y+" + offset);
                }
            }
            ctx.write(translated, promise);
            return;
        }
        ctx.write(packet, promise);
    }

    /** Translates a movement packet and evaluates a switch from its real Y. */
    private void writeMovement(ChannelHandlerContext ctx, double clientY, ChannelPromise promise,
                               MinecraftPacket packet, boolean withRotation) {
        if (!appliesToPlayer()) {
            ctx.write(packet, promise);
            return;
        }
        if (!Double.isFinite(clientY)) {
            // No real Y can be derived, so the packet cannot be placed in a frame. Drop it and keep the anchor.
            dropForFailure(packet, promise);
            return;
        }
        int offset = state.offset();
        double realY = clientY + offset;
        state.setLastSeenRealY(realY);
        // May switch inline. The packet is still written: its real Y was computed in the frame it was
        // sent in, so it is correct whether or not the switch happened.
        requestSwitch(realY, false);
        if (offset == 0) {
            ctx.write(packet, promise);
            return;
        }
        Object translated = withRotation
            ? ((ServerboundMovePlayerPosRotPacket) packet).withY(realY)
            : ((ServerboundMovePlayerPosPacket) packet).withY(realY);
        state.count(HauteurSession.Stat.OUT_TRANSLATED);
        if (state.watch()) {
            watch("OUT", withRotation ? "MovePlayerPosRot" : "MovePlayerPos", "y+" + offset);
        }
        ctx.write(translated, promise);
    }

    /**
     * While a switch is in flight, the client may still be in the previous frame, so the packet's frame is
     * unknown. Each class of packet is handled as {@link OutboundYTransforms#frozenDisposition} says.
     */
    private void writeFrozen(ChannelHandlerContext ctx, MinecraftPacket packet, ChannelPromise promise) {
        HauteurConfig config = core.config();
        switch (OutboundYTransforms.frozenDisposition(packet)) {
            case TRANSMIT -> ctx.write(packet, promise);
            case HOLD_MOVEMENT -> holdOrDrop(packet, promise, false, config.freezeHoldMovement);
            case HOLD_BLOCK_ACTION -> holdOrDrop(packet, promise, true, config.freezeHoldActions);
            case DROP -> dropFrozen(packet, promise);
        }
    }

    private void holdOrDrop(MinecraftPacket packet, ChannelPromise promise, boolean blockAction, boolean enabled) {
        if (enabled && held.offer(new HeldQueue.Entry(packet, promise, blockAction))) {
            state.count(HauteurSession.Stat.ACTIONS_HELD);
            if (state.watch()) {
                watch("OUT", shortName(packet), "held across switch");
            }
            return;
        }
        dropFrozen(packet, promise);
    }

    private void dropFrozen(MinecraftPacket packet, ChannelPromise promise) {
        state.count(HauteurSession.Stat.DROPPED_WHILE_FROZEN);
        recordGhost(packet);
        if (state.watch()) {
            watch("OUT", shortName(packet), "dropped across switch");
        }
        promise.trySuccess();
    }

    private void dropForFailure(MinecraftPacket packet, ChannelPromise promise) {
        state.count(HauteurSession.Stat.TRANSFORM_FAILURES);
        if (state.watch()) {
            watch("OUT", shortName(packet), "dropped: transform failure (fail closed)");
        }
        promise.trySuccess();
    }

    /**
     * A dropped destroy would leave the client showing a block the server still has. The position is kept
     * in the client's raw coordinates; both possible frames are re-checked when the freeze ends.
     */
    private void recordGhost(MinecraftPacket packet) {
        if (!(packet instanceof ServerboundPlayerActionPacket action)
            || (action.getAction() != PlayerAction.START_DIGGING
                && action.getAction() != PlayerAction.CANCEL_DIGGING
                && action.getAction() != PlayerAction.FINISH_DIGGING)) {
            return;
        }
        switch (state.recordGhostRevert(action.getPosition())) {
            case RECORDED, DUPLICATE -> { } // a block dug twice in one freeze needs one re-check
            case FULL -> {
                state.count(HauteurSession.Stat.GHOST_OVERFLOWS);
                if (state.watch()) {
                    watch("OUT", shortName(packet), "dropped destroy not re-checked: revert list full");
                }
            }
        }
    }

    /**
     * Requests a switch if the real Y at {@code realY} calls for one. Runs on any thread. The switch itself
     * runs once, on the channel event loop, under the freeze lock.
     *
     * @param authoritative true when {@code realY} comes from a server teleport; the cooldown is bypassed,
     *                      because the client is already at that position
     */
    private void requestSwitch(double realY, boolean authoritative) {
        if (!core.running() || !Double.isFinite(realY)) {
            return;
        }
        HauteurSession.WindowConfig w = state.window();
        if (w == null || !w.needed() || state.frozen()) {
            return;
        }
        HauteurConfig config = core.config();
        // If the wrapper was lost while a non-zero offset is active, bypass the normal "switch needed?"
        // policy: performSwitch will force a recovery to offset 0 (safe real-space fallback).
        boolean wrapperLostWhileWindowed = !core.worldManagerShifted() && state.offset() != 0;
        if (!wrapperLostWhileWindowed && !SwitchPolicy.shouldRequest(realY, state.offset(), w.clientMinY(), w.clientHeight(),
            config.switchMarginBlocks, w.minOffset(), w.maxOffset(), authoritative, System.currentTimeMillis(),
            state.lastSwitchAtMs(), state.switchBackoff(), config.switchCooldownMs)) {
            return;
        }
        ChannelHandlerContext self = ctx;
        if (self == null) {
            return;
        }
        long generation = state.worldGeneration();
        if (self.channel().eventLoop().inEventLoop()) {
            performSwitch(realY, !authoritative, generation, false);
            return;
        }
        if (!state.switchQueued().compareAndSet(false, true)) {
            return;
        }
        try {
            // Deferred: by the time this runs, the position and cooldown may be stale. Re-read the newest position
            // and go through the policy again, instead of switching on the value captured at request time.
            self.channel().eventLoop().execute(() -> {
                state.switchQueued().set(false);
                if (generation == state.worldGeneration()) {
                    requestSwitch(state.lastSeenRealY(), authoritative);
                }
            });
        } catch (Throwable t) {
            state.switchQueued().set(false); // channel closing; never leave the latch stuck
        }
    }

    /**
     * Runs on the channel event loop, under the freeze lock: flips the offset, replays the cached chunks
     * (journal included) in the new frame, optionally snaps the client, and schedules the unfreeze.
     *
     * @param realY      the player's real Y that triggered the switch
     * @param injectSnap whether to snap the client; false when the triggering packet is itself the teleport
     * @param generation world generation the request was made in; a stale request is ignored
     */
    private void performSwitch(double realY, boolean injectSnap, long generation, boolean manual) {
        synchronized (freezeLock) {
            state.switchQueued().set(false);
            HauteurSession.WindowConfig w = state.window();
            ChannelHandlerContext self = ctx;
            if (self == null || !self.channel().isActive() || !core.running() || w == null || !w.needed()
                || state.frozen() || generation != state.worldGeneration() || !session.hasPlayerEntity()) {
                return;
            }
            HauteurConfig config = core.config();
            int target = WindowRules.targetOffset(realY, w.clientMinY(), w.clientHeight(), w.minOffset(), w.maxOffset());
            int previous = state.offset();
            boolean recoveryToRealSpace = false;
            if (!core.worldManagerShifted()) {
                if (previous != 0) {
                    // Wrapper lost while a non-zero offset is active: force recovery to real space.
                    // Staying at a non-zero offset without the wrapper means Geyser-side direct world reads
                    // (collision/movement corrections) use unshifted coordinates while packets are windowed.
                    if (!state.degraded()) {
                        state.setDegraded(true);
                        logger.error("[Hauteur] world-manager wrapper not active while offset is non-zero; "
                            + "forcing recovery to offset 0 to avoid dangerous desync (run /hauteur doctor)", null);
                    }
                    target = 0;
                    recoveryToRealSpace = true;
                } else if (target != 0) {
                    // Fail closed: do not enter windowed mode without the wrapper.
                    if (!state.degraded()) {
                        state.setDegraded(true);
                        logger.error("[Hauteur] refusing non-zero window offset because the world-manager wrapper is not installed; "
                            + "staying at real-space offset 0 to avoid dangerous windowing (run /hauteur doctor)", null);
                    }
                    return;
                }
            }
            if (target == previous) {
                return;
            }
            long now = System.currentTimeMillis();
            // A manual re-home (/hauteur window) is not an automatic switch, but it still must not be a way to
            // replay the whole cache on every command: each switch resends every cached chunk to the client.
            // Recovery to real space after wrapper loss bypasses the manual cooldown (safety takes precedence).
            if (!recoveryToRealSpace && manual && !SwitchPolicy.manualAllowed(now, state.lastSwitchAtMs(), state.switchBackoff(), config.switchCooldownMs)) {
                return;
            }
            state.setSwitchBackoff(SwitchPolicy.nextBackoff(now, state.lastSwitchAtMs(), state.switchBackoff(),
                config.switchCooldownMs));

            long epoch = state.nextFreezeEpoch();
            state.setFrozen(true);
            state.setFrozenFrameOffset(previous);
            state.setOffset(target);
            state.setLastSeenRealY(realY);
            state.setSwitchStartNanos(System.nanoTime());
            state.setLastSwitchAtMs(now);
            held.clearAndComplete();
            state.clearGhostReverts();
            state.count(HauteurSession.Stat.WINDOW_SWITCHES);

            replayWorld(w, target);
            if (injectSnap && session.isSpawned()) {
                injectPlayerSnap(realY, target);
            }
            try {
                session.rehomeEntities(previous, target);
            } catch (Throwable t) {
                // Entity re-homing is best-effort: a single bad entity must not abort the switch.
                logger.error("[Hauteur] could not re-home tracked entities after window switch", t);
            }
            if (config.logSwitches) {
                logger.info("[Hauteur] " + LogSanitizer.playerName(session.bedrockUsername()) + ": height window "
                    + previous + " -> " + target + " (player real Y " + (int) realY + ")");
            }
            if (config.announceSwitches) {
                announceSwitch(previous, target);
            }
            scheduleUnfreeze(self, epoch, config.freezeMs);
        }
    }

    /** Operator-initiated exact-window move ({@code /hauteur window <realY>}); same machinery, given target. */
    public void forceWindow(double realY) {
        ChannelHandlerContext self = ctx;
        HauteurSession.WindowConfig w = state.window();
        // The command validates its input too; this keeps the handler safe for any other caller.
        if (self == null || w == null || !Double.isFinite(realY) || realY < w.javaMinY() || realY >= w.javaMaxY()) {
            return;
        }
        long generation = state.worldGeneration();
        if (self.channel().eventLoop().inEventLoop()) {
            performSwitch(realY, true, generation, true);
        } else {
            self.channel().eventLoop().execute(() -> performSwitch(realY, true, generation, true));
        }
    }

    private void scheduleUnfreeze(ChannelHandlerContext self, long epoch, long freezeMs) {
        try {
            self.channel().eventLoop().schedule(() -> unfreeze(epoch), freezeMs, TimeUnit.MILLISECONDS);
        } catch (Throwable schedulingFailed) {
            // Executor shutting down: unwind the freeze inline so the player is never stranded.
            unfreeze(epoch);
        }
    }

    private void unfreeze(long epoch) {
        synchronized (freezeLock) {
            if (!state.frozen() || epoch != state.freezeEpoch()) {
                return;
            }
            state.setLastFreezeNanos(System.nanoTime() - state.switchStartNanos());
            state.add(HauteurSession.Stat.FREEZE_NANOS, state.lastFreezeNanos());
            state.count(HauteurSession.Stat.FREEZE_COUNT);
            ChannelHandlerContext self = ctx;
            try {
                if (self == null || !self.channel().isActive()) {
                    held.clearAndComplete();
                    state.clearGhostReverts();
                } else {
                    flushHeld();
                    revertDestroyedGhosts();
                }
            } catch (Throwable t) {
                logger.error("[Hauteur] unfreeze failed; held packets were dropped", t);
                held.clearAndComplete();
                state.clearGhostReverts();
            } finally {
                state.setFrozen(false);
            }
        }
        // A teleport or switch request that arrived during the freeze was deferred; evaluate it now.
        if (appliesToPlayer()) {
            requestSwitch(state.lastSeenRealY(), false);
        }
    }

    /**
     * Replays held packets in the order they were sent. Each movement and block action is placed in the
     * frame that {@link FrameResolver} finds plausible relative to the anchor, which advances as movements
     * resolve. Anything without a unique plausible frame is dropped, never guessed.
     */
    private void flushHeld() {
        ChannelHandlerContext self = ctx;
        int previous = state.frozenFrameOffset();
        int current = state.offset();
        double anchor = state.lastSeenRealY();
        double bound = FrameResolver.travelBound(System.nanoTime() - state.switchStartNanos());
        HeldQueue.Entry entry;
        while ((entry = held.poll()) != null) {
            Object raw = entry.packet();
            if (!self.channel().isActive()) {
                entry.promise().trySuccess();
                continue;
            }
            try {
                Object out;
                if (entry.blockAction()) {
                    Vector3i pos = OutboundYTransforms.blockPosition(raw);
                    FrameResolver.Frame frame = pos == null
                        ? FrameResolver.Frame.NONE
                        : FrameResolver.blockAction(anchor, pos.getY(), previous, current);
                    if (frame == FrameResolver.Frame.NONE) {
                        dropFrozen((MinecraftPacket) raw, entry.promise());
                        continue;
                    }
                    out = OutboundYTransforms.apply(raw, frame == FrameResolver.Frame.PREVIOUS ? previous : current,
                        core.commandConfig());
                } else {
                    double clientY = OutboundYTransforms.movementY(raw);
                    FrameResolver.Frame frame = Double.isNaN(clientY)
                        ? FrameResolver.Frame.NONE
                        : FrameResolver.movement(anchor, clientY, previous, current, bound);
                    if (frame == FrameResolver.Frame.NONE) {
                        dropFrozen((MinecraftPacket) raw, entry.promise());
                        continue;
                    }
                    int off = frame == FrameResolver.Frame.PREVIOUS ? previous : current;
                    out = OutboundYTransforms.apply(raw, off, core.commandConfig());
                    anchor = clientY + off;
                }
                self.write(out, entry.promise()); // below this handler: no re-transform
            } catch (Throwable t) {
                quarantine("replay", (MinecraftPacket) raw, t);
                dropFrozen((MinecraftPacket) raw, entry.promise());
            }
        }
        state.setLastSeenRealY(anchor);
        // Released packets are only buffered by write(). Without a flush they would stay in Netty's outbound
        // buffer until the next packet from Geyser, possibly never if the player stops moving.
        if (self.channel().isActive()) {
            self.flush();
        }
    }

    /**
     * Re-sends the authoritative state of blocks whose destroy was dropped. Each candidate frame is checked:
     * the position is re-read through the (shifted) world manager at the current client frame, and only
     * positions inside the visible window are sent.
     */
    private void revertDestroyedGhosts() {
        List<Vector3i> pending = state.takeGhostReverts();
        if (pending.isEmpty()) {
            return;
        }
        HauteurSession.WindowConfig w = state.window();
        int previous = state.frozenFrameOffset();
        int current = state.offset();
        for (Vector3i raw : pending) {
            if (w == null) {
                break;
            }
            for (int frame : new int[] {previous, current}) {
                int clientY = raw.getY() + frame - current;
                if (!w.clientYVisible(clientY)) {
                    continue;
                }
                int blockId;
                try {
                    // clientY is a client-frame Y. The shifted world manager resolves it to the block that is really there.
                    blockId = session.blockAt(raw.getX(), clientY, raw.getZ());
                } catch (Throwable t) {
                    // Not fatal for the other positions, but the client keeps a stale block here: report it.
                    logger.error("[Hauteur] could not re-read a block to revert a dropped destroy at "
                        + raw.getX() + "," + raw.getY() + "," + raw.getZ(), t);
                    continue;
                }
                ctx.fireChannelRead(new ClientboundBlockUpdatePacket(
                    new BlockChangeEntry(Vector3i.from(raw.getX(), clientY, raw.getZ()), blockId)));
            }
        }
    }

    /**
     * Replays every cached chunk in the new frame, nearest first, each followed by the block and
     * block-entity changes journaled since it arrived, so that edits made before the switch survive it.
     */
    private void replayWorld(HauteurSession.WindowConfig w, int target) {
        replayWorld(w, target, false);
    }

    private void replayWorld(HauteurSession.WindowConfig w, int target, boolean restoreJavaBounds) {
        Vector3f p = session.playerPosition();
        // Floor, not truncation: for x in (-1, 0) the truncated block coordinate would sort chunk 0 before chunk -1.
        int blockX = (int) Math.floor(p.getX());
        int blockZ = (int) Math.floor(p.getZ());
        for (ChunkCache.Entry entry : state.chunkCache().nearestFirst(blockX, blockZ)) {
            try {
                WindowedChunks.Outcome windowed = WindowedChunks.window(entry.packet(), restoreJavaBounds
                    ? WindowedChunks.Params.of(target, w.javaMinY(), w.javaMaxY() - w.javaMinY())
                    : w.chunkParams(target));
                if (windowed.anomaly()) {
                    state.count(HauteurSession.Stat.CHUNK_ANOMALIES);
                } else {
                    state.count(HauteurSession.Stat.CHUNK_REPLAYS);
                }
                ctx.fireChannelRead(windowed.packet());
                for (BlockChangeEntry change : entry.blockChanges()) {
                    Vector3i pos = change.getPosition();
                    int clientY = pos.getY() - target;
                    if (w.clientYVisible(clientY)) {
                        ctx.fireChannelRead(new ClientboundBlockUpdatePacket(
                            new BlockChangeEntry(Vector3i.from(pos.getX(), clientY, pos.getZ()), change.getBlock())));
                    }
                }
                for (ClientboundBlockEntityDataPacket update : entry.blockEntityChanges()) {
                    Vector3i pos = update.getPosition();
                    int clientY = pos.getY() - target;
                    if (w.clientYVisible(clientY)) {
                        ctx.fireChannelRead(update.withPosition(Vector3i.from(pos.getX(), clientY, pos.getZ())));
                    }
                }
            } catch (Throwable t) {
                // One chunk failing to replay must not abort the switch for the others.
                state.count(HauteurSession.Stat.CHUNK_ANOMALIES);
                logger.error("[Hauteur] chunk replay failed for chunk " + entry.packet().getX() + ","
                    + entry.packet().getZ(), t);
            }
        }
    }

    private void injectPlayerSnap(double realY, int newOffset) {
        Vector3f p = session.playerPosition();
        // X/Z are never windowed; only Y moves. clientY = realY - offset.
        double clientY = realY - newOffset;
        Vector3d targetPos = Vector3d.from(p.getX(), clientY, p.getZ());
        // ClientboundTeleportEntityPacket for the player id is what Geyser maps to a TELEPORT MovePlayer for the
        // Bedrock client. It is not a server teleport, so it carries no teleport id and nothing is acknowledged.
        ctx.fireChannelRead(new ClientboundTeleportEntityPacket(
            state.playerJavaId(), targetPos, Vector3d.ZERO, session.playerYaw(), session.playerPitch(), List.of(), true));
        if (state.watch()) {
            watch("IN", "SnapTeleport", "clientY=" + (int) clientY);
        }
    }

    private void refreshWindowIfDirty() {
        if (state.windowDirty() && state.refreshWindow()) {
            state.setWindowDirty(false);
            configureChunkBounds();
        }
    }

    private void configureChunkBounds() {
        HauteurSession.WindowConfig w = state.window();
        if (w == null) {
            return;
        }
        if (w.needed()) {
            session.setChunkBounds(w.clientMinY(), w.clientHeight());
        } else {
            // Restore real bounds after leaving a windowed dimension (passthrough).
            session.setChunkBounds(w.javaMinY(), w.javaMaxY() - w.javaMinY());
        }
    }

    /**
     * New world (login or respawn): the old frame, cached chunks and held packets belong to a world that no
     * longer exists. The offset returns to real space; the next position packet selects a window again.
     */
    private void startNewWorld() {
        state.resetChunkCache();
        state.nextWorldGeneration();
        state.clearWindow();
        // Keep teleport frames: a delayed ack for a pre-respawn teleport may still arrive and must
        // be translated with the frame that produced it, not the post-respawn offset (which is 0).
        // The frame map is bounded and entries are removed on acknowledgement.
        state.setWindowDirty(true);
        resetTransition();
    }

    private void resetTransition() {
        synchronized (freezeLock) {
            state.setFrozen(false);
            state.nextFreezeEpoch();
            state.setOffset(0);
            state.setFrozenFrameOffset(0);
            state.setLastSeenRealY(0);
            state.switchQueued().set(false);
            held.clearAndComplete(); // never leave Geyser's write futures hanging
            state.clearGhostReverts();
        }
    }

    private boolean appliesToPlayer() {
        HauteurSession.WindowConfig w = state.window();
        return w != null && w.needed();
    }

    /** Whether a packet may pass untranslated: true only when the client is in real space already. */
    private boolean passesUntranslated() {
        return state.offset() == 0 || !appliesToPlayer();
    }

    private void forwardUntranslatedOrDrop(ChannelHandlerContext ctx, MinecraftPacket packet) {
        if (passesUntranslated()) {
            ctx.fireChannelRead(packet);
        } else {
            state.count(HauteurSession.Stat.TRANSFORM_FAILURES);
        }
    }

    private void announceSwitch(int from, int to) {
        try {
            session.sendMessage("§b[Hauteur] §7fenêtre de hauteur recalée: "
                + (to - from > 0 ? "↑" : "↓") + " " + Math.abs(to - from) + " blocs (automatique)");
        } catch (Throwable ignored) {
            // cosmetics never affect the packet path
        }
    }

    private void quarantine(String direction, MinecraftPacket packet, Throwable t) {
        // The first failure per class is remembered so a deterministic protocol breakage costs one exception per
        // session per type, not one per packet. The record lives on this session, so a reconnect starts clean.
        if (quarantined.add(packet.getClass())) {
            state.recordQuarantine(packet.getClass().getSimpleName(), direction + ": " + t);
            if (loggedTransformError.compareAndSet(false, true)) {
                logger.error("[Hauteur] " + direction + " transform failed for "
                    + packet.getClass().getSimpleName() + "; packets of this type are dropped while the"
                    + " height window is active (fail closed)", t);
            }
        }
    }

    private void watch(String dir, String what, String note) {
        if (state.watch()) {
            try {
                state.pushWatchLine(dir + " " + what + " " + note + " (offset " + state.offset() + ")");
            } catch (Throwable ignored) {
                // diagnostics never affect the packet path
            }
        }
    }

    /** Short packet name for the watch log: {@code ClientboundLevelChunkWithLightPacket} becomes {@code LevelChunkWithLight}. */
    private static String shortName(Object packet) {
        String n = packet.getClass().getSimpleName();
        if (n.endsWith("Packet")) {
            n = n.substring(0, n.length() - "Packet".length());
        }
        return n.replaceFirst("^(Clientbound|Serverbound)", "");
    }
}

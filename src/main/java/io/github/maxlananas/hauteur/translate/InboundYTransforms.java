package io.github.maxlananas.hauteur.translate;

import org.cloudburstmc.math.vector.Vector3d;
import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.protocol.data.game.entity.MinecartStep;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PositionElement;
import org.geysermc.mcprotocollib.protocol.data.game.entity.metadata.GlobalPos;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockChangeEntry;
import org.geysermc.mcprotocollib.protocol.data.game.level.waypoint.TrackedWaypoint;
import org.geysermc.mcprotocollib.protocol.data.game.level.waypoint.Vec3iWaypointData;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundAddEntityPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundDamageEventPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundEntityPositionSyncPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundMoveMinecartPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundMoveVehiclePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerLookAtPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.ClientboundTeleportEntityPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockDestructionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEntityDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEventPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockUpdatePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundExplodePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelEventPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelParticlesPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundOpenSignEditorPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSectionBlocksUpdatePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSetDefaultSpawnPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSoundPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundTrackedWaypointPacket;

import java.util.ArrayList;
import java.util.List;

/**
 * Server-to-client transforms: absolute-Y quantities move down by the active offset. Everything that
 * is relative (deltaMovement, motion, velocity, particle offsets, cursors) is deliberately NOT touched -
 * shifting relative quantities is a genuine desync bug class, see docs/ARCHITECTURE.md.
 *
 * <p>Every transform is {@code originalPacket.withX(newValue)} on mcprotocollib's immutable packets, so
 * untouched packets are forwarded by reference at zero cost.</p>
 */
public final class InboundYTransforms {
    private InboundYTransforms() {
    }

    /**
     * Single-pass transform: callers pass every packet and compare the result by reference
     * ({@code != packet} means "was translated"). Unhandled types fall out of the chain untouched -
     * a separate predicate pass over the same instanceof chain would double the type checks on
     * every packet for no other benefit.
     *
     * @return the transformed packet, or {@code packet} itself when nothing changed
     */
    public static Object apply(Object packet, int offset) {
        if (offset == 0) {
            return packet;
        }
        if (packet instanceof ClientboundTrackedWaypointPacket p
            && p.getWaypoint().data() instanceof Vec3iWaypointData position) {
            TrackedWaypoint waypoint = p.getWaypoint();
            return p.withWaypoint(new TrackedWaypoint(waypoint.uuid(), waypoint.id(), waypoint.icon(),
                waypoint.type(), new Vec3iWaypointData(shift(position.vector(), offset))));
        }
        if (packet instanceof ClientboundBlockUpdatePacket p) {
            return p.withEntry(shiftEntry(p.getEntry(), offset));
        }
        if (packet instanceof ClientboundSectionBlocksUpdatePacket p) {
            BlockChangeEntry[] in = p.getEntries();
            BlockChangeEntry[] out = new BlockChangeEntry[in.length];
            for (int i = 0; i < in.length; i++) {
                out[i] = shiftEntry(in[i], offset);
            }
            return p.withChunkY(p.getChunkY() - (offset >> 4)).withEntries(out);
        }
        if (packet instanceof ClientboundAddEntityPacket p) {
            return p.withY(p.getY() - offset);
        }
        if (packet instanceof ClientboundMoveVehiclePacket p) {
            Vector3d pos = p.getPosition();
            return p.withPosition(Vector3d.from(pos.getX(), pos.getY() - offset, pos.getZ()));
        }
        if (packet instanceof ClientboundMoveMinecartPacket p) {
            return p.withLerpSteps(shiftSteps(p.getLerpSteps(), offset));
        }
        if (packet instanceof ClientboundTeleportEntityPacket p) {
            return p.withPosition(shiftAbsoluteY(p.getPosition(), p.getRelatives(), offset));
        }
        if (packet instanceof ClientboundPlayerPositionPacket p) {
            return p.withPosition(shiftAbsoluteY(p.getPosition(), p.getRelatives(), offset));
        }
        if (packet instanceof ClientboundPlayerLookAtPacket p) {
            // The look target is always absolute; the entity origin variants do not change this.
            return p.withY(p.getY() - offset);
        }
        if (packet instanceof ClientboundOpenSignEditorPacket p) {
            return p.withPosition(shift(p.getPosition(), offset));
        }
        if (packet instanceof ClientboundEntityPositionSyncPacket p) {
            if (p.getEndPosition() != null) {
                Vector3d pos = p.getEndPosition();
                return p.withEndPosition(Vector3d.from(pos.getX(), pos.getY() - offset, pos.getZ()));
            }
            if (p.getSteps() != null) {
                var steps = new ArrayList<ClientboundEntityPositionSyncPacket.PositionStep>(p.getSteps().size());
                for (var step : p.getSteps()) {
                    Vector3d pos = step.position();
                    steps.add(new ClientboundEntityPositionSyncPacket.PositionStep(
                        Vector3d.from(pos.getX(), pos.getY() - offset, pos.getZ()), step.tickOffset()));
                }
                return p.withSteps(steps);
            }
            return packet;
        }
        if (packet instanceof ClientboundBlockEventPacket p) {
            return p.withPosition(shift(p.getPosition(), offset));
        }
        if (packet instanceof ClientboundBlockDestructionPacket p) {
            return p.withPosition(shift(p.getPosition(), offset));
        }
        if (packet instanceof ClientboundBlockEntityDataPacket p) {
            return p.withPosition(shift(p.getPosition(), offset));
        }
        if (packet instanceof ClientboundLevelEventPacket p) {
            return p.withPosition(shift(p.getPosition(), offset));
        }
        if (packet instanceof ClientboundLevelParticlesPacket p) {
            return p.withY(p.getY() - offset);
        }
        if (packet instanceof ClientboundSoundPacket p) {
            return p.withY(p.getY() - offset);
        }
        if (packet instanceof ClientboundExplodePacket p) {
            Vector3d c = p.getCenter();
            // playerKnockback is a velocity delta: relative, never shifted.
            return p.withCenter(Vector3d.from(c.getX(), c.getY() - offset, c.getZ()));
        }
        if (packet instanceof ClientboundSetDefaultSpawnPositionPacket p) {
            GlobalPos gp = p.getGlobalPos();
            if (gp == null) {
                return packet;
            }
            logGlobalPosAbiOnce(gp);
            Vector3i pos = globalPosPosition(gp);
            net.kyori.adventure.key.Key dimension = globalPosDimension(gp);
            if (pos == null || dimension == null) {
                return packet;
            }
            GlobalPos rebuilt = makeGlobalPos(gp, dimension, shift(pos, offset));
            logGlobalPosRebuildOnce(gp, rebuilt);
            return p.withGlobalPos(rebuilt);
        }
        if (packet instanceof ClientboundDamageEventPacket p) {
            // The source position is absolute (the place the hit came from). Absent when the source has none.
            Vector3d src = p.getSourcePosition();
            if (src == null) {
                return packet;
            }
            return new ClientboundDamageEventPacket(p.getEntityId(), p.getSourceTypeId(), p.getSourceCauseId(),
                p.getSourceDirectId(), Vector3d.from(src.getX(), src.getY() - offset, src.getZ()));
        }
        return packet;
    }

    private static List<MinecartStep> shiftSteps(List<MinecartStep> steps, int offset) {
        List<MinecartStep> out = new ArrayList<>(steps.size());
        for (MinecartStep s : steps) {
            Vector3d pos = s.position();
            out.add(new MinecartStep(Vector3d.from(pos.getX(), pos.getY() - offset, pos.getZ()),
                s.movement(), s.yRot(), s.xRot(), s.weight()));
        }
        return out;
    }

    /**
     * A teleport's Y is absolute unless the packet flags Y as relative, in which case it is a delta from the
     * entity's current position. Deltas are relative quantities and are never shifted.
     */
    private static Vector3d shiftAbsoluteY(Vector3d pos, List<PositionElement> relatives, int offset) {
        if (relatives.contains(PositionElement.Y)) {
            return pos;
        }
        return Vector3d.from(pos.getX(), pos.getY() - offset, pos.getZ());
    }

    private static Vector3i shift(Vector3i v, int offset) {
        return Vector3i.from(v.getX(), v.getY() - offset, v.getZ());
    }

    private static BlockChangeEntry shiftEntry(BlockChangeEntry entry, int offset) {
        return new BlockChangeEntry(shift(entry.getPosition(), offset), entry.getBlock());
    }

    static Vector3i globalPosPosition(Object gp) {
        try {
            Object v = gp.getClass().getMethod("getPosition").invoke(gp);
            return (Vector3i) v;
        } catch (NoSuchMethodException ignored) {
            // record-style accessor
        } catch (Throwable t) {
            throw new RuntimeException("Cannot read GlobalPos.position (incompatible MCProtocolLib on runtime)", t);
        }
        try {
            return (Vector3i) gp.getClass().getMethod("position").invoke(gp);
        } catch (Throwable t) {
            throw new RuntimeException("Cannot read GlobalPos.position (incompatible MCProtocolLib on runtime)", t);
        }
    }

    static Object globalPosDimensionRaw(Object gp) {
        try {
            return gp.getClass().getMethod("getDimension").invoke(gp);
        } catch (NoSuchMethodException ignored) {
            try {
                return gp.getClass().getMethod("dimension").invoke(gp);
            } catch (Throwable t) {
                throw new RuntimeException("Cannot read GlobalPos.dimension (incompatible MCProtocolLib on runtime)", t);
            }
        } catch (Throwable t) {
            throw new RuntimeException("Cannot read GlobalPos.dimension (incompatible MCProtocolLib on runtime)", t);
        }
    }

    static net.kyori.adventure.key.Key globalPosDimension(Object gp) {
        Object raw = globalPosDimensionRaw(gp);
        if (raw == null) {
            return null;
        }
        if (raw instanceof net.kyori.adventure.key.Key key) {
            return key;
        }
        if (raw instanceof String s) {
            return net.kyori.adventure.key.Key.key(s);
        }
        // Some builds may expose a ResourceLocation/Key-like object; toString() is the last safe fallback.
        try {
            return net.kyori.adventure.key.Key.key(raw.toString());
        } catch (Throwable t) {
            throw new RuntimeException("Cannot convert GlobalPos.dimension value of type " + raw.getClass().getName(), t);
        }
    }

    private static final Object COERCE_FAIL = new Object();

    private static volatile boolean globalPosAbiLogged;
    private static volatile boolean globalPosRebuildLogged;

    static void logGlobalPosAbiOnce(Object gp) {
        if (globalPosAbiLogged || gp == null) return;
        globalPosAbiLogged = true;
        try {
            StringBuilder sb = new StringBuilder("[Hauteur] GlobalPos ABI:");
            sb.append(" class=").append(gp.getClass().getName());
            for (java.lang.reflect.Constructor<?> c : gp.getClass().getConstructors()) {
                sb.append(" ctor=").append(c.toGenericString());
            }
            for (String mname : new String[]{"getDimension", "dimension", "getPosition", "position", "getX", "getY", "getZ"}) {
                try {
                    sb.append(" method=").append(gp.getClass().getMethod(mname).toGenericString());
                } catch (NoSuchMethodException ignored) {
                }
            }
            try {
                Object d = gp.getClass().getMethod("getDimension").invoke(gp);
                sb.append(" getDimension()=>").append(d == null ? "null" : (d.getClass().getName() + ":" + d));
            } catch (Throwable t) {
                sb.append(" getDimension()=>ERR:").append(t.getClass().getName());
            }
            try {
                Object p = gp.getClass().getMethod("getPosition").invoke(gp);
                sb.append(" getPosition()=>").append(p == null ? "null" : (p.getClass().getName() + ":" + p));
            } catch (Throwable t) {
                sb.append(" getPosition()=>ERR:").append(t.getClass().getName());
            }
            System.out.println(sb.toString());
        } catch (Throwable t) {
            System.out.println("[Hauteur] GlobalPos ABI: log failed: " + t);
        }
    }

    static void logGlobalPosRebuildOnce(Object original, Object rebuilt) {
        if (globalPosRebuildLogged || rebuilt == null) return;
        globalPosRebuildLogged = true;
        try {
            StringBuilder sb = new StringBuilder("[Hauteur] GlobalPos rebuild:");
            sb.append(" originalClass=").append(original.getClass().getName());
            sb.append(" rebuiltClass=").append(rebuilt.getClass().getName());
            try {
                Object od = globalPosDimensionRaw(original);
                Object op = globalPosPosition(original);
                sb.append(" originalDimension=").append(od);
                sb.append(" originalPosition=").append(op);
            } catch (Throwable ignored) {
                sb.append(" original=<unreadable>");
            }
            try {
                Object rd = globalPosDimensionRaw(rebuilt);
                Object rp = globalPosPosition(rebuilt);
                sb.append(" rebuiltDimension=").append(rd);
                sb.append(" rebuiltPosition=").append(rp);
            } catch (Throwable ignored) {
                sb.append(" rebuiltValues=<unreadable>");
            }
            sb.append(" rebuilt=").append(rebuilt);
            System.out.println(sb.toString());
        } catch (Throwable t) {
            System.out.println("[Hauteur] GlobalPos rebuild: log failed: " + t);
        }
    }

    private static Object coerceDimensionArg(Class<?> paramType, Object rawDimension, net.kyori.adventure.key.Key dimensionKey) {
        if (rawDimension != null && paramType.isInstance(rawDimension)) {
            return rawDimension;
        }
        if (paramType.isAssignableFrom(net.kyori.adventure.key.Key.class)) {
            return dimensionKey;
        }
        if (paramType == String.class) {
            return dimensionKey.asString();
        }
        // Try static factory/constructor-like: e.g. SomeKeyType.valueOf(String)
        try {
            java.lang.reflect.Method valueOf = paramType.getMethod("valueOf", String.class);
            if (paramType.isAssignableFrom(valueOf.getReturnType())) {
                return valueOf.invoke(null, dimensionKey.asString());
            }
        } catch (Throwable ignored) {
        }
        // Try static from/of(String)
        for (String name : new String[]{"from", "of", "parse"}) {
            try {
                java.lang.reflect.Method m = paramType.getMethod(name, String.class);
                if (paramType.isAssignableFrom(m.getReturnType())) {
                    return m.invoke(null, dimensionKey.asString());
                }
            } catch (Throwable ignored) {
            }
        }
        return COERCE_FAIL;
    }

    static GlobalPos makeGlobalPos(Object original, net.kyori.adventure.key.Key dimension, Vector3i position) {
        Object rawDim = null;
        try {
            rawDim = globalPosDimensionRaw(original);
        } catch (Throwable ignored) {
            // fall back to converted key
        }
        Class<?> cls = original.getClass();
        // Try (Key, Vector3i) constructor (matches compile-time API).
        try {
            return (GlobalPos) cls.getConstructor(net.kyori.adventure.key.Key.class, Vector3i.class).newInstance(dimension, position);
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            throw new RuntimeException("Cannot construct GlobalPos (Key,Vector3i)", t);
        }
        // Try (String, Vector3i) constructor (runtime MCProtocolLib variant returning String dimension).
        try {
            return (GlobalPos) cls.getConstructor(String.class, Vector3i.class).newInstance(dimension.asString(), position);
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            throw new RuntimeException("Cannot construct GlobalPos (String,Vector3i)", t);
        }
        // Try (rawDimType, Vector3i) if raw dimension was readable and is a different type.
        if (rawDim != null && !(rawDim instanceof net.kyori.adventure.key.Key) && !(rawDim instanceof String)) {
            try {
                return (GlobalPos) cls.getConstructor(rawDim.getClass(), Vector3i.class).newInstance(rawDim, position);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                throw new RuntimeException("Cannot construct GlobalPos (rawDim,Vector3i)", t);
            }
        }
        // Brute force: scan public constructors for a 2-arg shape (dim, pos) or (pos, dim).
        try {
            for (java.lang.reflect.Constructor<?> c : cls.getConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length != 2) continue;
                if (Vector3i.class.isAssignableFrom(p[1])) {
                    Object dim = coerceDimensionArg(p[0], rawDim, dimension);
                    if (dim != COERCE_FAIL) {
                        return (GlobalPos) c.newInstance(dim, position);
                    }
                }
                if (Vector3i.class.isAssignableFrom(p[0])) {
                    Object dim = coerceDimensionArg(p[1], rawDim, dimension);
                    if (dim != COERCE_FAIL) {
                        return (GlobalPos) c.newInstance(position, dim);
                    }
                }
            }
        } catch (Throwable t) {
            throw new RuntimeException("Cannot construct GlobalPos by constructor scan: " + java.util.Arrays.toString(cls.getConstructors()), t);
        }
        // Last resort: compile-time constructor (may link when signatures match).
        try {
            return new GlobalPos(dimension, position);
        } catch (Throwable t) {
            throw new RuntimeException("Cannot construct GlobalPos (incompatible MCProtocolLib on runtime); constructors="
                + java.util.Arrays.toString(cls.getConstructors()), t);
        }
    }
}

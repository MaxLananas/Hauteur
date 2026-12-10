package io.github.maxlananas.hauteur.translate;

import net.kyori.adventure.key.Key;
import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.protocol.data.game.entity.metadata.GlobalPos;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSetDefaultSpawnPositionPacket;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression: SetDefaultSpawnPosition carries the world spawn (GlobalPos). It must be Y-shifted like
 * other absolute positions, and GlobalPos access must tolerate MCProtocolLib API shape differences
 * (getter-style vs record-style accessors) because Geyser bundles MCProtocolLib at runtime.
 */
class InboundSetDefaultSpawnPositionTransformTest {

    @Test
    void shiftsSpawnPositionYByOffset() {
        GlobalPos gp = new GlobalPos(Key.key("minecraft:overworld"), Vector3i.from(10, 100, -20));
        ClientboundSetDefaultSpawnPositionPacket packet =
            new ClientboundSetDefaultSpawnPositionPacket(gp, 90.0f, -15.0f);

        Object out = InboundYTransforms.apply(packet, 128);
        assertInstanceOf(ClientboundSetDefaultSpawnPositionPacket.class, out);
        ClientboundSetDefaultSpawnPositionPacket shifted = (ClientboundSetDefaultSpawnPositionPacket) out;

        assertNotSame(packet, shifted);
        assertEquals(Key.key("minecraft:overworld"), shifted.getGlobalPos().getDimension());
        assertEquals(Vector3i.from(10, -28, -20), shifted.getGlobalPos().getPosition());
        // yaw/pitch must be preserved (regression: do not drop/alter non-position fields)
        assertEquals(90.0f, shifted.getYaw(), 0.0f);
        assertEquals(-15.0f, shifted.getPitch(), 0.0f);
    }

    @Test
    void zeroOffsetPassesThroughByReference() {
        ClientboundSetDefaultSpawnPositionPacket packet =
            new ClientboundSetDefaultSpawnPositionPacket(
                new GlobalPos(Key.key("minecraft:the_end"), Vector3i.from(0, 64, 0)), 0.0f, 0.0f);
        assertSame(packet, InboundYTransforms.apply(packet, 0));
    }

    @Test
    void nullGlobalPosPassesThroughByReference() {
        ClientboundSetDefaultSpawnPositionPacket packet =
            new ClientboundSetDefaultSpawnPositionPacket(null, 0.0f, 0.0f);
        assertSame(packet, InboundYTransforms.apply(packet, 32));
    }

    @Test
    void globalPosGetterAccessWorksForNormalGlobalPos() {
        GlobalPos gp = new GlobalPos(Key.key("minecraft:the_nether"), Vector3i.from(1, 64, 2));
        assertEquals(Vector3i.from(1, 64, 2), InboundYTransforms.globalPosPosition(gp));
        assertEquals(Key.key("minecraft:the_nether"), InboundYTransforms.globalPosDimension(gp));
    }

    @Test
    void globalPosReflectiveFallbackSupportsRecordStyleAccessors() {
        // Simulates a MCProtocolLib GlobalPos shape that exposes record-style position()/dimension()
        // instead of getter-style getPosition()/getDimension().
        Object recordLike = new RecordLikeGlobalPos(Key.key("minecraft:overworld"), Vector3i.from(7, 80, -3));
        assertEquals(Vector3i.from(7, 80, -3), InboundYTransforms.globalPosPosition(recordLike));
        assertEquals(Key.key("minecraft:overworld"), InboundYTransforms.globalPosDimension(recordLike));
    }

    @Test
    void globalPosReflectiveFallbackSupportsStringDimensionGetter() {
        // Simulates the actual runtime ABI mismatch seen in CI: getDimension() exists but returns String
        // (not Key), causing NoSuchMethodError for the Key-returning descriptor. The position getter
        // still returns Vector3i.
        Object stringDim = new StringDimensionGlobalPos("minecraft:overworld", Vector3i.from(7, 80, -3));
        assertEquals(Vector3i.from(7, 80, -3), InboundYTransforms.globalPosPosition(stringDim));
        assertEquals(Key.key("minecraft:overworld"), InboundYTransforms.globalPosDimension(stringDim));
    }

    @Test
    void makeGlobalPosBuildsKeyConstructorShape() {
        // Normal compile-time shape: (Key, Vector3i) constructor is present.
        GlobalPos original = new GlobalPos(Key.key("minecraft:the_end"), Vector3i.from(0, 64, 0));
        GlobalPos shifted = InboundYTransforms.makeGlobalPos(original, Key.key("minecraft:the_end"), Vector3i.from(0, -64, 0));
        assertEquals(Key.key("minecraft:the_end"), shifted.getDimension());
        assertEquals(Vector3i.from(0, -64, 0), shifted.getPosition());
    }

    /** Minimal record-style stand-in: no getPosition()/getDimension() methods. */
    static final class RecordLikeGlobalPos {
        private final Key dimension;
        private final Vector3i position;

        RecordLikeGlobalPos(Key dimension, Vector3i position) {
            this.dimension = dimension;
            this.position = position;
        }

        public Key dimension() {
            return dimension;
        }

        public Vector3i position() {
            return position;
        }
    }

    /** Stand-in for the runtime ABI mismatch: getDimension() returns String, not Key. */
    static final class StringDimensionGlobalPos {
        private final String dimension;
        private final Vector3i position;

        StringDimensionGlobalPos(String dimension, Vector3i position) {
            this.dimension = dimension;
            this.position = position;
        }

        public String getDimension() {
            return dimension;
        }

        public Vector3i getPosition() {
            return position;
        }
    }
}

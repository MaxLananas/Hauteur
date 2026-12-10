package io.github.maxlananas.hauteur.pipeline;

import org.cloudburstmc.math.vector.Vector3f;

/**
 * The slice of a Geyser session that the pipeline uses. Production code adapts a {@code GeyserSession}
 * ({@code session.GeyserPlayerSession}); tests substitute a fake, so the pipeline can run without a Geyser
 * runtime.
 */
public interface PlayerSession {
    /** Reconfigure Geyser's per-session chunk section coordinates before forwarding chunk packets. */
    default void setChunkBounds(int minY, int height) { }

    /** Queue work after previously forwarded Java packets on Geyser's session executor. */
    default void afterWorldPacket(Runnable task) { task.run(); }

    String bedrockUsername();

    boolean isSpawned();

    /** Whether the player's entity exists yet. Position accessors are only valid when this is true. */
    boolean hasPlayerEntity();

    /** Position of the player entity in the frame the client currently sees. Only valid with an entity. */
    Vector3f playerPosition();

    float playerYaw();

    float playerPitch();

    void sendMessage(String message);

    /** Block state id at a position in the client frame, as Geyser's world manager reports it. */
    int blockAt(int x, int y, int z);

    /**
     * Re-homes entities and markers already known to the client after a window switch. The implementation
     * must update both the session's stored position (used for future relative movement) and the Bedrock
     * client's position. {@code fromOffset} and {@code toOffset} are the old and new window offsets.
     */
    default void rehomeEntities(int fromOffset, int toOffset) { }

    /** Best-effort current dimension identifier for diagnostics. */
    default String dimensionName() { return ""; }

    /** Best-effort current world name for diagnostics/barrier readiness checks. */
    default String worldName() { return ""; }
}

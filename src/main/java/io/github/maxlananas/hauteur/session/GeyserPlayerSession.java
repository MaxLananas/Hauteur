package io.github.maxlananas.hauteur.session;

import io.github.maxlananas.hauteur.pipeline.PlayerSession;
import org.cloudburstmc.math.vector.Vector3f;
import org.geysermc.geyser.session.GeyserSession;

/** {@link PlayerSession} over a live Geyser session. Every call delegates; nothing is cached here. */
public final class GeyserPlayerSession implements PlayerSession {
    private final GeyserSession session;

    public GeyserPlayerSession(GeyserSession session) {
        this.session = java.util.Objects.requireNonNull(session);
    }

    @Override
    public void setChunkBounds(int minY, int height) {
        var cache = session.getChunkCache();
        if (cache.getChunkMinY() != minY / 16 || cache.getChunkHeightY() != height / 16) {
            cache.clear();
            cache.setMinY(minY);
            cache.setHeightY(height);
        }
    }

    @Override
    public void afterWorldPacket(Runnable task) {
        // NetworkSession dispatches game-thread packets to this executor, which is not necessarily
        // the downstream channel event loop. Never run inline: login/respawn is already queued here.
        session.getTickEventLoop().execute(task);
    }

    @Override
    public String bedrockUsername() {
        return session.bedrockUsername();
    }

    @Override
    public boolean isSpawned() {
        return session.isSpawned();
    }

    @Override
    public boolean hasPlayerEntity() {
        return session.getPlayerEntity() != null;
    }

    @Override
    public Vector3f playerPosition() {
        return session.getPlayerEntity().position();
    }

    @Override
    public float playerYaw() {
        return session.getPlayerEntity().getYaw();
    }

    @Override
    public float playerPitch() {
        return session.getPlayerEntity().getPitch();
    }

    @Override
    public void sendMessage(String message) {
        session.sendMessage(message);
    }

    @Override
    public int blockAt(int x, int y, int z) {
        // The argument is a client-frame Y. The shifted world manager maps it to where Geyser reads the block: the real
        // world (offset added) or the window-space chunk cache (passed through). The caller never adds the offset.
        return session.getGeyser().getWorldManager().getBlockAt(session, x, y, z);
    }
}

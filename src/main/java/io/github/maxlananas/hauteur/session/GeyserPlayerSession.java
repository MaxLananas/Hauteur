package io.github.maxlananas.hauteur.session;

import io.github.maxlananas.hauteur.pipeline.PlayerSession;
import org.cloudburstmc.math.vector.Vector3f;
import org.geysermc.geyser.entity.type.Entity;
import org.geysermc.geyser.entity.type.ItemFrameEntity;
import org.geysermc.geyser.entity.type.PaintingEntity;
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
    public String dimensionName() {
        try {
            Object dim = session.getDimensionType();
            return dim == null ? "" : String.valueOf(dim);
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public String worldName() {
        try {
            Object name = session.getWorldName();
            return name == null ? "" : String.valueOf(name);
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public int blockAt(int x, int y, int z) {
        // The argument is a client-frame Y. The shifted world manager maps it to where Geyser reads the block: the real
        // world (offset added) or the window-space chunk cache (passed through). The caller never adds the offset.
        return session.getGeyser().getWorldManager().getBlockAt(session, x, y, z);
    }

    @Override
    public void rehomeEntities(int fromOffset, int toOffset) {
        int delta = fromOffset - toOffset;
        if (delta == 0) {
            return;
        }
        try {
            Entity player = session.getPlayerEntity();
            Object cache = session.getEntityCache();
            java.util.Collection<Entity> values = null;
            ReflectiveOperationException firstErr = null;
            try {
                // Geyser 2.12.2 builds differ: avoid a direct link to getEntitiesUnsafe() (NoSuchMethodError on some builds).
                java.lang.reflect.Method m = cache.getClass().getMethod("getEntitiesUnsafe");
                Object map = m.invoke(cache);
                values = (java.util.Collection<Entity>) map.getClass().getMethod("values").invoke(map);
            } catch (ReflectiveOperationException e) {
                firstErr = e;
            }
            if (values == null) {
                try {
                    java.lang.reflect.Method m = cache.getClass().getMethod("getEntities");
                    Object r = m.invoke(cache);
                    if (r instanceof java.util.Map<?, ?> map) {
                        values = (java.util.Collection<Entity>) map.values();
                    } else {
                        values = (java.util.Collection<Entity>) r;
                    }
                } catch (ReflectiveOperationException e) {
                    if (firstErr != null) e.addSuppressed(firstErr);
                    throw e;
                }
            }
            // Copy: entity cache is not owned by this handler and may be mutated during iteration.
            java.util.List<Entity> entities = new java.util.ArrayList<>(values);
            for (Entity entity : entities) {
                try {
                    if (entity == null || entity == player) {
                        continue;
                    }
                    if (!entity.isValid()) {
                        continue;
                    }
                    Vector3f pos = entity.position();
                    if (pos == null) {
                        continue;
                    }
                    // Item frames and paintings are hanging entities backed by Bedrock block-entity / painting packets
                    // and keep internal caches keyed by block position. Re-homing them safely requires version-specific
                    // cache surgery (or a Geyser-side respawn API); a naive moveAbsolute would desync those caches.
                    // They remain a documented limitation.
                    if (entity instanceof ItemFrameEntity || entity instanceof PaintingEntity) {
                        continue;
                    }
                    Vector3f shifted = Vector3f.from(pos.getX(), pos.getY() + delta, pos.getZ());
                    entity.moveAbsolute(shifted, entity.getYaw(), entity.getPitch(), entity.getHeadYaw(),
                        entity.isOnGround(), true);
                } catch (Throwable t) {
                    session.getGeyser().getLogger().debug("[Hauteur] could not re-home entity "
                        + (entity == null ? "<null>" : entity.javaId()) + ": " + t);
                }
            }
        } catch (Throwable t) {
            session.getGeyser().getLogger().error("[Hauteur] could not re-home tracked entities after window switch: " + t, t);
        }
        try {
            rehomeWaypoints(delta);
        } catch (Throwable t) {
            session.getGeyser().getLogger().debug("[Hauteur] could not re-home waypoints after window switch: " + t);
        }
    }

    /**
     * Best-effort Y re-home for coordinate waypoints (locator-bar markers). The waypoint cache does not
     * expose a public iteration/update API, so this uses the Geyser 2.12.2 layout reflectively and fails
     * closed (no throw) if the layout differs.
     */
    private void rehomeWaypoints(int delta) {
        try {
            Object cache = session.getWaypointCache();
            java.lang.reflect.Field mapField = cache.getClass().getDeclaredField("waypoints");
            mapField.setAccessible(true);
            Object rawMap = mapField.get(cache);
            if (!(rawMap instanceof java.util.Map<?, ?> map)) {
                return;
            }
            java.lang.reflect.Field bedrockField = null;
            java.lang.reflect.Method setPosition = null;
            java.lang.reflect.Method sendLocation = null;
            for (Object wp : map.values()) {
                if (wp == null || !wp.getClass().getName().endsWith("CoordinatesWaypoint")) {
                    continue;
                }
                Class<?> base = wp.getClass().getSuperclass();
                if (bedrockField == null) {
                    bedrockField = base.getDeclaredField("bedrockWaypoint");
                    bedrockField.setAccessible(true);
                    setPosition = base.getDeclaredMethod("setPosition", Vector3f.class);
                    setPosition.setAccessible(true);
                    sendLocation = base.getDeclaredMethod("sendLocationPacket");
                    sendLocation.setAccessible(true);
                }
                Object bedrockWaypoint = bedrockField.get(wp);
                if (bedrockWaypoint == null) {
                    continue;
                }
                Object worldPos = bedrockWaypoint.getClass().getMethod("getWorldPosition").invoke(bedrockWaypoint);
                if (worldPos == null) {
                    continue;
                }
                Object posObj = worldPos.getClass().getMethod("getPosition").invoke(worldPos);
                if (!(posObj instanceof Vector3f pos)) {
                    continue;
                }
                Vector3f shifted = Vector3f.from(pos.getX(), pos.getY() + delta, pos.getZ());
                setPosition.invoke(wp, shifted);
                sendLocation.invoke(wp);
            }
        } catch (Throwable ignored) {
            // Best-effort: entity re-homing above is the critical path; waypoint cache layout may differ.
        }
    }
}

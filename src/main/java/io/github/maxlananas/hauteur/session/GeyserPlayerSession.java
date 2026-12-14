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
                    if (entity instanceof PaintingEntity) {
                        rehomePainting(entity, delta);
                        continue;
                    }
                    if (entity instanceof ItemFrameEntity frame) {
                        rehomeItemFrame(frame, delta);
                        continue;
                    }
                    Vector3f shifted = Vector3f.from(pos.getX(), pos.getY() + delta, pos.getZ());
                    entity.moveAbsolute(shifted, entity.getYaw(), entity.getPitch(), entity.getHeadYaw(),
                        entity.isOnGround(), true);
                } catch (Throwable t) {
                    Throwable root = t;
                    while (root.getCause() != null && root.getCause() != root) {
                        root = root.getCause();
                    }
                    session.getGeyser().getLogger().warning("[Hauteur] could not re-home entity "
                        + (entity == null ? "<null>" : (entity.javaId() + " (" + entity.getClass().getSimpleName() + ")"))
                        + " after window switch: " + t + " | root=" + root);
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
        int rehomed = 0;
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
                rehomed++;
            }
            if (rehomed > 0) {
                session.getGeyser().getLogger().info("[Hauteur] rehoused " + rehomed
                    + " coordinate waypoint(s) after window switch (deltaY=" + delta + ")");
            }
        } catch (Throwable t) {
            session.getGeyser().getLogger().debug("[Hauteur] waypoint rehome skipped (best-effort, "
                + rehomed + " rehoused before failure): " + t);
        }
    }

    /**
     * Re-home a painting by shifting its stored position and re-spawning it via Geyser's own
     * despawn/spawn path (paintings use AddPaintingPacket, not move packets).
     *
     * <p>Safe fallback on failure: restore old position and hide the painting (remove packet) so it is not
     * left at a wrong Bedrock Y. The painting may remain hidden until it is re-spawned by Geyser/server state
     * (limitation reported by log).</p>
     */
    private void rehomePainting(Entity entity, int delta) {
        if (delta == 0) {
            return;
        }
        Vector3f oldPos = entity.position();
        if (oldPos == null) {
            return;
        }
        try {
            java.lang.reflect.Field posField = Entity.class.getDeclaredField("position");
            posField.setAccessible(true);
            Vector3f shifted = Vector3f.from(oldPos.getX(), oldPos.getY() + delta, oldPos.getZ());
            posField.set(entity, shifted);
            try {
                java.lang.reflect.Method m = entity.getClass().getDeclaredMethod("updatePainting");
                m.setAccessible(true);
                m.invoke(entity);
            } catch (Throwable t) {
                // Restore position to avoid compounding drift, then hide to avoid wrong-position display.
                try {
                    posField.set(entity, oldPos);
                } catch (Throwable ignored) {
                }
                try {
                    entity.despawnEntity();
                } catch (Throwable ignored) {
                }
                session.getGeyser().getLogger().warning("[Hauteur] painting " + entity.javaId()
                    + " hidden after rehome failure (safe fallback; no wrong position, may need re-spawn): " + t);
                return;
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("painting rehome failed: " + t, t);
        }
    }

    /**
     * Re-home an item frame. Item frames are Bedrock block entities at a fixed integer bedrock position and
     * are cached by that position, so we must move the cache key + block entity + stored positions together.
     *
     * <p>Safe fallback on failure: hide the old block representation (air) rather than leaving it at the wrong
     * Y. The frame may remain hidden until re-login/rechunk (limitation reported by log).</p>
     */
    private void rehomeItemFrame(ItemFrameEntity frame, int delta) {
        if (delta == 0) {
            return;
        }
        Vector3f oldPos = frame.position();
        if (oldPos == null) {
            return;
        }
        try {
            java.lang.reflect.Field bedrockPosField = ItemFrameEntity.class.getDeclaredField("bedrockPosition");
            bedrockPosField.setAccessible(true);
            Object oldBedrockObj = bedrockPosField.get(frame);
            if (!(oldBedrockObj instanceof org.cloudburstmc.math.vector.Vector3i oldBedrock)) {
                return;
            }
            org.cloudburstmc.math.vector.Vector3i newBedrock = org.cloudburstmc.math.vector.Vector3i.from(
                oldBedrock.getX(), oldBedrock.getY() + delta, oldBedrock.getZ());
            Vector3f newPos = Vector3f.from(oldPos.getX(), oldPos.getY() + delta, oldPos.getZ());

            java.lang.reflect.Field posField = Entity.class.getDeclaredField("position");
            posField.setAccessible(true);
            java.lang.reflect.Field cachedTagField = ItemFrameEntity.class.getDeclaredField("cachedTag");
            cachedTagField.setAccessible(true);
            Object oldCachedTag = cachedTagField.get(frame);
            Object newCachedTag = null;
            if (oldCachedTag instanceof org.cloudburstmc.nbt.NbtMap tag) {
                newCachedTag = tag.toBuilder()
                    .putInt("x", newBedrock.getX())
                    .putInt("y", newBedrock.getY())
                    .putInt("z", newBedrock.getZ())
                    .build();
            }

            Object cache = session.getItemFrameCache();
            java.lang.reflect.Method remove = null;
            java.lang.reflect.Method put = null;
            for (java.lang.reflect.Method m : cache.getClass().getMethods()) {
                if (m.getName().equals("remove") && m.getParameterCount() == 2 && remove == null) {
                    remove = m;
                } else if (m.getName().equals("remove") && m.getParameterCount() == 1 && remove == null) {
                    remove = m;
                } else if (m.getName().equals("put") && m.getParameterCount() == 2 && put == null) {
                    put = m;
                }
            }
            if (remove == null || put == null) {
                throw new NoSuchMethodException("item frame cache methods not found on " + cache.getClass().getName());
            }

            // Remove old cache entry first to avoid stale key; then hide old block.
            if (remove.getParameterCount() == 2) {
                remove.invoke(cache, oldBedrock, frame);
            } else {
                remove.invoke(cache, oldBedrock);
            }
            sendItemFrameAir(oldBedrock);
            try {
                setFinalObjectField(frame, bedrockPosField, newBedrock);
                posField.set(frame, newPos);
                if (newCachedTag != null) {
                    cachedTagField.set(frame, newCachedTag);
                }
                put.invoke(cache, newBedrock, frame);
                java.lang.reflect.Method updateBlock = ItemFrameEntity.class.getDeclaredMethod("updateBlock", boolean.class);
                updateBlock.setAccessible(true);
                updateBlock.invoke(frame, true);
            } catch (Throwable t) {
                // Safe fallback: old block was already cleared; keep state consistent at new position but hidden.
                try {
                    setFinalObjectField(frame, bedrockPosField, newBedrock);
                } catch (Throwable ignored) {
                }
                try {
                    posField.set(frame, newPos);
                } catch (Throwable ignored) {
                }
                try {
                    if (newCachedTag != null) {
                        cachedTagField.set(frame, newCachedTag);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    put.invoke(cache, newBedrock, frame);
                } catch (Throwable ignored) {
                }
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) {
                    root = root.getCause();
                }
                session.getGeyser().getLogger().warning("[Hauteur] item frame " + frame.javaId()
                    + " hidden during window switch after rehome failure (safe fallback; no wrong position, may need re-login/chunk reload): "
                    + t + " | root=" + root);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("item frame rehome failed: " + t, t);
        }
    }

    private void sendItemFrameAir(org.cloudburstmc.math.vector.Vector3i bedrockPosition) {
        org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket updateBlockPacket = new org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket();
        updateBlockPacket.setDataLayer(0);
        updateBlockPacket.setBlockPosition(bedrockPosition);
        updateBlockPacket.setDefinition(session.getBlockMappings().getBedrockAir());
        updateBlockPacket.getFlags().add(org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket.Flag.PRIORITY);
        updateBlockPacket.getFlags().add(org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket.Flag.NETWORK);
        updateBlockPacket.getFlags().add(org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket.Flag.NEIGHBORS);
        session.sendUpstreamPacket(updateBlockPacket);
    }

    private static void setFinalObjectField(Object target, java.lang.reflect.Field f, Object value) throws Exception {
        try {
            f.set(target, value);
            return;
        } catch (Throwable reflectionFail) {
            // Final fields may reject reflective set on modern JVMs; fall back to Unsafe.
            try {
                java.lang.reflect.Field theUnsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                theUnsafe.setAccessible(true);
                Object unsafe = theUnsafe.get(null);
                long offset = (long) unsafe.getClass().getMethod("objectFieldOffset", java.lang.reflect.Field.class).invoke(unsafe, f);
                unsafe.getClass().getMethod("putObject", Object.class, long.class, Object.class)
                    .invoke(unsafe, target, offset, value);
            } catch (Throwable unsafeFail) {
                unsafeFail.addSuppressed(reflectionFail);
                if (unsafeFail instanceof Exception ex) {
                    throw ex;
                }
                throw new RuntimeException(unsafeFail);
            }
        }
    }
}

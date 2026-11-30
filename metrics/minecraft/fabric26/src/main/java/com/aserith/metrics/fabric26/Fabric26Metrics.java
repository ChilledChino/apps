package com.aserith.metrics.fabric26;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.Reflect;
import com.aserith.metrics.TickTracker;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;

public final class Fabric26Metrics implements ModInitializer {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final LongAdder joins = new LongAdder();
    private final LongAdder quits = new LongAdder();
    private final LongAdder chunkLoads = new LongAdder();
    private final LongAdder chunkUnloads = new LongAdder();
    private final TickTracker tracker = new TickTracker();
    private Collector collector;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stop());
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk, newChunk) -> chunkLoads.increment());
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> chunkUnloads.increment());
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> joins.increment());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> quits.increment());
    }

    private void start(Object server) {
        try {
            String version = Reflect.text(server, "getServerVersion", "getVersion");
            if (version == null) {
                version = FabricLoader.getInstance().getModContainer("minecraft")
                        .map(m -> m.getMetadata().getVersion().getFriendlyString())
                        .orElse("unknown");
            }
            collector = Collector.start(FabricLoader.getInstance().getGameDir(), "fabric", version,
                    sample -> latest.get().forEach((name, value) -> sample.add(name, () -> value)),
                    message -> System.err.println("[Aserith Metrics] " + message));
        } catch (IOException invalid) {
            System.err.println("[Aserith Metrics] " + invalid.getMessage());
            return;
        }
        if (collector == null) return;
        tracker.reset(collector.intervalSeconds());
        snapshot(server);
    }

    private void tick(Object server) {
        if (collector != null && tracker.tick(collector.intervalSeconds())) snapshot(server);
    }

    private void snapshot(Object server) {
        Map<String, Number> values = new TreeMap<>();
        put(values, "minecraft.players.online", Reflect.number(server, "getPlayerCount", "getCurrentPlayerCount"));
        put(values, "minecraft.players.capacity", Reflect.number(server, "getMaxPlayers", "getMaxPlayerCount"));
        put(values, "minecraft.players.joins", joins.sum());
        put(values, "minecraft.players.quits", quits.sum());

        boolean countWorlds = wants("minecraft.worlds.loaded");
        boolean countChunks = wants("minecraft.chunks.loaded");
        boolean countChunkTasks = wants("minecraft.chunks.pending_tasks");
        boolean countTickingChunks = wants("minecraft.chunks.ticking_generated");
        boolean countEntities = wants("minecraft.entities.loaded");
        boolean countEntityTypes = collector.acceptsPrefix("minecraft.entities.type.");
        if (countWorlds || countChunks || countChunkTasks || countTickingChunks || countEntities
                || countEntityTypes || collector.acceptsPrefix("minecraft.world.")) {
            Iterable<?> worlds = Reflect.iterable(Reflect.call(server, "getAllLevels"));
            if (worlds != null) {
                long worldCount = 0, chunkCount = 0, entityCount = 0;
                long pendingChunkTasks = 0, tickingChunks = 0;
                boolean entityCountAvailable = true;
                boolean pendingChunkTasksAvailable = true, tickingChunksAvailable = true;
                Map<String, Long> entityTypes = new TreeMap<>();
                for (Object world : worlds) {
                    worldCount++;
                    String prefix = "minecraft.world." + dimensionId(world, worldCount - 1) + ".";
                    boolean worldChunks = wants(prefix + "chunks.loaded");
                    boolean worldChunkTasks = wants(prefix + "chunks.pending_tasks");
                    boolean worldTickingChunks = wants(prefix + "chunks.ticking_generated");
                    boolean worldEntities = wants(prefix + "entities.loaded");
                    if (wants(prefix + "players.online")) {
                        Iterable<?> players = Reflect.iterable(Reflect.call(world, "getPlayers", "players"));
                        if (players != null) {
                            long playerCount = 0;
                            for (Object ignored : players) playerCount++;
                            put(values, prefix + "players.online", playerCount);
                        }
                    }
                    Object chunkSource = Reflect.call(world, "getChunkSource");
                    if (countChunks || worldChunks) {
                        Number loaded = Reflect.number(chunkSource, "getLoadedChunksCount", "getLoadedChunkCount");
                        if (loaded != null) {
                            if (countChunks) chunkCount += loaded.longValue();
                            if (worldChunks) put(values, prefix + "chunks.loaded", loaded);
                        }
                    }
                    if (countChunkTasks || worldChunkTasks) {
                        Number pending = Reflect.number(chunkSource, "getPendingTasksCount");
                        if (pending == null) pendingChunkTasksAvailable = false;
                        else {
                            if (countChunkTasks) pendingChunkTasks += pending.longValue();
                            if (worldChunkTasks) put(values, prefix + "chunks.pending_tasks", pending);
                        }
                    }
                    if (countTickingChunks || worldTickingChunks) {
                        Number ticking = Reflect.number(chunkSource, "getTickingGenerated");
                        if (ticking == null) tickingChunksAvailable = false;
                        else {
                            if (countTickingChunks) tickingChunks += ticking.longValue();
                            if (worldTickingChunks) put(values, prefix + "chunks.ticking_generated", ticking);
                        }
                    }
                    if (countEntities || worldEntities || countEntityTypes) {
                        Iterable<?> entities = Reflect.iterable(Reflect.call(world, "getAllEntities", "getEntities"));
                        if (entities == null) entityCountAvailable = false;
                        else {
                            long count = 0;
                            for (Object entity : entities) {
                                count++;
                                if (countEntityTypes) {
                                    String type = entityTypeId(entity);
                                    if (type != null) entityTypes.merge(MetricNames.identifier(type), 1L, Long::sum);
                                }
                            }
                            if (countEntities) entityCount += count;
                            if (worldEntities) put(values, prefix + "entities.loaded", count);
                        }
                    }
                }
                if (countWorlds) put(values, "minecraft.worlds.loaded", worldCount);
                if (countChunks) put(values, "minecraft.chunks.loaded", chunkCount);
                if (countChunkTasks && pendingChunkTasksAvailable)
                    put(values, "minecraft.chunks.pending_tasks", pendingChunkTasks);
                if (countTickingChunks && tickingChunksAvailable)
                    put(values, "minecraft.chunks.ticking_generated", tickingChunks);
                if (countEntities && entityCountAvailable) put(values, "minecraft.entities.loaded", entityCount);
                entityTypes.forEach((type, count) -> put(values, "minecraft.entities.type." + type + ".loaded", count));
            }
        }
        put(values, "minecraft.chunks.loads", chunkLoads.sum());
        put(values, "minecraft.chunks.unloads", chunkUnloads.sum());
        put(values, "minecraft.tick.observed_tps", tracker.observedTps());
        put(values, "minecraft.tick.native_mean_ms", Reflect.number(server, "getAverageTickTime"));
        latest.set(Map.copyOf(values));
    }

    private static String dimensionId(Object world, long index) {
        Object dimension = Reflect.call(world, "dimension");
        Object location = Reflect.call(dimension, "location", "identifier");
        return MetricNames.identifier(location == null ? "world_" + index : location.toString());
    }

    private static String entityTypeId(Object entity) {
        Object type = Reflect.call(entity, "getType");
        if (type == null) return null;
        try {
            Class<?> registries = Class.forName("net.minecraft.core.registries.BuiltInRegistries");
            Object registry = registries.getField("ENTITY_TYPE").get(null);
            for (Method method : registry.getClass().getMethods()) {
                if (method.getName().equals("getKey") && method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isInstance(type)) {
                    Object key = method.invoke(registry, type);
                    return key == null ? null : key.toString();
                }
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            // Registry lookup can differ across versions; fall back to holder key.
        }
        Object key = Reflect.call(Reflect.call(type, "builtInRegistryHolder"), "key");
        Object location = Reflect.call(key, "location", "identifier");
        return location == null ? null : location.toString();
    }

    private boolean wants(String name) {
        return collector != null && collector.accepts(name);
    }

    private void put(Map<String, Number> values, String name, Number value) {
        if (value != null && wants(name)) values.put(name, value);
    }

    private void stop() {
        if (collector != null) collector.close();
        collector = null;
    }
}

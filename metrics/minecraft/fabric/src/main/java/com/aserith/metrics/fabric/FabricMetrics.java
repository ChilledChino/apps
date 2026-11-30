package com.aserith.metrics.fabric;

import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.TickTracker;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.Entity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;

public final class FabricMetrics implements ModInitializer {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final LongAdder joins = new LongAdder();
    private final LongAdder quits = new LongAdder();
    private final LongAdder chunksLoaded = new LongAdder();
    private final LongAdder chunksUnloaded = new LongAdder();
    private final TickTracker tracker = new TickTracker();
    private Collector collector;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stop());
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> chunksLoaded.increment());
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> chunksUnloaded.increment());
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> joins.increment());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> quits.increment());
    }

    private void start(MinecraftServer server) {
        try {
            // FabricLoader#getGameDir avoids MinecraftServer#getRunDirectory (File in 1.20, Path in 1.21).
            collector = Collector.start(FabricLoader.getInstance().getGameDir(), "fabric", server.getVersion(),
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

    private void tick(MinecraftServer server) {
        if (collector != null && tracker.tick(collector.intervalSeconds())) snapshot(server);
    }

    private void snapshot(MinecraftServer server) {
        Map<String, Number> values = new TreeMap<>();
        put(values, "minecraft.players.online", server.getCurrentPlayerCount());
        put(values, "minecraft.players.capacity", server.getMaxPlayerCount());
        put(values, "minecraft.players.joins", joins.sum());
        put(values, "minecraft.players.quits", quits.sum());

        boolean worldCountEnabled = wants("minecraft.worlds.loaded");
        boolean totalChunksEnabled = wants("minecraft.chunks.loaded");
        boolean totalEntitiesEnabled = wants("minecraft.entities.loaded");
        boolean entityTypesEnabled = collector.acceptsPrefix("minecraft.entities.type.");
        if (worldCountEnabled || totalChunksEnabled || totalEntitiesEnabled || entityTypesEnabled
                || collector.acceptsPrefix("minecraft.world.")) {
            long worldCount = 0;
            long chunkCount = 0;
            long entityCount = 0;
            Map<String, Long> entityTypes = new TreeMap<>();
            for (ServerWorld world : server.getWorlds()) {
                worldCount++;
                String worldId = MetricNames.identifier(world.getRegistryKey().getValue().toString());
                String prefix = "minecraft.world." + worldId + ".";
                boolean worldChunks = wants(prefix + "chunks.loaded");
                boolean worldEntities = wants(prefix + "entities.loaded");
                if (wants(prefix + "players.online")) {
                    put(values, prefix + "players.online", world.getPlayers().size());
                }
                if (totalChunksEnabled || worldChunks) {
                    int count = world.getChunkManager().getLoadedChunkCount();
                    if (totalChunksEnabled) chunkCount += count;
                    if (worldChunks) put(values, prefix + "chunks.loaded", count);
                }
                if (totalEntitiesEnabled || worldEntities || entityTypesEnabled) {
                    long count = 0;
                    for (Entity entity : world.iterateEntities()) {
                        count++;
                        if (entityTypesEnabled) {
                            String type = MetricNames.identifier(
                                    Registries.ENTITY_TYPE.getId(entity.getType()).toString());
                            entityTypes.merge(type, 1L, Long::sum);
                        }
                    }
                    if (totalEntitiesEnabled) entityCount += count;
                    if (worldEntities) put(values, prefix + "entities.loaded", count);
                }
            }
            if (worldCountEnabled) put(values, "minecraft.worlds.loaded", worldCount);
            if (totalChunksEnabled) put(values, "minecraft.chunks.loaded", chunkCount);
            if (totalEntitiesEnabled) put(values, "minecraft.entities.loaded", entityCount);
            entityTypes.forEach((type, count) -> put(values, "minecraft.entities.type." + type + ".loaded", count));
        }
        put(values, "minecraft.chunks.loads", chunksLoaded.sum());
        put(values, "minecraft.chunks.unloads", chunksUnloaded.sum());
        put(values, "minecraft.tick.observed_tps", tracker.observedTps());
        latest.set(Map.copyOf(values));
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

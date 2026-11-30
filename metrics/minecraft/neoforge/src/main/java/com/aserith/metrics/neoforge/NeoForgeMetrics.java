package com.aserith.metrics.neoforge;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.TickTracker;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod("aserithmetrics")
public final class NeoForgeMetrics {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final TickTracker tracker = new TickTracker();
    private Collector collector;

    public NeoForgeMetrics() {
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        try {
            collector = Collector.start(Paths.get(".").toAbsolutePath().normalize(),
                    "neoforge", server.getServerVersion(),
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

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (collector != null && tracker.tick(collector.intervalSeconds())) snapshot(event.getServer());
    }

    private void snapshot(MinecraftServer server) {
        Map<String, Number> values = new TreeMap<>();
        put(values, "minecraft.players.online", server.getPlayerCount());
        put(values, "minecraft.players.capacity", server.getMaxPlayers());
        if (collector.accepts("minecraft.view_distance_chunks"))
            put(values, "minecraft.view_distance_chunks", server.getPlayerList().getViewDistance());
        if (collector.accepts("minecraft.simulation_distance_chunks"))
            put(values, "minecraft.simulation_distance_chunks", server.getPlayerList().getSimulationDistance());
        boolean countWorlds = collector.accepts("minecraft.worlds.loaded");
        boolean countChunks = collector.accepts("minecraft.chunks.loaded");
        boolean countChunkTasks = collector.accepts("minecraft.chunks.pending_tasks");
        boolean countTickingChunks = collector.accepts("minecraft.chunks.ticking_generated");
        boolean countEntities = collector.accepts("minecraft.entities.loaded");
        boolean countEntityTypes = collector.acceptsPrefix("minecraft.entities.type.");
        if (countWorlds || countChunks || countChunkTasks || countTickingChunks || countEntities
                || countEntityTypes || collector.acceptsPrefix("minecraft.world.")) {
            long worlds = 0, chunks = 0, pendingChunkTasks = 0, tickingChunks = 0, entities = 0;
            Map<String, Long> entityTypes = new TreeMap<>();
            for (ServerLevel level : server.getAllLevels()) {
                worlds++;
                String prefix = "minecraft.world." + MetricNames.identifier(level.dimension().location().toString()) + ".";
                if (collector.accepts(prefix + "players.online"))
                    put(values, prefix + "players.online", level.players().size());
                boolean worldChunks = collector.accepts(prefix + "chunks.loaded");
                boolean worldChunkTasks = collector.accepts(prefix + "chunks.pending_tasks");
                boolean worldTickingChunks = collector.accepts(prefix + "chunks.ticking_generated");
                boolean worldEntities = collector.accepts(prefix + "entities.loaded");
                if (countChunks || worldChunks) {
                    long count = level.getChunkSource().getLoadedChunksCount();
                    if (countChunks) chunks += count;
                    if (worldChunks) put(values, prefix + "chunks.loaded", count);
                }
                if (countChunkTasks || worldChunkTasks) {
                    long count = level.getChunkSource().getPendingTasksCount();
                    if (countChunkTasks) pendingChunkTasks += count;
                    if (worldChunkTasks) put(values, prefix + "chunks.pending_tasks", count);
                }
                if (countTickingChunks || worldTickingChunks) {
                    long count = level.getChunkSource().getTickingGenerated();
                    if (countTickingChunks) tickingChunks += count;
                    if (worldTickingChunks) put(values, prefix + "chunks.ticking_generated", count);
                }
                if (countEntities || worldEntities || countEntityTypes) {
                    long count = 0;
                    for (Entity entity : level.getAllEntities()) {
                        count++;
                        if (countEntityTypes) {
                            String type = MetricNames.identifier(
                                    BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
                            entityTypes.merge(type, 1L, Long::sum);
                        }
                    }
                    if (countEntities) entities += count;
                    if (worldEntities) put(values, prefix + "entities.loaded", count);
                }
            }
            if (countWorlds) put(values, "minecraft.worlds.loaded", worlds);
            if (countChunks) put(values, "minecraft.chunks.loaded", chunks);
            if (countChunkTasks) put(values, "minecraft.chunks.pending_tasks", pendingChunkTasks);
            if (countTickingChunks) put(values, "minecraft.chunks.ticking_generated", tickingChunks);
            if (countEntities) put(values, "minecraft.entities.loaded", entities);
            entityTypes.forEach((type, count) -> put(values, "minecraft.entities.type." + type + ".loaded", count));
        }
        put(values, "minecraft.tick.observed_tps", tracker.observedTps());
        latest.set(Map.copyOf(values));
    }

    private void put(Map<String, Number> values, String name, Number value) {
        if (value != null && collector.accepts(name)) values.put(name, value);
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        if (collector != null) collector.close();
        collector = null;
    }
}

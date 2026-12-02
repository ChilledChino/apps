package com.aserith.metrics.sponge;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import com.google.inject.Inject;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import net.kyori.adventure.text.Component;
import org.spongepowered.api.block.entity.BlockEntity;
import org.spongepowered.api.command.Command;
import org.spongepowered.api.command.CommandResult;
import org.spongepowered.api.event.lifecycle.RegisterCommandEvent;
import org.spongepowered.api.entity.Entity;
import org.spongepowered.api.registry.RegistryTypes;
import org.apache.logging.log4j.Logger;
import org.spongepowered.api.Server;
import org.spongepowered.api.event.Listener;
import org.spongepowered.api.event.lifecycle.StartedEngineEvent;
import org.spongepowered.api.event.lifecycle.StoppingEngineEvent;
import org.spongepowered.api.event.network.ServerSideConnectionEvent;
import org.spongepowered.api.event.world.SaveWorldEvent;
import org.spongepowered.api.event.world.chunk.ChunkEvent;
import org.spongepowered.api.scheduler.ScheduledTask;
import org.spongepowered.api.scheduler.Task;
import org.spongepowered.plugin.PluginContainer;
import org.spongepowered.plugin.builtin.jvm.Plugin;

@Plugin("aserithmetrics")
public final class SpongeMetrics {
    private final PluginContainer plugin;
    private final Logger logger;
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final AtomicLong joins = new AtomicLong();
    private final AtomicLong quits = new AtomicLong();
    private final AtomicLong chunkLoads = new AtomicLong();
    private final AtomicLong chunkUnloads = new AtomicLong();
    private final AtomicLong chunksGenerated = new AtomicLong();
    private final AtomicLong worldSaves = new AtomicLong();
    private Collector collector;
    private ScheduledTask snapshotTask;
    private Server server;

    @Listener
    public void registerCommands(RegisterCommandEvent<Command.Parameterized> event) {
        String permission = "aserithmetrics.admin";
        Command.Parameterized reload = Command.builder().permission(permission).executor(context -> {
            context.sendMessage(Component.text(reload()));
            return CommandResult.success();
        }).build();
        Command.Parameterized status = Command.builder().permission(permission).executor(context -> {
            for (String line : status().split("\n")) context.sendMessage(Component.text(line));
            return CommandResult.success();
        }).build();
        event.register(plugin, Command.builder().permission(permission)
                .addChild(reload, "reload").addChild(status, "status").build(), "aserith");
    }

    @Inject
    public SpongeMetrics(PluginContainer plugin, Logger logger) {
        this.plugin = plugin;
        this.logger = logger;
    }

    @Listener
    public void onServerStarted(StartedEngineEvent<Server> event) {
        Server server = event.engine();
        this.server = server;
        try {
            collector = Collector.open(Paths.get(".").toAbsolutePath().normalize(), "sponge",
                    sample -> latest.get().forEach((name, value) -> sample.add(name, () -> value)),
                    logger::warn);
        } catch (IOException invalid) {
            logger.warn(invalid.getMessage());
            return;
        }
        updateSnapshotTask();
    }

    private void updateSnapshotTask() {
        if (snapshotTask != null) snapshotTask.cancel();
        snapshotTask = null;
        if (collector == null || server == null || !collector.isEnabled()) return;
        snapshot(server);
        snapshotTask = server.scheduler().submit(Task.builder().plugin(plugin)
                .execute(() -> { if (collector.isEnabled()) snapshot(server); })
                .interval(collector.intervalSeconds(), java.util.concurrent.TimeUnit.SECONDS).build());
    }

    private String reload() {
        if (collector == null) return "Metrics collector is not ready.";
        String result = collector.reload();
        updateSnapshotTask();
        return result;
    }

    private String status() {
        return collector == null ? "Metrics collector is not ready." : collector.status();
    }

    private void snapshot(Server server) {
        Map<String, Number> values = new TreeMap<>();
        put(values, "minecraft.players.online", server.onlinePlayers().size());
        put(values, "minecraft.players.capacity", server.maxPlayers());
        put(values, "minecraft.plugins.loaded", org.spongepowered.api.Sponge.pluginManager().plugins().size());
        put(values, "minecraft.players.joins", joins.get());
        put(values, "minecraft.players.quits", quits.get());
        boolean countWorlds = collector.accepts("minecraft.worlds.loaded");
        boolean countChunks = collector.accepts("minecraft.chunks.loaded");
        boolean countEntities = collector.accepts("minecraft.entities.loaded");
        boolean countEntityTypes = collector.acceptsPrefix("minecraft.entities.type.");
        boolean countBlockEntities = collector.accepts("minecraft.block_entities.loaded");
        boolean countBlockEntityTypes = collector.acceptsPrefix("minecraft.block_entities.type.");
        if (countWorlds || countChunks || countEntities || countEntityTypes || countBlockEntities
                || countBlockEntityTypes || collector.acceptsPrefix("minecraft.world.")) {
            long worlds = 0;
            long chunks = 0;
            long entities = 0;
            long blockEntities = 0;
            Map<String, Long> entityTypes = new TreeMap<>();
            Map<String, Long> blockEntityTypes = new TreeMap<>();
            for (org.spongepowered.api.world.server.ServerWorld world : server.worldManager().worlds()) {
                worlds++;
                String prefix = "minecraft.world." + MetricNames.identifier(world.key().asString()) + ".";
                if (collector.accepts(prefix + "players.online"))
                    put(values, prefix + "players.online", world.players().size());
                boolean worldChunks = collector.accepts(prefix + "chunks.loaded");
                boolean worldEntities = collector.accepts(prefix + "entities.loaded");
                boolean worldBlockEntities = collector.accepts(prefix + "block_entities.loaded");
                if (countChunks || worldChunks) {
                    long count = 0;
                    for (Object ignored : world.loadedChunks()) count++;
                    if (countChunks) chunks += count;
                    if (worldChunks) put(values, prefix + "chunks.loaded", count);
                }
                if (countEntities || worldEntities || countEntityTypes) {
                    long count = 0;
                    if (countEntityTypes) {
                        for (Entity entity : world.entities()) {
                            count++;
                            String type = MetricNames.identifier(entity.type().key(RegistryTypes.ENTITY_TYPE).asString());
                            entityTypes.merge(type, 1L, Long::sum);
                        }
                    } else {
                        count = world.entities().size();
                    }
                    if (countEntities) entities += count;
                    if (worldEntities) put(values, prefix + "entities.loaded", count);
                }
                if (countBlockEntities || worldBlockEntities || countBlockEntityTypes) {
                    long count = 0;
                    for (Object loadedChunk : world.loadedChunks()) {
                        org.spongepowered.api.world.chunk.WorldChunk chunk =
                                (org.spongepowered.api.world.chunk.WorldChunk) loadedChunk;
                        for (BlockEntity blockEntity : chunk.blockEntities()) {
                            count++;
                            if (countBlockEntityTypes) {
                                String type = MetricNames.identifier(
                                        blockEntity.type().key(RegistryTypes.BLOCK_ENTITY_TYPE).asString());
                                blockEntityTypes.merge(type, 1L, Long::sum);
                            }
                        }
                    }
                    if (countBlockEntities) blockEntities += count;
                    if (worldBlockEntities) put(values, prefix + "block_entities.loaded", count);
                }
            }
            if (countWorlds) put(values, "minecraft.worlds.loaded", worlds);
            if (countChunks) put(values, "minecraft.chunks.loaded", chunks);
            if (countEntities) put(values, "minecraft.entities.loaded", entities);
            if (countBlockEntities) put(values, "minecraft.block_entities.loaded", blockEntities);
            entityTypes.forEach((type, count) -> put(values, "minecraft.entities.type." + type + ".loaded", count));
            blockEntityTypes.forEach((type, count) ->
                    put(values, "minecraft.block_entities.type." + type + ".loaded", count));
        }
        put(values, "minecraft.chunks.loads", chunkLoads.get());
        put(values, "minecraft.chunks.unloads", chunkUnloads.get());
        put(values, "minecraft.chunks.generated", chunksGenerated.get());
        put(values, "minecraft.saves.world_events", worldSaves.get());
        put(values, "minecraft.tick.native_tps", server.ticksPerSecond());
        put(values, "minecraft.tick.native_mean_ms", server.averageTickTime());
        latest.set(Map.copyOf(values));
    }

    private void put(Map<String, Number> values, String name, Number value) {
        if (collector.accepts(name)) values.put(name, value);
    }

    @Listener
    public void onJoin(ServerSideConnectionEvent.Join event) { joins.incrementAndGet(); }

    @Listener
    public void onLeave(ServerSideConnectionEvent.Leave event) { quits.incrementAndGet(); }

    @Listener
    public void onChunkLoad(ChunkEvent.Load event) { chunkLoads.incrementAndGet(); }

    @Listener
    public void onChunkUnload(ChunkEvent.Unload event) { chunkUnloads.incrementAndGet(); }

    @Listener
    public void onChunkGenerated(ChunkEvent.Generated event) { chunksGenerated.incrementAndGet(); }

    @Listener
    public void onWorldSaved(SaveWorldEvent.Post event) { worldSaves.incrementAndGet(); }

    @Listener
    public void onServerStopping(StoppingEngineEvent<Server> event) {
        if (snapshotTask != null) snapshotTask.cancel();
        if (collector != null) collector.close();
        collector = null;
        server = null;
    }
}

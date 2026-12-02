package com.aserith.metrics.forge;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import com.mojang.brigadier.context.CommandContext;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.TickTracker;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod("aserithmetrics")
public final class ForgeMetrics {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final TickTracker tracker = new TickTracker();
    private Collector collector;
    private MinecraftServer server;

    public ForgeMetrics() {
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        this.server = server;
        if (collector == null) openCollector();
        if (collector == null || !collector.isEnabled()) return;
        tracker.reset(collector.intervalSeconds());
        snapshot(server);
    }

    private void openCollector() {
        try {
            collector = Collector.open(Paths.get(".").toAbsolutePath().normalize(), "forge",
                    sample -> latest.get().forEach((name, value) -> sample.add(name, () -> value)),
                    message -> System.err.println("[Aserith Metrics] " + message));
        } catch (IOException invalid) {
            System.err.println("[Aserith Metrics] " + invalid.getMessage());
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aserith")
                .requires(source -> source.hasPermission(Commands.LEVEL_ADMINS))
                .then(Commands.literal("reload").executes(context -> command(context, true)))
                .then(Commands.literal("status").executes(context -> command(context, false))));
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || collector == null || !collector.isEnabled()) return;
        if (tracker.tick(collector.intervalSeconds())) snapshot(event.getServer());
    }

    private int command(CommandContext<CommandSourceStack> context, boolean reload) {
        Collector current = collector;
        String response = current == null ? "Metrics collector is not ready."
                : reload ? current.reload() : current.status();
        if (current != null && reload && response.startsWith("Reloaded:") && current.isEnabled()) {
            tracker.reset(current.intervalSeconds());
            if (server != null) snapshot(server);
        }
        CommandSourceStack source = context.getSource();
        for (String line : response.split("\n"))
            source.sendSuccess(() -> Component.literal(line), false);
        return 1;
    }

    private void snapshot(MinecraftServer server) {
        Map<String, Number> values = new TreeMap<>();
        add(values, "minecraft.players.online", server.getPlayerCount());
        add(values, "minecraft.players.capacity", server.getMaxPlayers());
        if (collector.accepts("minecraft.view_distance_chunks"))
            add(values, "minecraft.view_distance_chunks", server.getPlayerList().getViewDistance());
        if (collector.accepts("minecraft.simulation_distance_chunks"))
            add(values, "minecraft.simulation_distance_chunks", server.getPlayerList().getSimulationDistance());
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
                    add(values, prefix + "players.online", level.players().size());
                boolean worldChunks = collector.accepts(prefix + "chunks.loaded");
                boolean worldChunkTasks = collector.accepts(prefix + "chunks.pending_tasks");
                boolean worldTickingChunks = collector.accepts(prefix + "chunks.ticking_generated");
                boolean worldEntities = collector.accepts(prefix + "entities.loaded");
                if (countChunks || worldChunks) {
                    long count = level.getChunkSource().getLoadedChunksCount();
                    if (countChunks) chunks += count;
                    if (worldChunks) add(values, prefix + "chunks.loaded", count);
                }
                if (countChunkTasks || worldChunkTasks) {
                    long count = level.getChunkSource().getPendingTasksCount();
                    if (countChunkTasks) pendingChunkTasks += count;
                    if (worldChunkTasks) add(values, prefix + "chunks.pending_tasks", count);
                }
                if (countTickingChunks || worldTickingChunks) {
                    long count = level.getChunkSource().getTickingGenerated();
                    if (countTickingChunks) tickingChunks += count;
                    if (worldTickingChunks) add(values, prefix + "chunks.ticking_generated", count);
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
                    if (worldEntities) add(values, prefix + "entities.loaded", count);
                }
            }
            if (countWorlds) add(values, "minecraft.worlds.loaded", worlds);
            if (countChunks) add(values, "minecraft.chunks.loaded", chunks);
            if (countChunkTasks) add(values, "minecraft.chunks.pending_tasks", pendingChunkTasks);
            if (countTickingChunks) add(values, "minecraft.chunks.ticking_generated", tickingChunks);
            if (countEntities) add(values, "minecraft.entities.loaded", entities);
            entityTypes.forEach((type, count) -> add(values, "minecraft.entities.type." + type + ".loaded", count));
        }
        add(values, "minecraft.tick.observed_tps", tracker.observedTps());
        add(values, "minecraft.tick.native_mean_ms", server.getAverageTickTime());
        latest.set(Map.copyOf(values));
    }

    private void add(Map<String, Number> values, String name, Number value) {
        if (value != null && collector.accepts(name)) values.put(name, value);
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        if (collector != null) collector.close();
        collector = null;
        server = null;
    }
}

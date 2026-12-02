package com.aserith.metrics.neoforge26;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import com.mojang.brigadier.context.CommandContext;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.Reflect;
import com.aserith.metrics.TickTracker;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod("aserithmetrics")
public final class NeoForge26Metrics {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final AtomicLong joins = new AtomicLong();
    private final AtomicLong quits = new AtomicLong();
    private final AtomicLong chunkLoads = new AtomicLong();
    private final AtomicLong chunkUnloads = new AtomicLong();
    private final TickTracker tracker = new TickTracker();
    private Collector collector;
    private MinecraftServer server;

    public NeoForge26Metrics() {
        NeoForge.EVENT_BUS.register(this);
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
            collector = Collector.open(Paths.get(".").toAbsolutePath().normalize(), "neoforge",
                    sample -> latest.get().forEach((name, value) -> sample.add(name, () -> value)),
                    message -> System.err.println("[Aserith Metrics] " + message));
        } catch (IOException invalid) {
            System.err.println("[Aserith Metrics] " + invalid.getMessage());
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aserith")
                .requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
                .then(Commands.literal("reload").executes(context -> command(context, true)))
                .then(Commands.literal("status").executes(context -> command(context, false))));
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (collector != null && collector.isEnabled() && tracker.tick(collector.intervalSeconds()))
            snapshot(event.getServer());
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

    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (Reflect.call(event, "getEntity") instanceof ServerPlayer) joins.incrementAndGet();
    }

    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (Reflect.call(event, "getEntity") instanceof ServerPlayer) quits.incrementAndGet();
    }

    @SubscribeEvent
    public void onChunkLoad(ChunkEvent.Load event) {
        if (!isClientLevelEvent(event)) chunkLoads.incrementAndGet();
    }

    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (!isClientLevelEvent(event)) chunkUnloads.incrementAndGet();
    }

    private static boolean isClientLevelEvent(Object event) {
        return Boolean.TRUE.equals(Reflect.call(Reflect.call(event, "getLevel"), "isClientSide"));
    }

    private void snapshot(MinecraftServer server) {
        Map<String, Number> values = new TreeMap<>();
        put(values, "minecraft.players.online", server.getPlayerCount());
        put(values, "minecraft.players.capacity", server.getMaxPlayers());
        put(values, "minecraft.players.joins", joins.get());
        put(values, "minecraft.players.quits", quits.get());
        Object playerList = Reflect.call(server, "getPlayerList");
        if (wants("minecraft.view_distance_chunks"))
            put(values, "minecraft.view_distance_chunks", Reflect.number(playerList, "getViewDistance"));
        if (wants("minecraft.simulation_distance_chunks"))
            put(values, "minecraft.simulation_distance_chunks", Reflect.number(playerList, "getSimulationDistance"));

        boolean countWorlds = wants("minecraft.worlds.loaded");
        boolean countChunks = wants("minecraft.chunks.loaded");
        boolean countChunkTasks = wants("minecraft.chunks.pending_tasks");
        boolean countTickingChunks = wants("minecraft.chunks.ticking_generated");
        boolean countEntities = wants("minecraft.entities.loaded");
        boolean countEntityTypes = collector.acceptsPrefix("minecraft.entities.type.");
        if (countWorlds || countChunks || countChunkTasks || countTickingChunks || countEntities
                || countEntityTypes || collector.acceptsPrefix("minecraft.world.")) {
            long worldCount = 0, chunkCount = 0, entityCount = 0;
            long pendingChunkTasks = 0, tickingChunks = 0;
            boolean entityCountAvailable = true;
            boolean pendingChunkTasksAvailable = true, tickingChunksAvailable = true;
            Map<String, Long> entityTypes = new TreeMap<>();
            Iterable<?> worlds = Reflect.iterable(Reflect.call(server, "getAllLevels"));
            if (worlds != null) {
                for (Object world : worlds) {
                    worldCount++;
                    Object location = Reflect.call(Reflect.call(world, "dimension"), "location", "identifier");
                    String worldId = MetricNames.identifier(location == null ? "world_" + worldCount : location.toString());
                    String prefix = "minecraft.world." + worldId + ".";
                    boolean worldChunks = wants(prefix + "chunks.loaded");
                    boolean worldChunkTasks = wants(prefix + "chunks.pending_tasks");
                    boolean worldTickingChunks = wants(prefix + "chunks.ticking_generated");
                    boolean worldEntities = wants(prefix + "entities.loaded");

                    if (wants(prefix + "players.online")) {
                        Iterable<?> players = Reflect.iterable(Reflect.call(world, "players", "getPlayers"));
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
                                    Object type = Reflect.call(entity, "getType");
                                    if (type instanceof EntityType<?>) {
                                        String typeId = BuiltInRegistries.ENTITY_TYPE
                                                .getKey((EntityType<?>) type).toString();
                                        entityTypes.merge(MetricNames.identifier(typeId), 1L, Long::sum);
                                    }
                                }
                            }
                            if (countEntities) entityCount += count;
                            if (worldEntities) put(values, prefix + "entities.loaded", count);
                        }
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

        put(values, "minecraft.chunks.loads", chunkLoads.get());
        put(values, "minecraft.chunks.unloads", chunkUnloads.get());
        put(values, "minecraft.tick.observed_tps", tracker.observedTps());
        if (wants("minecraft.tick.native_mean_ms"))
            put(values, "minecraft.tick.native_mean_ms", Reflect.number(server, "getAverageTickTime"));
        latest.set(Map.copyOf(values));
    }

    private boolean wants(String metric) {
        return collector != null && collector.accepts(metric);
    }

    private void put(Map<String, Number> values, String metric, Number value) {
        if (value != null && wants(metric)) values.put(metric, value);
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        if (collector != null) collector.close();
        collector = null;
        server = null;
    }
}

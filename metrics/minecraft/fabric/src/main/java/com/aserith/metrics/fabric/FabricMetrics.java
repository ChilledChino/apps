package com.aserith.metrics.fabric;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import com.mojang.brigadier.context.CommandContext;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.TickTracker;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.Entity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;

public final class FabricMetrics implements ModInitializer {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final LongAdder joins = new LongAdder();
    private final LongAdder quits = new LongAdder();
    private final LongAdder chunksLoaded = new LongAdder();
    private final LongAdder chunksUnloaded = new LongAdder();
    private final TickTracker tracker = new TickTracker();
    private Collector collector;
    private MinecraftServer server;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("aserith")
                        .requires(FabricMetrics::hasAdminPermission)
                        .then(CommandManager.literal("reload").executes(context -> command(context, true)))
                        .then(CommandManager.literal("status").executes(context -> command(context, false)))));
        ServerLifecycleEvents.SERVER_STARTED.register(this::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stop());
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> chunksLoaded.increment());
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> chunksUnloaded.increment());
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> joins.increment());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> quits.increment());
    }

    private void start(MinecraftServer server) {
        this.server = server;
        if (collector == null) openCollector();
        if (collector == null || !collector.isEnabled()) return;
        tracker.reset(collector.intervalSeconds());
        snapshot(server);
    }

    private void openCollector() {
        try {
            // FabricLoader#getGameDir avoids MinecraftServer#getRunDirectory (File in 1.20, Path in 1.21).
            collector = Collector.open(FabricLoader.getInstance().getGameDir(), "fabric",
                    sample -> latest.get().forEach((name, value) -> sample.add(name, () -> value)),
                    message -> System.err.println("[Aserith Metrics] " + message));
        } catch (IOException invalid) {
            System.err.println("[Aserith Metrics] " + invalid.getMessage());
        }
    }

    private void tick(MinecraftServer server) {
        if (collector != null && collector.isEnabled() && tracker.tick(collector.intervalSeconds())) snapshot(server);
    }

    private int command(CommandContext<ServerCommandSource> context, boolean reload) {
        Collector current = collector;
        String response = current == null ? "Metrics collector is not ready."
                : reload ? current.reload() : current.status();
        if (current != null && reload && response.startsWith("Reloaded:") && current.isEnabled()) {
            tracker.reset(current.intervalSeconds());
            if (server != null) snapshot(server);
        }
        ServerCommandSource source = context.getSource();
        for (String line : response.split("\n"))
            source.sendFeedback(() -> Text.literal(line), false);
        return 1;
    }

    private static boolean hasAdminPermission(ServerCommandSource source) {
        if (source.getEntity() == null) return true;
        var resolver = FabricLoader.getInstance().getMappingResolver();
        try {
            String legacyName;
            if ("intermediary".equals(resolver.getCurrentRuntimeNamespace())) {
                legacyName = "method_9259";
            } else {
                if (!resolver.getNamespaces().contains("named")) return false;
                legacyName = resolver.mapMethodName("named", "net/minecraft/server/command/ServerCommandSource",
                        "hasPermissionLevel", "(I)Z");
            }
            Method legacyCheck = ServerCommandSource.class.getMethod(legacyName, int.class);
            return Boolean.TRUE.equals(legacyCheck.invoke(source, 2));
        } catch (NoSuchMethodException | IllegalArgumentException removedIn12111) {
            try {
                boolean intermediary = "intermediary".equals(resolver.getCurrentRuntimeNamespace());
                String predicateClass = "net.minecraft.command.permission.PermissionPredicate";
                Class<?> predicateType = Class.forName(intermediary ? "net.minecraft.class_12096"
                        : resolver.mapClassName("named", predicateClass));
                String sourceOwner = intermediary ? "net/minecraft/class_12097"
                        : "net/minecraft/command/permission/PermissionSource";
                String permissionsName = intermediary ? "method_75037"
                        : resolver.mapMethodName("named", sourceOwner, "getPermissions",
                                "()Lnet/minecraft/command/permission/PermissionPredicate;");
                Class<?> permissionSourceType = Class.forName(intermediary ? "net.minecraft.class_12097"
                        : resolver.mapClassName("named", "net.minecraft.command.permission.PermissionSource"));
                Object permissions = permissionSourceType.getMethod(permissionsName).invoke(source);
                String checkName = intermediary ? "field_31839"
                        : resolver.mapFieldName("named", "net/minecraft/server/command/CommandManager",
                                "GAMEMASTERS_CHECK", "Lnet/minecraft/command/permission/PermissionCheck;");
                Object check = CommandManager.class.getField(checkName).get(null);
                Class<?> checkType = Class.forName(intermediary ? "net.minecraft.class_12090"
                        : resolver.mapClassName("named", "net.minecraft.command.permission.PermissionCheck"));
                String allowsName = intermediary ? "method_75022"
                        : resolver.mapMethodName("named", "net/minecraft/command/permission/PermissionCheck",
                                "allows", "(Lnet/minecraft/command/permission/PermissionPredicate;)Z");
                Method allows = checkType.getMethod(allowsName, predicateType);
                return Boolean.TRUE.equals(allows.invoke(check, permissions));
            } catch (ReflectiveOperationException unavailable) {
                return false;
            }
        } catch (ReflectiveOperationException unavailable) {
            return false;
        }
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
        server = null;
    }
}

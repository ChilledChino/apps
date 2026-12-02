package com.aserith.metrics.bukkit;

import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import com.aserith.metrics.Reflect;
import com.aserith.metrics.TickTracker;
import java.io.IOException;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class BukkitMetrics extends JavaPlugin implements Listener, CommandExecutor {
    private final TickTracker tracker = new TickTracker();
    private Collector collector;
    private BukkitTask tickTask;
    private long joins, quits, loads, unloads, generated, saves;

    @Override
    public void onEnable() {
        getCommand("aserith").setExecutor(this);
        try {
            collector = Collector.open(getServer().getWorldContainer().toPath(), getServer().getName(), sample -> {
                        Future<Void> future = getServer().getScheduler().callSyncMethod(this, () -> {
                            read(sample);
                            return null;
                        });
                        try { future.get(2, TimeUnit.SECONDS); }
                        finally { future.cancel(false); }
                    }, getLogger()::warning);
            getServer().getPluginManager().registerEvents(this, this);
            tickTask = getServer().getScheduler().runTaskTimer(this, tracker::recordTick, 1L, 1L);
        } catch (IOException invalid) {
            getLogger().warning(invalid.getMessage());
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) {
            sender.sendMessage("Usage: /aserith <reload|status>");
            return true;
        }
        String response;
        if (collector == null) response = "Metrics collector is not ready.";
        else if (args[0].equalsIgnoreCase("reload")) response = collector.reload();
        else if (args[0].equalsIgnoreCase("status")) response = collector.status();
        else response = "Usage: /aserith <reload|status>";
        for (String line : response.split("\n")) sender.sendMessage(line);
        return true;
    }

    private void read(Collector.Sample s) {
        Collection<? extends Player> players = getServer().getOnlinePlayers();
        s.add("minecraft.players.online", players::size);
        s.add("minecraft.players.capacity", getServer()::getMaxPlayers);
        s.add("minecraft.plugins.loaded", () -> getServer().getPluginManager().getPlugins().length);
        s.add("minecraft.players.joins", () -> joins);
        s.add("minecraft.players.quits", () -> quits);
        boolean meanPing = s.accepts("minecraft.players.ping_mean_ms");
        boolean maxPing = s.accepts("minecraft.players.ping_max_ms");
        if (meanPing || maxPing) {
            double total = 0;
            int count = 0;
            int maximum = -1;
            for (Player player : players) {
                Number ping = Reflect.number(player, "getPing");
                if (ping != null && ping.intValue() >= 0) {
                    int milliseconds = ping.intValue();
                    total += milliseconds;
                    maximum = Math.max(maximum, milliseconds);
                    count++;
                }
            }
            if (count > 0) {
                final double average = total / count;
                final int maximumPing = maximum;
                if (meanPing) s.add("minecraft.players.ping_mean_ms", () -> average);
                if (maxPing) s.add("minecraft.players.ping_max_ms", () -> maximumPing);
            }
        }
        Collection<World> worlds = getServer().getWorlds();
        s.add("minecraft.worlds.loaded", worlds::size);
        boolean totalChunks = s.accepts("minecraft.chunks.loaded");
        boolean totalEntities = s.accepts("minecraft.entities.loaded");
        boolean entityTypesEnabled = s.acceptsPrefix("minecraft.entities.type.");
        boolean totalBlockEntities = s.accepts("minecraft.block_entities.loaded");
        boolean blockEntityTypesEnabled = s.acceptsPrefix("minecraft.block_entities.type.");
        long chunks = 0;
        long entities = 0;
        long blockEntities = 0;
        Map<String, Long> entityTypes = new TreeMap<>();
        Map<String, Long> blockEntityTypes = new TreeMap<>();
        for (World world : worlds) {
            String worldId = MetricNames.identifier(world.getName()) + "_"
                    + world.getUID().toString().replace("-", "");
            String prefix = "minecraft.world." + worldId + ".";
            boolean worldChunksEnabled = s.accepts(prefix + "chunks.loaded");
            boolean worldBlockEntitiesEnabled = s.accepts(prefix + "block_entities.loaded");
            Chunk[] loadedChunks = totalChunks || worldChunksEnabled || totalBlockEntities || worldBlockEntitiesEnabled
                    || blockEntityTypesEnabled ? world.getLoadedChunks() : null;
            if (s.accepts(prefix + "players.online")) {
                int count = world.getPlayers().size();
                s.add(prefix + "players.online", () -> count);
            }
            if (totalChunks || worldChunksEnabled) {
                int count = loadedChunks.length;
                if (totalChunks) chunks += count;
                s.add(prefix + "chunks.loaded", () -> count);
            }
            if (totalEntities || s.accepts(prefix + "entities.loaded") || entityTypesEnabled) {
                Number nativeCount = entityTypesEnabled ? null : Reflect.number(world, "getEntityCount");
                long scannedCount = 0;
                if (nativeCount == null || entityTypesEnabled) {
                    for (Entity entity : world.getEntities()) {
                        scannedCount++;
                        if (entityTypesEnabled) {
                            String type = MetricNames.identifier(entity.getType().name());
                            entityTypes.merge(type, 1L, Long::sum);
                        }
                    }
                }
                long count = nativeCount == null ? scannedCount : nativeCount.longValue();
                if (totalEntities) entities += count;
                s.add(prefix + "entities.loaded", () -> count);
            }
            if (totalBlockEntities || worldBlockEntitiesEnabled || blockEntityTypesEnabled) {
                long count = 0;
                for (Chunk chunk : loadedChunks) {
                    for (BlockState blockEntity : chunk.getTileEntities()) {
                        count++;
                        if (blockEntityTypesEnabled) {
                            String type = MetricNames.identifier(blockEntity.getType().name());
                            blockEntityTypes.merge(type, 1L, Long::sum);
                        }
                    }
                }
                if (totalBlockEntities) blockEntities += count;
                if (worldBlockEntitiesEnabled) {
                    long worldBlockEntityCount = count;
                    s.add(prefix + "block_entities.loaded", () -> worldBlockEntityCount);
                }
            }
        }
        if (totalChunks) { long count = chunks; s.add("minecraft.chunks.loaded", () -> count); }
        s.add("minecraft.chunks.loads", () -> loads);
        s.add("minecraft.chunks.unloads", () -> unloads);
        s.add("minecraft.chunks.generated", () -> generated);
        s.add("minecraft.scheduler.tasks.pending", () -> getServer().getScheduler().getPendingTasks().size());
        s.add("minecraft.scheduler.workers.active", () -> getServer().getScheduler().getActiveWorkers().size());
        s.add("minecraft.saves.world_events", () -> saves);
        if (totalEntities) { long count = entities; s.add("minecraft.entities.loaded", () -> count); }
        entityTypes.forEach((type, count) -> s.add("minecraft.entities.type." + type + ".loaded", () -> count));
        if (totalBlockEntities) { long count = blockEntities; s.add("minecraft.block_entities.loaded", () -> count); }
        blockEntityTypes.forEach((type, count) -> s.add("minecraft.block_entities.type." + type + ".loaded", () -> count));
        s.add("minecraft.view_distance_chunks", getServer()::getViewDistance);
        s.add("minecraft.simulation_distance_chunks", () -> Reflect.number(getServer(), "getSimulationDistance"));
        s.add("minecraft.tick.observed_tps", tracker::observedTps);
        s.add("minecraft.tick.native_tps_1m", () -> {
            Object readings = Reflect.call(getServer(), "getTPS");
            return readings instanceof double[] && ((double[]) readings).length > 0 ? ((double[]) readings)[0] : null;
        });
        s.add("minecraft.tick.native_mean_ms", () -> Reflect.number(getServer(), "getAverageTickTime"));
    }

    @EventHandler public void join(PlayerJoinEvent event) { joins++; }
    @EventHandler public void quit(PlayerQuitEvent event) { quits++; }
    @EventHandler public void load(ChunkLoadEvent event) { loads++; if (event.isNewChunk()) generated++; }
    @EventHandler public void unload(ChunkUnloadEvent event) { unloads++; }
    @EventHandler public void save(WorldSaveEvent event) { saves++; }

    @Override
    public void onDisable() {
        if (tickTask != null) tickTask.cancel();
        if (collector != null) collector.close();
    }
}

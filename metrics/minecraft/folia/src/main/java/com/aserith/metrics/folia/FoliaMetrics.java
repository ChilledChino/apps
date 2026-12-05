package com.aserith.metrics.folia;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import com.aserith.metrics.Collector;
import com.aserith.metrics.Reflect;
import com.aserith.metrics.TickTracker;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class FoliaMetrics extends JavaPlugin implements Listener, CommandExecutor {
    private final AtomicReference<Map<String, Number>> latest = new AtomicReference<>(Map.of());
    private final LongAdder joins = new LongAdder();
    private final LongAdder quits = new LongAdder();
    private final LongAdder chunkLoads = new LongAdder();
    private final LongAdder chunkUnloads = new LongAdder();
    private final TickTracker tracker = new TickTracker();
    private Collector collector;
    private ScheduledTask snapshotTask;

    @Override
    public void onEnable() {
        getCommand("aserith").setExecutor(this);
        try {
            collector = Collector.open(Bukkit.getWorldContainer().toPath(), "folia", sample -> latest.get().forEach(
                            (name, value) -> sample.add(name, () -> value)),
                    message -> getLogger().warning(message));
        } catch (IOException invalid) {
            getLogger().warning(invalid.getMessage());
            return;
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        tracker.reset(collector.intervalSeconds());
        if (collector.isEnabled()) snapshot();
        snapshotTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(this,
                task -> { if (collector.isEnabled() && tracker.tick(collector.intervalSeconds())) snapshot(); }, 1L, 1L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) {
            sender.sendMessage("Usage: /aserith <reload|status>");
            return true;
        }
        String response;
        if (collector == null) response = "Metrics collector is not ready.";
        else if (args[0].equalsIgnoreCase("reload")) {
            response = collector.reload();
            if (response.startsWith("Reloaded:") && collector.isEnabled()) {
                tracker.reset(collector.intervalSeconds());
                snapshot();
            }
        } else if (args[0].equalsIgnoreCase("status")) response = collector.status();
        else response = "Usage: /aserith <reload|status>";
        for (String line : response.split("\n")) sender.sendMessage(line);
        return true;
    }

    private void snapshot() {
        Map<String, Number> values = new TreeMap<>();
        put(values, "minecraft.players.online", Bukkit.getOnlinePlayers().size());
        put(values, "minecraft.players.capacity", Bukkit.getMaxPlayers());
        put(values, "minecraft.plugins.loaded", Bukkit.getPluginManager().getPlugins().length);
        put(values, "minecraft.players.joins", joins.sum());
        put(values, "minecraft.players.quits", quits.sum());
        put(values, "minecraft.worlds.loaded", Bukkit.getWorlds().size());
        put(values, "minecraft.chunks.loads", chunkLoads.sum());
        put(values, "minecraft.chunks.unloads", chunkUnloads.sum());
        put(values, "minecraft.tick.observed_tps", tracker.observedTps());
        Object server = Bukkit.getServer();
        Object readings = Reflect.call(server, "getTPS");
        Number nativeTps = readings instanceof double[] && ((double[]) readings).length > 0
                ? ((double[]) readings)[0] : null;
        put(values, "minecraft.tick.native_tps_1m", nativeTps);
        put(values, "minecraft.tick.native_mean_ms", Reflect.number(server, "getAverageTickTime"));
        latest.set(Map.copyOf(values));
    }

    private void put(Map<String, Number> values, String name, Number value) {
        if (value != null && collector.accepts(name)) values.put(name, value);
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) { joins.increment(); }
    @EventHandler public void onQuit(PlayerQuitEvent event) { quits.increment(); }
    @EventHandler public void onChunkLoad(ChunkLoadEvent event) { chunkLoads.increment(); }
    @EventHandler public void onChunkUnload(ChunkUnloadEvent event) { chunkUnloads.increment(); }

    @Override
    public void onDisable() {
        if (snapshotTask != null) snapshotTask.cancel();
        if (collector != null) collector.close();
    }
}

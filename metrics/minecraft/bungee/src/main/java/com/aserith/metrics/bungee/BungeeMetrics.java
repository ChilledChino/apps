package com.aserith.metrics.bungee;

import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.event.PlayerDisconnectEvent;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.api.plugin.Command;
import net.md_5.bungee.event.EventHandler;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicLong;

public final class BungeeMetrics extends Plugin implements Listener {
    private final AtomicLong joins = new AtomicLong();
    private final AtomicLong quits = new AtomicLong();
    private Collector collector;

    @Override
    public void onEnable() {
        ProxyServer proxy = ProxyServer.getInstance();
        proxy.getPluginManager().registerListener(this, this);
        try {
            collector = Collector.open(Paths.get(".").toAbsolutePath().normalize(),
                    "bungeecord", sample -> {
                        sample.add("minecraft.players.online", proxy::getOnlineCount);
                        sample.add("minecraft.players.capacity", () -> proxy.getConfig().getPlayerLimit());
                        sample.add("minecraft.plugins.loaded", () -> proxy.getPluginManager().getPlugins().size());
                        boolean meanPing = sample.accepts("minecraft.players.ping_mean_ms");
                        boolean maxPing = sample.accepts("minecraft.players.ping_max_ms");
                        if (meanPing || maxPing) {
                            long total = 0, maximum = -1;
                            int count = 0;
                            for (ProxiedPlayer player : proxy.getPlayers()) {
                                long ping = player.getPing();
                                if (ping >= 0) { total += ping; maximum = Math.max(maximum, ping); count++; }
                            }
                            if (count > 0) {
                                final double average = (double) total / count;
                                final long maximumPing = maximum;
                                if (meanPing) sample.add("minecraft.players.ping_mean_ms", () -> average);
                                if (maxPing) sample.add("minecraft.players.ping_max_ms", () -> maximumPing);
                            }
                        }
                        sample.add("minecraft.players.joins", joins::get);
                        sample.add("minecraft.players.quits", quits::get);
                        sample.add("minecraft.proxy.backends.registered", () -> proxy.getServers().size());
                        if (sample.acceptsPrefix("minecraft.proxy.backend.")) {
                            proxy.getServers().forEach((name, backend) -> {
                                String id = MetricNames.identifier(name);
                                sample.add("minecraft.proxy.backend." + id + ".players.online",
                                        () -> backend.getPlayers().size());
                            });
                        }
                    }, message -> getLogger().warning(message));
        } catch (IOException invalid) {
            getLogger().warning("Aserith Metrics configuration error: " + invalid.getMessage());
        }
        proxy.getPluginManager().registerCommand(this, new Command("aserith", "aserithmetrics.admin") {
            @Override
            public void execute(CommandSender sender, String[] args) {
                String response;
                if (args.length != 1) response = "Usage: /aserith <reload|status>";
                else if (collector == null) response = "Metrics collector is not ready.";
                else if (args[0].equalsIgnoreCase("reload")) response = collector.reload();
                else if (args[0].equalsIgnoreCase("status")) response = collector.status();
                else response = "Usage: /aserith <reload|status>";
                for (String line : response.split("\n")) sender.sendMessage(line);
            }
        });
    }

    @Override
    public void onDisable() {
        if (collector != null) collector.close();
    }

    @EventHandler
    public void onPostLogin(PostLoginEvent event) { joins.incrementAndGet(); }

    @EventHandler
    public void onDisconnect(PlayerDisconnectEvent event) { quits.incrementAndGet(); }
}

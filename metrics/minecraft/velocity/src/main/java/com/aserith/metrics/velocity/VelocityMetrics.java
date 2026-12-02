package com.aserith.metrics.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

@Plugin(id = "aserithmetrics", name = "Aserith Metrics", version = BuildInfo.VERSION)
public final class VelocityMetrics {
    private final ProxyServer server;
    private final Logger logger;
    private final AtomicLong joins = new AtomicLong();
    private final AtomicLong quits = new AtomicLong();
    private Collector collector;

    @Inject
    public VelocityMetrics(ProxyServer server, Logger logger) {
        this.server = server;
        this.logger = logger;
    }

    @Subscribe
    public void initialize(ProxyInitializeEvent event) {
        try {
            collector = Collector.open(Paths.get(".").toAbsolutePath().normalize(),
                    "velocity", sample -> {
                        sample.add("minecraft.players.online", server::getPlayerCount);
                        sample.add("minecraft.players.capacity", () -> server.getConfiguration().getShowMaxPlayers());
                        sample.add("minecraft.plugins.loaded", () -> server.getPluginManager().getPlugins().size());
                        boolean meanPing = sample.accepts("minecraft.players.ping_mean_ms");
                        boolean maxPing = sample.accepts("minecraft.players.ping_max_ms");
                        if (meanPing || maxPing) {
                            long total = 0, maximum = -1;
                            int count = 0;
                            for (Player player : server.getAllPlayers()) {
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
                        sample.add("minecraft.proxy.backends.registered", () -> server.getAllServers().size());
                        if (sample.acceptsPrefix("minecraft.proxy.backend.")) {
                            for (RegisteredServer backend : server.getAllServers()) {
                                String id = MetricNames.identifier(backend.getServerInfo().getName());
                                sample.add("minecraft.proxy.backend." + id + ".players.online",
                                        () -> backend.getPlayersConnected().size());
                            }
                        }
                    }, message -> logger.warn(message));
        } catch (IOException invalid) {
            logger.warn("Aserith Metrics configuration error: {}", invalid.getMessage());
        }
        server.getCommandManager().register(server.getCommandManager().metaBuilder("aserith")
                .plugin(this).build(), new AdminCommand());
    }

    private final class AdminCommand implements SimpleCommand {
        @Override
        public void execute(Invocation invocation) {
            String[] args = invocation.arguments();
            String response;
            if (args.length != 1) response = "Usage: /aserith <reload|status>";
            else if (collector == null) response = "Metrics collector is not ready.";
            else if (args[0].equalsIgnoreCase("reload")) response = collector.reload();
            else if (args[0].equalsIgnoreCase("status")) response = collector.status();
            else response = "Usage: /aserith <reload|status>";
            for (String line : response.split("\n")) invocation.source().sendMessage(Component.text(line));
        }

        @Override
        public boolean hasPermission(Invocation invocation) {
            return !(invocation.source() instanceof Player)
                    || invocation.source().hasPermission("aserithmetrics.admin");
        }

        @Override
        public List<String> suggest(Invocation invocation) {
            return invocation.arguments().length <= 1
                    ? Arrays.asList("reload", "status") : Collections.emptyList();
        }
    }

    @Subscribe
    public void postLogin(PostLoginEvent event) { joins.incrementAndGet(); }

    @Subscribe
    public void disconnect(DisconnectEvent event) { quits.incrementAndGet(); }

    @Subscribe
    public void shutdown(ProxyShutdownEvent event) {
        if (collector != null) collector.close();
    }
}

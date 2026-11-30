package com.aserith.metrics.velocity;

import com.google.inject.Inject;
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
import java.util.concurrent.atomic.AtomicLong;
import com.aserith.metrics.Collector;
import com.aserith.metrics.MetricNames;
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
            collector = Collector.start(Paths.get(".").toAbsolutePath().normalize(),
                    "velocity", server.getVersion().getVersion(), sample -> {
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

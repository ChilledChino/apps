package com.aserith.metrics;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.regex.*;

final class Config {
    private static final Pattern STRING = Pattern.compile("\"([^\"\\\\]*?)\"");
    private static final Pattern TOKEN = Pattern.compile("mtr_[a-f0-9]{48}");
    private static final Pattern ALLOW = Pattern.compile("\\*|[a-z][a-z0-9_.*-]*(\\.\\*)?");
    private static final String GATEWAY_URL_ENV = "ASERITH_GATEWAY_URL";
    private static final List<String> DEFAULT_ALLOW = Collections.unmodifiableList(Arrays.asList(
            "minecraft.players.online",
            "minecraft.players.capacity",
            "minecraft.tick.observed_tps",
            "minecraft.tick.native_tps",
            "minecraft.tick.native_tps_1m",
            "minecraft.tick.native_mean_ms",
            "minecraft.worlds.loaded",
            "minecraft.chunks.loaded",
            "minecraft.entities.loaded",
            "jvm.heap.used_bytes",
            "jvm.heap.max_bytes",
            "jvm.threads.live",
            "jvm.uptime_ms",
            "jvm.gc.time_ms",
            "system.cpu.load_ratio",
            "process.cpu.load_ratio",
            "system.memory.used_bytes",
            "volume.usable_bytes"
    ));

    boolean enabled;
    boolean heartbeat = true;
    int interval = 15;
    List<String> keys = Collections.emptyList();
    List<String> allow = DEFAULT_ALLOW;
    URI endpoint;
    URI batchEndpoint;

    static Config read(Path root) throws IOException {
        Config config = new Config();
        Path path = root.resolve("config/aserith-metrics.toml");
        Files.createDirectories(path.getParent());
        if (!Files.exists(path)) {
            byte[] defaults = ("enabled = false\n"
                    + "interval_seconds = 15\n"
                    + "heartbeat = true\n"
                    + "api_keys = []\n"
                    + "# Optional override. Otherwise set ASERITH_GATEWAY_URL in the server environment.\n"
                    + "# base_url = \"https://gateway.example.invalid\"\n"
                    + "# Omit metric_allowlist to use the curated default metrics (18 core readings), or customize:\n"
                    + "# metric_allowlist = [\"minecraft.tick.observed_tps\", \"minecraft.players.*\", \"jvm.heap.*\"]\n")
                    .getBytes(StandardCharsets.UTF_8);
            try { Files.write(path, defaults, StandardOpenOption.CREATE_NEW); }
            catch (FileAlreadyExistsException createdByAnotherLoader) { }
        }
        Set<String> seen = new HashSet<>();
        int lineNumber = 0;
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            lineNumber++;
            boolean quoted = false;
            int end = line.length();
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '"') quoted = !quoted;
                if (c == '#' && !quoted) { end = i; break; }
            }
            line = line.substring(0, end).trim();
            if (line.isEmpty()) continue;
            try {
                String[] pair = line.split("=", 2);
                String name = pair[0].trim(), value = pair[1].trim();
                if (!seen.add(name)) throw new IllegalArgumentException();
                switch (name) {
                    case "enabled":
                        config.enabled = bool(value);
                        break;
                    case "heartbeat":
                        config.heartbeat = bool(value);
                        break;
                    case "interval_seconds":
                        config.interval = Integer.parseInt(value);
                        if (config.interval < 10) throw new IllegalArgumentException();
                        break;
                    case "api_keys":
                        config.keys = array(value);
                        Set<String> keys = new HashSet<>();
                        for (String key : config.keys)
                            if (!TOKEN.matcher(key).matches() || !keys.add(key)) throw new IllegalArgumentException();
                        break;
                    case "metric_allowlist":
                        config.allow = array(value);
                        for (String pattern : config.allow)
                            if (!ALLOW.matcher(pattern).matches() || pattern.contains("**"))
                                throw new IllegalArgumentException();
                        break;
                    case "base_url":
                        config.endpoint = endpoint(string(value));
                        config.batchEndpoint = config.endpoint.resolve("/api/v1/monitor/ingest/batch");
                        break;
                    default: throw new IllegalArgumentException();
                }
            } catch (RuntimeException invalid) {
                throw new IOException("Invalid metrics configuration on line " + lineNumber);
            }
        }
        if (config.enabled && config.endpoint == null) {
            String gateway = System.getenv(GATEWAY_URL_ENV);
            if (gateway != null && !gateway.trim().isEmpty()) {
                try {
                    config.endpoint = endpoint(gateway.trim());
                    config.batchEndpoint = config.endpoint.resolve("/api/v1/monitor/ingest/batch");
                }
                catch (RuntimeException invalid) { throw new IOException("Invalid " + GATEWAY_URL_ENV); }
            }
        }
        if (config.enabled && (config.keys.isEmpty() || config.endpoint == null))
            throw new IOException("Enabled metrics require api_keys and base_url or " + GATEWAY_URL_ENV);
        return config;
    }

    private static boolean bool(String value) {
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw new IllegalArgumentException();
    }

    private static String string(String value) {
        Matcher match = STRING.matcher(value);
        if (!match.matches()) throw new IllegalArgumentException();
        return match.group(1);
    }

    private static URI endpoint(String value) {
        URI base = URI.create(value);
        String host = base.getHost();
        boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (host == null || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || !(base.getPath().isEmpty() || base.getPath().equals("/"))
                || !("https".equalsIgnoreCase(base.getScheme()) || local && "http".equalsIgnoreCase(base.getScheme())))
            throw new IllegalArgumentException();
        return base.resolve("/api/v1/monitor/ingest");
    }

    private static List<String> array(String value) {
        if (!value.startsWith("[") || !value.endsWith("]")) throw new IllegalArgumentException();
        List<String> values = new ArrayList<>();
        String rest = value.substring(1, value.length() - 1).trim();
        while (!rest.isEmpty()) {
            Matcher match = STRING.matcher(rest);
            if (!match.lookingAt()) throw new IllegalArgumentException();
            values.add(match.group(1));
            rest = rest.substring(match.end()).trim();
            if (rest.isEmpty()) break;
            if (!rest.startsWith(",")) throw new IllegalArgumentException();
            rest = rest.substring(1).trim();
        }
        return values;
    }

    boolean accepts(String name) {
        for (String pattern : allow)
            if (pattern.equals("*") || pattern.equals(name)
                    || pattern.endsWith("*") && name.startsWith(pattern.substring(0, pattern.length() - 1)))
                return true;
        return false;
    }

    boolean acceptsPrefix(String prefix) {
        for (String pattern : allow)
            if (pattern.equals("*") || pattern.startsWith(prefix)
                    || pattern.endsWith("*") && prefix.startsWith(pattern.substring(0, pattern.length() - 1)))
                return true;
        return false;
    }
}

package com.aserith.metrics;

import java.io.*;
import java.lang.management.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.*;

public final class Collector implements AutoCloseable {
    public static final class Sample {
        private final Config config;
        private final Map<String, Number> values = new TreeMap<>();

        private Sample(Config config) { this.config = config; }
        public boolean accepts(String name) { return config.accepts(name); }
        public boolean acceptsPrefix(String prefix) { return config.acceptsPrefix(prefix); }
        public void add(String name, Supplier<? extends Number> read) {
            if (!accepts(name)) return;
            try {
                Number value = read.get();
                if (value != null && Double.isFinite(value.doubleValue())) values.put(name, value);
            } catch (RuntimeException | LinkageError unavailable) {
                // Optional readings can be absent on a particular runtime.
            }
        }
    }

    private static final int MAX_BODY_BYTES = 32 * 1024;

    public interface Source { void collect(Sample sample) throws Exception; }

    private final Path root;
    private final String platform;
    private final Source source;
    private final Consumer<String> log;
    private final Map<String, long[]> networkState = new HashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "aserith-metrics");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Config config;
    private volatile DeliveryState[] deliveries;
    private volatile String configurationError;
    private ScheduledFuture<?> uploadTask;
    private int failures;
    private long retryAt;
    private volatile boolean closed;
    private volatile HttpURLConnection active;

    public static Collector start(Path root, String platform, String version, Source source,
                                  Consumer<String> log) throws IOException {
        Config config = Config.read(root);
        if (!config.enabled || (config.allow.isEmpty() && !config.heartbeat)) return null;
        Collector collector = new Collector(root, platform, config, source, log);
        collector.schedule(config, collector.deliveries);
        return collector;
    }

    /** Opens a command-capable collector even when the current config is disabled or invalid. */
    public static Collector open(Path root, String platform, Source source,
                                 Consumer<String> log) throws IOException {
        Collector collector = new Collector(root, platform, new Config(), source, log);
        if (!collector.loadConfiguration())
            log.accept("Minecraft metrics configuration could not be loaded (" + collector.configurationError + ")");
        return collector;
    }

    private Collector(Path root, String platform, Config config, Source source, Consumer<String> log) {
        this.root = root;
        this.platform = platform;
        this.config = config;
        this.source = source;
        this.log = log;
        this.deliveries = newDeliveries(config.keys.size());
    }

    public boolean accepts(String metric) { return config.accepts(metric); }
    public boolean acceptsPrefix(String prefix) { return config.acceptsPrefix(prefix); }
    public int intervalSeconds() { return config.interval; }
    public boolean isEnabled() { return config.enabled; }

    public String reload() {
        if (!loadConfiguration())
            return "Reload failed; the active configuration is unchanged (" + configurationError + ")";
        Config current = config;
        return "Reloaded: " + (current.enabled ? "enabled" : "disabled") + ", interval "
                + current.interval + "s, " + current.keys.size() + " destination(s).";
    }

    public String status() {
        Config current = config;
        DeliveryState[] currentDeliveries = deliveries;
        StringBuilder result = new StringBuilder("Aserith metrics: ")
                .append(current.enabled ? "enabled" : "disabled")
                .append("; interval ").append(current.interval).append("s; destinations ")
                .append(current.keys.size());
        String error = configurationError;
        if (error != null) result.append("\nLast reload error: ").append(error);
        for (int i = 0; i < current.keys.size(); i++) {
            DeliveryState delivery = i < currentDeliveries.length ? currentDeliveries[i] : null;
            result.append("\nDestination ").append(i + 1).append(": ")
                    .append(delivery == null ? "Not attempted" : delivery.lastResult)
                    .append("; last attempt ")
                    .append(delivery == null || delivery.lastAttemptAt == 0
                            ? "never" : Instant.ofEpochMilli(delivery.lastAttemptAt).toString())
                    .append("; last success ")
                    .append(delivery == null || delivery.lastSuccessAt == 0
                            ? "never" : Instant.ofEpochMilli(delivery.lastSuccessAt).toString());
        }
        return result.toString();
    }

    private synchronized boolean loadConfiguration() {
        if (closed) {
            configurationError = "collector is stopped";
            return false;
        }
        final Config next;
        try {
            next = Config.read(root);
        } catch (IOException invalid) {
            configurationError = invalid.getMessage();
            return false;
        }
        DeliveryState[] nextDeliveries = newDeliveries(next);
        deliveries = nextDeliveries;
        config = next;
        configurationError = null;
        failures = 0;
        retryAt = 0;
        schedule(next, nextDeliveries);
        return true;
    }

    private synchronized void schedule(Config config, DeliveryState[] states) {
        if (uploadTask != null) uploadTask.cancel(false);
        uploadTask = null;
        if (!closed && config.enabled && (!config.allow.isEmpty() || config.heartbeat))
            uploadTask = worker.scheduleWithFixedDelay(() -> push(config, states), 1,
                    config.interval, TimeUnit.SECONDS);
    }

    private static DeliveryState[] newDeliveries(int count) {
        DeliveryState[] states = new DeliveryState[count];
        for (int i = 0; i < count; i++) states[i] = new DeliveryState();
        return states;
    }

    private DeliveryState[] newDeliveries(Config next) {
        DeliveryState[] states = newDeliveries(next.keys.size());
        Config current = config;
        DeliveryState[] currentDeliveries = deliveries;
        Map<String, DeliveryState> previousByKey = new HashMap<>();
        for (int i = 0; i < current.keys.size() && i < currentDeliveries.length; i++)
            previousByKey.put(current.keys.get(i), currentDeliveries[i]);
        for (int i = 0; i < next.keys.size(); i++) {
            DeliveryState previous = previousByKey.get(next.keys.get(i));
            if (previous != null) {
                previous.failures = 0;
                previous.retryAt = 0;
                states[i] = previous;
            }
        }
        return states;
    }

    private void push(Config config, DeliveryState[] states) {
        if (closed || this.config != config || System.nanoTime() - retryAt < 0 && failures > 0) return;
        try {
            Sample sample = new Sample(config);
            if (!config.allow.isEmpty()) {
                source.collect(sample);
                runtime(sample);
            }
            if ((sample.values.isEmpty() && !config.heartbeat) || closed) return;
            byte[] payload = encode(sample).getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_BODY_BYTES) {
                backoff("Payload exceeds " + MAX_BODY_BYTES + " bytes", 0);
                return;
            }
            if (closed || this.config != config) return;
            if (config.keys.size() == 1) {
                deliver(config, states[0], 0, payload);
            } else if (config.keys.size() > 1) {
                deliverBatch(config, states, payload);
            }
        } catch (Exception failure) {
            if (!closed) backoff(failure.getClass().getSimpleName(), 0);
        }
    }

    private static String readUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private void deliverBatch(Config config, DeliveryState[] states, byte[] rawPayload) {
        long nowNs = System.nanoTime();
        List<Integer> activeIndices = new ArrayList<>();
        for (int i = 0; i < config.keys.size(); i++) {
            DeliveryState st = states[i];
            if (nowNs - st.retryAt < 0 && st.failures > 0) continue;
            activeIndices.add(i);
        }
        if (activeIndices.isEmpty()) return;

        StringBuilder sb = new StringBuilder();
        sb.append("{\"tokens\":[");
        for (int j = 0; j < activeIndices.size(); j++) {
            if (j > 0) sb.append(',');
            sb.append('"').append(config.keys.get(activeIndices.get(j))).append('"');
        }
        sb.append("],\"idempotencyKey\":\"").append(UUID.randomUUID()).append("\",\"payload\":");
        sb.append(new String(rawPayload, StandardCharsets.UTF_8)).append('}');
        byte[] batchBody = sb.toString().getBytes(StandardCharsets.UTF_8);

        long attemptAt = System.currentTimeMillis();
        for (int idx : activeIndices) states[idx].lastAttemptAt = attemptAt;

        HttpURLConnection connection = null;
        try {
            URI target = config.batchEndpoint != null ? config.batchEndpoint : config.endpoint.resolve("/api/v1/monitor/ingest/batch");
            connection = (HttpURLConnection) target.toURL().openConnection();
            active = connection;
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(batchBody.length);
            connection.setRequestProperty("Content-Type", "application/json");
            try (OutputStream output = connection.getOutputStream()) { output.write(batchBody); }
            int code = connection.getResponseCode();
            if (code >= 200 && code < 300) {
                String respText;
                try (InputStream in = connection.getInputStream()) {
                    respText = readUtf8(in);
                }
                applyBatchResults(states, activeIndices, respText, attemptAt);
            } else {
                long retrySec = retryDelay(connection.getHeaderField("Retry-After"));
                for (int idx : activeIndices) {
                    states[idx].lastResult = "HTTP " + code;
                    backoff(states[idx], idx, "HTTP " + code, retrySec);
                }
            }
        } catch (Exception failure) {
            if (!closed) {
                for (int idx : activeIndices) {
                    states[idx].lastResult = "Request failed (" + failure.getClass().getSimpleName() + ")";
                    backoff(states[idx], idx, failure.getClass().getSimpleName(), 0);
                }
            }
        } finally {
            if (connection != null) connection.disconnect();
            active = null;
        }
    }

    private void applyBatchResults(DeliveryState[] states, List<Integer> activeIndices, String respText, long nowMs) {
        Matcher m = Pattern.compile("\\{[^}]*\"index\"\\s*:\\s*(\\d+)[^}]*\"status\"\\s*:\\s*(\\d+)[^}]*\\}").matcher(respText);
        boolean[] handled = new boolean[activeIndices.size()];
        while (m.find()) {
            int pos = Integer.parseInt(m.group(1));
            int status = Integer.parseInt(m.group(2));
            if (pos < 0 || pos >= activeIndices.size()) continue;
            handled[pos] = true;
            int keyIdx = activeIndices.get(pos);
            DeliveryState st = states[keyIdx];
            st.lastResult = "HTTP " + status;
            if (status >= 200 && status < 300) {
                st.lastSuccessAt = nowMs;
                st.failures = 0;
                st.retryAt = 0;
            } else {
                long retrySec = 0;
                Matcher rm = Pattern.compile("\"retryAfter\"\\s*:\\s*(\\d+)").matcher(m.group(0));
                if (rm.find()) retrySec = Long.parseLong(rm.group(1));
                backoff(st, keyIdx, "HTTP " + status, retrySec);
            }
        }
        for (int j = 0; j < activeIndices.size(); j++) {
            if (handled[j]) continue;
            int keyIdx = activeIndices.get(j);
            states[keyIdx].lastSuccessAt = nowMs;
            states[keyIdx].failures = 0;
            states[keyIdx].retryAt = 0;
            states[keyIdx].lastResult = "HTTP 200";
        }
    }

    private void deliver(Config config, DeliveryState state, int index, byte[] payload) {
        if (System.nanoTime() - state.retryAt < 0 && state.failures > 0) return;
        HttpURLConnection connection = null;
        state.lastAttemptAt = System.currentTimeMillis();
        try {
            connection = (HttpURLConnection) config.endpoint.toURL().openConnection();
            active = connection;
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + config.keys.get(index));
            connection.setRequestProperty("Idempotency-Key", UUID.randomUUID().toString());
            try (OutputStream output = connection.getOutputStream()) { output.write(payload); }
            int code = connection.getResponseCode();
            state.lastResult = "HTTP " + code;
            if (code >= 200 && code < 300) {
                state.lastSuccessAt = System.currentTimeMillis();
                state.failures = 0;
                state.retryAt = 0;
            } else {
                backoff(state, index, "HTTP " + code, retryDelay(connection.getHeaderField("Retry-After")));
            }
        } catch (Exception failure) {
            if (!closed) {
                state.lastResult = "Request failed (" + failure.getClass().getSimpleName() + ")";
                backoff(state, index, failure.getClass().getSimpleName(), 0);
            }
        } finally {
            if (connection != null) connection.disconnect();
            active = null;
        }
    }

    private static long retryDelay(String header) {
        if (header == null) return 0;
        try { return Long.parseLong(header); }
        catch (NumberFormatException ignored) {
            try { return Duration.between(Instant.now(), ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).getSeconds() + 1; }
            catch (DateTimeException invalid) { return 0; }
        }
    }

    private void backoff(String reason, long requestedSeconds) {
        failures = Math.min(7, failures + 1);
        long seconds = Math.min(86400, Math.max(requestedSeconds, Math.min(300, 5L << (failures - 1))));
        retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        if (failures == 1) log.accept("Minecraft metrics upload failed (" + reason + ")");
    }

    private void backoff(DeliveryState state, int index, String reason, long requestedSeconds) {
        state.failures = Math.min(7, state.failures + 1);
        long seconds = Math.min(86400, Math.max(requestedSeconds, Math.min(300, 5L << (state.failures - 1))));
        state.retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        if (state.failures == 1) log.accept("Minecraft metrics destination " + (index + 1) + " failed (" + reason + ")");
    }

    private static final class DeliveryState {
        volatile long lastAttemptAt;
        volatile long lastSuccessAt;
        volatile String lastResult = "Not attempted";
        int failures;
        long retryAt;
    }

    private void runtime(Sample s) {
        boolean inServer = !platform.equals("vanilla-sidecar");
        if (inServer) {
            if (platform.equals("fabric")) {
                s.add("minecraft.mods.loaded", () -> loaderCount(
                        "net.fabricmc.loader.api.FabricLoader", "getInstance", "getAllMods"));
            } else if (platform.equals("forge")) {
                s.add("minecraft.mods.loaded", () -> loaderCount(
                        "net.minecraftforge.fml.ModList", "get", "getMods"));
            } else if (platform.equals("neoforge")) {
                s.add("minecraft.mods.loaded", () -> loaderCount(
                        "net.neoforged.fml.ModList", "get", "getMods"));
            }
            s.add("jvm.heap.used_bytes", () -> ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
            s.add("jvm.heap.committed_bytes", () -> ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted());
            s.add("jvm.heap.max_bytes", () -> ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax());
            s.add("jvm.non_heap.used_bytes", () -> ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed());
            s.add("jvm.non_heap.committed_bytes", () -> ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getCommitted());
            s.add("jvm.non_heap.max_bytes", () -> available(ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getMax()));
            s.add("jvm.threads.live", () -> ManagementFactory.getThreadMXBean().getThreadCount());
            s.add("jvm.threads.peak", () -> ManagementFactory.getThreadMXBean().getPeakThreadCount());
            s.add("jvm.threads.daemon", () -> ManagementFactory.getThreadMXBean().getDaemonThreadCount());
            s.add("jvm.threads.started_total", () -> ManagementFactory.getThreadMXBean().getTotalStartedThreadCount());
            s.add("jvm.uptime_ms", () -> ManagementFactory.getRuntimeMXBean().getUptime());
            s.add("jvm.gc.collections", () -> ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).filter(n -> n >= 0).sum());
            s.add("jvm.gc.time_ms", () -> ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).filter(n -> n >= 0).sum());
            if (s.acceptsPrefix("jvm.gc.collector.")) {
                for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
                    String prefix = "jvm.gc.collector." + MetricNames.identifier(collector.getName()) + ".";
                    s.add(prefix + "collections_total", () -> available(collector.getCollectionCount()));
                    s.add(prefix + "time_ms_total", () -> available(collector.getCollectionTime()));
                }
            }
            if (s.acceptsPrefix("jvm.threads.state.")) {
                try {
                    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
                    ThreadInfo[] info = threads.getThreadInfo(threads.getAllThreadIds(), 0);
                    Map<Thread.State, Long> counts = new EnumMap<>(Thread.State.class);
                    for (ThreadInfo thread : info)
                        if (thread != null) counts.merge(thread.getThreadState(), 1L, Long::sum);
                    for (Thread.State state : Thread.State.values()) {
                        String name = "jvm.threads.state." + MetricNames.identifier(state.name()) + ".count";
                        long count = counts.getOrDefault(state, 0L);
                        s.add(name, () -> count);
                    }
                } catch (RuntimeException | LinkageError unavailable) { }
            }
            s.add("jvm.buffers.used_bytes", () -> ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream().mapToLong(BufferPoolMXBean::getMemoryUsed).filter(n -> n >= 0).sum());
            s.add("jvm.buffers.count", () -> ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).size());
            s.add("jvm.buffers.total_capacity_bytes", () -> ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream().mapToLong(BufferPoolMXBean::getTotalCapacity).filter(n -> n >= 0).sum());
            s.add("jvm.classes.loaded", () -> ManagementFactory.getClassLoadingMXBean().getLoadedClassCount());
            s.add("jvm.classes.loaded_total", () -> ManagementFactory.getClassLoadingMXBean().getTotalLoadedClassCount());
            s.add("jvm.classes.unloaded_total", () -> ManagementFactory.getClassLoadingMXBean().getUnloadedClassCount());
            if (s.acceptsPrefix("jvm.memory.pool.")) {
                for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                    String prefix = "jvm.memory.pool." + MetricNames.identifier(pool.getName()) + ".";
                    MemoryUsage usage = pool.getUsage();
                    if (usage == null) continue;
                    s.add(prefix + "used_bytes", usage::getUsed);
                    s.add(prefix + "committed_bytes", usage::getCommitted);
                    s.add(prefix + "max_bytes", () -> available(usage.getMax()));
                }
            }
        }
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        s.add("system.cpu.available_processors", os::getAvailableProcessors);
        s.add("system.cpu.load_average", () -> available(os.getSystemLoadAverage()));
        if (os instanceof com.sun.management.OperatingSystemMXBean) {
            com.sun.management.OperatingSystemMXBean extended = (com.sun.management.OperatingSystemMXBean) os;
            s.add("system.cpu.load_ratio", () -> available(extended.getSystemCpuLoad()));
            if (inServer) {
                s.add("process.cpu.load_ratio", () -> available(extended.getProcessCpuLoad()));
                s.add("process.cpu.time_ns", () -> available(extended.getProcessCpuTime()));
                s.add("process.memory.committed_virtual_bytes", () -> available(extended.getCommittedVirtualMemorySize()));
            }
            s.add("system.memory.total_bytes", () -> available(extended.getTotalPhysicalMemorySize()));
            s.add("system.memory.free_bytes", () -> available(extended.getFreePhysicalMemorySize()));
            s.add("system.memory.used_bytes", () -> {
                long total = extended.getTotalPhysicalMemorySize();
                long free = extended.getFreePhysicalMemorySize();
                return total < 0 || free < 0 ? null : Math.max(0, total - free);
            });
            s.add("system.swap.total_bytes", () -> available(extended.getTotalSwapSpaceSize()));
            s.add("system.swap.free_bytes", () -> available(extended.getFreeSwapSpaceSize()));
            s.add("system.swap.used_bytes", () -> {
                long total = extended.getTotalSwapSpaceSize();
                long free = extended.getFreeSwapSpaceSize();
                return total < 0 || free < 0 ? null : Math.max(0, total - free);
            });
            s.add("container.memory.limit_bytes", () -> firstLimit(
                    Paths.get("/sys/fs/cgroup/memory.max"),
                    Paths.get("/sys/fs/cgroup/memory/memory.limit_in_bytes")));
            s.add("container.memory.used_bytes", () -> firstLimit(
                    Paths.get("/sys/fs/cgroup/memory.current"),
                    Paths.get("/sys/fs/cgroup/memory/memory.usage_in_bytes")));
            s.add("container.cpu.quota_cores", Collector::containerCpuQuota);
            if (inServer && os instanceof com.sun.management.UnixOperatingSystemMXBean) {
                com.sun.management.UnixOperatingSystemMXBean unix = (com.sun.management.UnixOperatingSystemMXBean) os;
                s.add("process.file_descriptors.open", () -> available(unix.getOpenFileDescriptorCount()));
                s.add("process.file_descriptors.max", () -> available(unix.getMaxFileDescriptorCount()));
            }
        }
        s.add("volume.total_bytes", () -> root.toFile().getTotalSpace());
        s.add("volume.usable_bytes", () -> root.toFile().getUsableSpace());
        network(s);
    }

    private void network(Sample sample) {
        String metricPrefix = "system.network.interface.";
        if (!sample.acceptsPrefix(metricPrefix)) return;
        try {
            List<String> lines = Files.readAllLines(Paths.get("/proc/net/dev"), StandardCharsets.US_ASCII);
            long now = System.nanoTime();
            for (int i = 2; i < lines.size(); i++) {
                String line = lines.get(i);
                int separator = line.indexOf(':');
                if (separator <= 0) continue;
                String name = line.substring(0, separator).trim();
                String[] fields = line.substring(separator + 1).trim().split("\\s+");
                if (fields.length < 16 || name.isEmpty()) continue;
                try {
                    long[] current = {Long.parseLong(fields[0]), Long.parseLong(fields[8]),
                            Long.parseLong(fields[1]), Long.parseLong(fields[9]),
                            Long.parseLong(fields[2]), Long.parseLong(fields[10]),
                            Long.parseLong(fields[3]), Long.parseLong(fields[11]), now};
                    String prefix = metricPrefix + MetricNames.identifier(name) + ".";
                    sample.add(prefix + "receive_bytes_total", () -> current[0]);
                    sample.add(prefix + "transmit_bytes_total", () -> current[1]);
                    sample.add(prefix + "receive_packets_total", () -> current[2]);
                    sample.add(prefix + "transmit_packets_total", () -> current[3]);
                    sample.add(prefix + "receive_errors_total", () -> current[4]);
                    sample.add(prefix + "transmit_errors_total", () -> current[5]);
                    sample.add(prefix + "receive_drops_total", () -> current[6]);
                    sample.add(prefix + "transmit_drops_total", () -> current[7]);
                    long[] previous = networkState.put(name, current);
                    if (previous != null && now > previous[8]) {
                        double seconds = (now - previous[8]) / 1_000_000_000.0;
                        if (current[0] >= previous[0])
                            sample.add(prefix + "receive_bytes_per_second", () -> (current[0] - previous[0]) / seconds);
                        if (current[1] >= previous[1])
                            sample.add(prefix + "transmit_bytes_per_second", () -> (current[1] - previous[1]) / seconds);
                    }
                } catch (NumberFormatException invalidCounter) { }
            }
        } catch (IOException unavailable) { }
    }

    private static Number loaderCount(String className, String instanceMethod, String collectionMethod) {
        try {
            Class<?> type = Class.forName(className);
            Object loader = type.getMethod(instanceMethod).invoke(null);
            Object entries = loader.getClass().getMethod(collectionMethod).invoke(loader);
            if (entries instanceof Collection<?>) return ((Collection<?>) entries).size();
            if (entries instanceof Map<?, ?>) return ((Map<?, ?>) entries).size();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { }
        return null;
    }

    private static Number available(double value) { return value < 0 ? null : value; }
    private static Number available(long value) { return value < 0 ? null : value; }

    private static Number firstLimit(Path... paths) {
        for (Path path : paths) {
            try {
                String value = new String(Files.readAllBytes(path), StandardCharsets.US_ASCII).trim();
                if (value.equals("max")) return null;
                long parsed = Long.parseLong(value);
                if (parsed >= 0 && parsed < Long.MAX_VALUE / 2) return parsed;
            } catch (IOException | NumberFormatException ignored) { }
        }
        return null;
    }

    private static Number containerCpuQuota() {
        try {
            String[] values = new String(Files.readAllBytes(Paths.get("/sys/fs/cgroup/cpu.max")),
                    StandardCharsets.US_ASCII).trim().split("\\s+");
            if (values.length == 2 && !values[0].equals("max")) {
                long quota = Long.parseLong(values[0]), period = Long.parseLong(values[1]);
                return quota > 0 && period > 0 ? (double) quota / period : null;
            }
        } catch (IOException | NumberFormatException ignored) { }
        try {
            long quota = Long.parseLong(new String(Files.readAllBytes(
                    Paths.get("/sys/fs/cgroup/cpu/cpu.cfs_quota_us")), StandardCharsets.US_ASCII).trim());
            long period = Long.parseLong(new String(Files.readAllBytes(
                    Paths.get("/sys/fs/cgroup/cpu/cpu.cfs_period_us")), StandardCharsets.US_ASCII).trim());
            return quota > 0 && period > 0 ? (double) quota / period : null;
        } catch (IOException | NumberFormatException ignored) { return null; }
    }

    private String encode(Sample sample) {
        StringBuilder json = new StringBuilder("{");
        boolean hasField = false;
        if (!sample.values.isEmpty()) {
            json.append("\"metrics\":{");
            String separator = "";
            for (Map.Entry<String, Number> reading : sample.values.entrySet()) {
                json.append(separator).append('"').append(reading.getKey()).append("\":").append(reading.getValue());
                separator = ",";
            }
            json.append('}');
            hasField = true;
        }
        if (config.heartbeat) {
            if (hasField) json.append(',');
            json.append("\"heartbeat\":true");
        }
        return json.append('}').toString();
    }

    @Override public void close() {
        closed = true;
        if (uploadTask != null) uploadTask.cancel(false);
        HttpURLConnection connection = active;
        if (connection != null) connection.disconnect();
        worker.shutdownNow();
    }
}

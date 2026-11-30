package com.aserith.metrics;

import java.io.*;
import java.lang.management.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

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

    private final Config config;
    private final String platform;
    private final Path root;
    private final Consumer<String> log;
    private final Map<String, long[]> networkState = new HashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "aserith-metrics");
        thread.setDaemon(true);
        return thread;
    });
    private int preferredKey;
    private int failures;
    private long retryAt;
    private volatile boolean closed;
    private volatile HttpURLConnection active;

    public static Collector start(Path root, String platform, String version, Source source,
                                  Consumer<String> log) throws IOException {
        Config config = Config.read(root);
        if (!config.enabled || (config.allow.isEmpty() && !config.heartbeat)) return null;
        Collector collector = new Collector(root, platform, config, log);
        collector.worker.scheduleWithFixedDelay(() -> collector.push(source), 1, config.interval, TimeUnit.SECONDS);
        return collector;
    }

    private Collector(Path root, String platform, Config config, Consumer<String> log) {
        this.root = root;
        this.platform = platform;
        this.config = config;
        this.log = log;
    }

    public boolean accepts(String metric) { return config.accepts(metric); }
    public boolean acceptsPrefix(String prefix) { return config.acceptsPrefix(prefix); }
    public int intervalSeconds() { return config.interval; }

    private void push(Source source) {
        if (closed || System.nanoTime() - retryAt < 0 && failures > 0) return;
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
            String requestId = UUID.randomUUID().toString();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (int i = 0; i < config.keys.size(); i++) {
                int index = (preferredKey + i) % config.keys.size();
                int timeout = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (timeout <= 0 || closed) throw new IOException();
                HttpURLConnection connection = (HttpURLConnection) config.endpoint.toURL().openConnection();
                active = connection;
                try {
                    if (closed) return;
                    connection.setConnectTimeout(timeout);
                    connection.setReadTimeout(timeout);
                    connection.setInstanceFollowRedirects(false);
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(payload.length);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setRequestProperty("Authorization", "Bearer " + config.keys.get(index));
                    connection.setRequestProperty("Idempotency-Key", requestId);
                    try (OutputStream output = connection.getOutputStream()) { output.write(payload); }
                    int code = connection.getResponseCode();
                    if (code >= 200 && code < 300) {
                        preferredKey = index;
                        failures = 0;
                        return;
                    }
                    if ((code == 401 || code == 404) && i + 1 < config.keys.size()) continue;
                    backoff("HTTP " + code, retryDelay(connection.getHeaderField("Retry-After")));
                    return;
                } finally {
                    connection.disconnect();
                    active = null;
                }
            }
        } catch (Exception failure) {
            if (!closed) backoff(failure.getClass().getSimpleName(), 0);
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
        HttpURLConnection connection = active;
        if (connection != null) connection.disconnect();
        worker.shutdownNow();
    }
}

# Loader and metric coverage

This table records the API baseline each artifact builds against. "Build" means
Java compilation and jar packaging, not a live server boot.

| Server family | Artifact and baseline | Collected game metrics | Live runtime |
| --- | --- | --- | --- |
| Bukkit, CraftBukkit, Spigot, Paper | `bukkit`, Spigot API 1.8.8 baseline, Java 8 bytecode | Online/capacity, loaded plugins, optional mean/max ping, worlds, allowlist-gated per-world players/chunks/entities/block entities, entity and block-entity type counts, join/quit/chunk/save totals, pending scheduler tasks and active workers, view/simulation distance when exposed, observed TPS, native TPS and average tick time when exposed | Verified on Paper 26.3 (`16` metrics) |
| Folia | `folia`, Paper API 1.20.1, Java 17 bytecode | Online/capacity, loaded plugins, worlds, join/quit and chunk load/unload totals, observed TPS, native TPS and mean tick time when exposed | Verified on Folia 26.3 (`12` metrics) |
| Fabric 1.20 - 1.21.11 (and Quilt with QFAPI) | `fabric`, Fabric API + Loader >=0.15.0, Java 17 bytecode, `minecraft: ">=1.20 <1.22"` | Loaded mods, online/capacity, worlds, allowlist-gated per-world players/chunks/entities and entity type counts, join/quit and chunk load/unload totals, observed TPS | Verified on Fabric 1.20.4 and 1.21.11 (`14` metrics each) |
| Fabric 26.x | `fabric26`, Fabric Loader >=0.19.5, Loom 1.17.21, Gradle 9.6, Java 25, `minecraft: ">=26.1- <27"` | Loaded mods, online/capacity, worlds, allowlist-gated per-dimension players/chunks/pending chunk tasks/ticking chunks/entities and entity type counts, join/quit and chunk load/unload totals, observed TPS, native mean tick time when exposed | Verified on Fabric 26.3 (`14` metrics) |
| Forge | `forge`, Minecraft 1.20.1, Forge 47.2.0, Java 17 bytecode | Loaded mods, online/capacity, view/simulation distance, worlds, allowlist-gated per-dimension players/chunks/pending chunk tasks/ticking chunks/entities and entity type counts, observed TPS, native average tick time | Not run (ASM 9.5 requires JDK 17) |
| NeoForge 1.21.1 | `neoforge`, Minecraft 1.21.1, NeoForge 21.1.172, Java 21 bytecode | Loaded mods, online/capacity, view/simulation distance, worlds, allowlist-gated per-dimension players/chunks/pending chunk tasks/ticking chunks/entities and entity type counts, observed TPS | Verified on NeoForge 21.1.172 (`14` metrics) |
| NeoForge 26.x | `neoforge26`, NeoGradle 7.1.39, Gradle 9.2.1, Java 25, `[26.1,27)` | Loaded mods, online/capacity, view/simulation distance, worlds, allowlist-gated per-dimension players/chunks/pending chunk tasks/ticking chunks/entities and entity type counts, join/quit and chunk load/unload totals, observed TPS, native mean tick time when exposed | Verified on NeoForge 26.3 (`14` metrics) |
| Sponge API 12 - 18 | `sponge`, SpongeAPI `[12.0.0,19.0.0)`, Java 21 bytecode | Online/capacity, loaded plugins, worlds, allowlist-gated per-world players/chunks/entities/block entities, entity and block-entity type counts, join/leave, chunk load/unload/generated, world-save totals, native TPS and mean tick time | Verified on SpongeVanilla 1.21.10-17.0.0 (`16` metrics, installed in `mods/`) |
| Velocity | `velocity`, Velocity API 3.3, Java 17 bytecode | Proxy online/capacity, loaded plugins, mean/max ping, joins/quits, registered backend count, allowlist-gated online players per backend | Verified on Velocity 4.3.1 (`11` metrics) |
| BungeeCord and forks | `bungee`, BungeeCord API 1.20, Java 8 bytecode | Proxy online/capacity, loaded plugins, mean/max ping, joins/quits, registered backend count, allowlist-gated online players per backend | Verified on BungeeCord (`11` metrics) |
| Vanilla Java server | `vanilla` sidecar, Java 8 bytecode | Status-listener online/capacity plus host metrics for the machine running the sidecar | Verified on Mojang Vanilla 26.3 (`5` metrics) |

Fabric (`fabric`) covers 1.20 through 1.21.11 in one jar because Intermediary
references are identical across those releases and run-directory resolution uses
`FabricLoader.getInstance().getGameDir()`. Fabric 26.x and NeoForge 26.x remain
separate Gradle 9 builds because Minecraft 26+ dropped obfuscation and requires
Java 25 toolchains incompatible with the root Gradle 8 build (ForgeGradle 6).

## Metric catalogue

| Metric names | Source and meaning |
| --- | --- |
| `jvm.heap.{used,committed,max}_bytes`, `jvm.non_heap.{used,committed,max}_bytes`, `jvm.buffers.{count,used_bytes,total_capacity_bytes}` | JVM memory MXBeans and direct or allowlist-gated buffer pools (in-process adapters only). |
| `jvm.memory.pool.<id>.{used,committed,max}_bytes` | Allowlist-gated usage for each JVM memory pool. |
| `jvm.threads.{live,peak,daemon,started_total}`, `jvm.threads.state.<state>.count`, `jvm.uptime_ms`, `jvm.gc.{collections,time_ms}`, `jvm.gc.collector.<id>.{collections,time_ms}_total`, `jvm.classes.{loaded,loaded_total,unloaded_total}` | JVM thread, uptime, GC, and class-loading counters (thread states and per-collector metrics are allowlist-gated). |
| `system.cpu.{available_processors,load_average,load_ratio}`, `system.memory.{total,free,used}_bytes`, `system.swap.{total,free,used}_bytes` | Operating-system MXBeans as seen by the reporting process. |
| `system.network.interface.<id>.{receive,transmit}_{bytes,packets,errors,drops}_total`, `system.network.interface.<id>.{receive,transmit}_bytes_per_second` | Linux interface counters from `/proc/net/dev` (byte rates omitted on first sample and counter reset). |
| `process.cpu.{load_ratio,time_ns}`, `process.memory.committed_virtual_bytes`, `process.file_descriptors.{open,max}` | Current process readings where exposed by the OS/JVM. |
| `container.memory.{limit,used}_bytes`, `container.cpu.quota_cores` | Optional cgroup v1/v2 readings on Linux. |
| `volume.{total,usable}_bytes` | Filesystem capacity and free usable space for the server root. |
| `minecraft.players.{online,capacity,ping_mean_ms,ping_max_ms,joins,quits}` | Player counts, ping stats (Bukkit, Velocity, BungeeCord), and cumulative join/leave totals. |
| `minecraft.proxy.backends.registered`, `minecraft.proxy.backend.<id>.players.online` | Registered backend count and allowlist-gated per-backend online players on Velocity/BungeeCord. |
| `minecraft.mods.loaded`, `minecraft.plugins.loaded` | Loaded mod/plugin count (names are not reported). |
| `minecraft.worlds.loaded`, `minecraft.chunks.loaded`, `minecraft.chunks.pending_tasks`, `minecraft.chunks.ticking_generated`, `minecraft.entities.loaded` | Server API totals where supported by the adapter. |
| `minecraft.world.<id>.{players.online,chunks.loaded,chunks.pending_tasks,chunks.ticking_generated,entities.loaded,block_entities.loaded}` | Allowlist-gated per-world/per-dimension readings where supported. |
| `minecraft.entities.type.<id>.loaded`, `minecraft.block_entities.loaded`, `minecraft.block_entities.type.<id>.loaded` | Allowlist-gated entity and block-entity type counts. |
| `minecraft.chunks.{loads,unloads,generated}`, `minecraft.saves.world_events` | Cumulative chunk and save event totals since startup where exposed. |
| `minecraft.scheduler.tasks.pending`, `minecraft.scheduler.workers.active` | Pending task and active worker counts from the Bukkit scheduler. |
| `minecraft.view_distance_chunks`, `minecraft.simulation_distance_chunks` | View and simulation distance where exposed. |
| `minecraft.tick.observed_tps`, `minecraft.tick.native_tps_1m`, `minecraft.tick.native_tps`, `minecraft.tick.native_mean_ms` | Observed TPS (1,200-tick rolling window) and native tick metrics where exposed. |

# Aserith Minecraft metrics

This project provides one shared Java collector (`core`) and 10 loader-specific
artifacts for Bukkit, Folia, Fabric, Forge, NeoForge, Sponge, Velocity,
BungeeCord, and a standalone vanilla status sidecar. See [coverage](COVERAGE.md)
for API baselines, collected metrics, and verification status.

## Build and install

- Download prebuilt release JARs for your loader from
  [`apps.aserith.com`](https://apps.aserith.com), or build from source below.
- Run `.\gradlew.bat build` from this directory to build `core`, `bukkit`,
  `folia`, `fabric` (MC 1.20 through 1.21.11, plus Quilt with QFAPI), `forge`
  (MC 1.20.1), `neoforge` (MC 1.21.1), `sponge` (SpongeAPI 12 through 18),
  `velocity`, `bungee`, and `vanilla`. The root wrapper pins Gradle 8.14.4.
- For Fabric 26.x (`fabric26`), run `cd fabric26` then `.\gradlew.bat build`
  with JDK 25 (Gradle 9.6 and Loom 1.17.21).
- For NeoForge 26.x (`neoforge26`), run `cd neoforge26` then
  `.\gradlew.bat build` with JDK 25 (Gradle 9.2.1 and NeoGradle 7.1.39).
- Install the matching jar from `<module>/build/libs/` into the server's
  `plugins/` or `mods/` folder (`aserith-minecraft-metrics-<loader>-<version>.jar`,
  or `aserith-minecraft-metrics-<loader>-26-<version>.jar` for 26.x).
- For vanilla Java servers, launch:
  `java -jar vanilla/build/libs/aserith-minecraft-metrics-vanilla-<version>.jar <minecraft-server-root> <status-port>`
  The sidecar queries the status listener on loopback and reports host metrics
  for the machine running the sidecar.

## Configuration

On first start, the adapter creates
`<minecraft-server-root>/config/aserith-metrics.toml` with collection disabled.
You can instead copy `config/aserith-metrics.example.toml` there. On loader and
proxy adapters, edit the file and run `/aserith reload` to apply changes without
restarting. The Vanilla sidecar has no in-game commands and must be restarted
after changes. Keep the config private when it contains real keys.

All command-capable adapters provide `/aserith reload` and `/aserith status`.
Console and RCON can run them; players need the platform's native admin or
operator permission. Replies are sent only to the command invoker.

- `enabled` turns collection on or off.
- `interval_seconds` sets the upload interval (default `15`; minimum `10` for
  paid tiers, `15` for Free).
- `heartbeat` (`true` or `false`, default `true`) sends `"heartbeat": true`
  with each post so push-only `custom` monitors stay online.
- `api_keys` accepts one or more `mtr_...` plugin keys created in the
  dashboard (`Metric keys -> Create new key -> Aserith plugin`). Each key is a
  separate monitor destination, and every snapshot is sent to every key. A
  failed destination does not stop uploads to the others.
- `base_url` optionally overrides the gateway base URL. If omitted, set
  `ASERITH_GATEWAY_URL` in the server environment. HTTPS is required except for
  HTTP loopback during local testing.
- `metric_allowlist` optionally picks exact metrics or prefix wildcards
  (`"*"`, `"minecraft.world.*"`). When omitted, a curated 18-metric default
  keeps auto-created dashboard fields well under the 50-metric per-server cap.

For loopback development, run `python tools/receiver.py`, enable collection,
set `base_url = "http://127.0.0.1:8765"`, and use
`api_keys = ["mtr_000000000000000000000000000000000000000000000000"]`. Run
`python tools/smoke.py` to compile `core` and `vanilla`, run the core helper
self-check, and verify multi-key delivery, reload behavior, and authenticated
uploads against the loopback `/api/v1/monitor/ingest` receiver.

## Headless runtime matrix

Run the whole server matrix sequentially with one command:

```powershell
python .\tools\headless_matrix.py
```

The script downloads upstream server JARs or runs upstream installers, starts
one isolated server at a time, points it at the loopback receiver, checks
metrics, reload/status commands, permission handling, and key redaction, then
stops and removes that server's scratch directory. It does not compile
CraftBukkit or Spigot and does not decompile Minecraft. It writes the summary to
`%TEMP%\aserith-minecraft-headless\headless-results.json`; failed server logs
are kept under that scratch directory's `failure-logs` folder. Add `--resume` to
skip cases already marked as passing. Use repeated `--only <case>` arguments to
rerun selected runtimes. Each case and the current invocation report elapsed
time.

Requirements: Python, Node.js with npm, Java 17, 21, and 25, plus the matching
Aserith adapter JARs in each module's `build/libs` folder. Use `--artifact-dir`
to point at a folder of previously built adapter JARs when they are stored
elsewhere. Set `JAVA17_HOME`, `JAVA21_HOME`, and `JAVA25_HOME` if those JDKs are
not already discoverable.

The runner gets server downloads from these upstream sources:

| Server | Download source |
|---|---|
| Spigot and CraftBukkit | [GetBukkit Spigot API](https://getbukkit.org/api/jars/spigot/1.21.11), [GetBukkit CraftBukkit API](https://getbukkit.org/api/jars/craftbukkit/1.21.11). Community mirror; the runner checks the published size and SHA-256. |
| Folia | [PaperMC downloads API](https://fill.papermc.io/v3/projects/folia/versions/26.3/builds) |
| SpongeVanilla | [Official Sponge Maven artifact](https://repo.spongepowered.org/repository/maven-releases/org/spongepowered/spongevanilla/1.21.10-17.0.0/spongevanilla-1.21.10-17.0.0-universal.jar) |
| Fabric | [Fabric server metadata](https://meta.fabricmc.net/v2/versions/loader/1.21.11) |
| Quilt | [Official server install instructions](https://quiltmc.org/en/install/server/) |
| Forge | [Forge installer on the official Maven repository](https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.2.0/forge-1.20.1-47.2.0-installer.jar) |
| NeoForge | [NeoForge installer on the official Maven repository](https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.172/neoforge-21.1.172-installer.jar) |
| Vanilla | [Mojang version manifest](https://piston-meta.mojang.com/mc/game/version_manifest_v2.json), which supplies the server JAR URL and checksum |

See [the headless test checklist](HEADLESS-TEST-CHECKLIST.md) for the current
per-server results and gaps. The matrix checks are separate from the shorter
`tools/smoke.py` core test.

Latest matrix verification: **12/12 runtime cases passed on 2026-12-02**. This
includes player permission and private-reply checks on supported versions,
three loopback ingest destinations (two accepted synthetic keys and one
rejected key), reload and invalid-config retention, status ordering, and key
redaction. Mineflayer 4.39.0 does not support Minecraft 26.3, so the Folia,
Fabric, and NeoForge 26.3 cases passed their server and ingest checks with the
player simulation recorded as skipped. The Vanilla sidecar has no commands.

The full run takes several minutes because each server is downloaded or
installed, booted in isolation, and checked through a complete upload and
reload cycle. The first SpongeVanilla launch also fetches Mojang runtime files.
After a failure, `--resume` skips passing cases so only incomplete cases run.

Uploads POST JSON `{"metrics": {...}, "heartbeat": true}` (up to 32 KiB) to
`/api/v1/monitor/ingest` with `Authorization: Bearer <key>` and an
`Idempotency-Key` header. Unavailable readings are omitted, and failed
deliveries back off independently and resume with a fresh snapshot.
`/aserith status` reports destination positions and delivery results without
showing keys.

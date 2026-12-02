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

Uploads POST JSON `{"metrics": {...}, "heartbeat": true}` (up to 32 KiB) to
`/api/v1/monitor/ingest` with `Authorization: Bearer <key>` and an
`Idempotency-Key` header. Unavailable readings are omitted, and failed
deliveries back off independently and resume with a fresh snapshot.
`/aserith status` reports destination positions and delivery results without
showing keys.

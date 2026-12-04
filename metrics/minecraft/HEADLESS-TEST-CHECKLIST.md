# Minecraft metrics headless test checklist

## Latest completed matrix

Date: 2026-12-02. Result: **12/12 runtime cases passed** with prebuilt upstream
server artifacts and the loopback mock receiver. The runner report records the
server artifact, Java executable, metric count, assertions, and per-case time:
`build/headless-matrix/headless-results.json`.

Run the complete matrix with:

```powershell
python .\tools\headless_matrix.py
```

| Result | Runtime | Java | Collected metrics | Player check |
|---|---|---:|---:|---|
| [x] | Spigot 1.21.11 | 21 | 15 | Passed |
| [x] | CraftBukkit 1.21.11 | 21 | 15 | Passed |
| [x] | Folia 26.3 | 25 | 12 | Skipped, Mineflayer 4.39.0 lacks protocol 26.3 |
| [x] | SpongeVanilla 1.21.10-17.0.0 | 21 | 16 | Passed |
| [x] | Fabric 1.20.4 | 17 | 14 | Passed |
| [x] | Fabric 1.21.11 | 21 | 14 | Passed |
| [x] | Quilt 1.20.4 with QFAPI/QSL | 17 | 14 | Passed |
| [x] | Fabric 26.3 | 25 | 14 | Skipped, Mineflayer 4.39.0 lacks protocol 26.3 |
| [x] | Forge 1.20.1-47.2.0 | 17 | 15 | Passed |
| [x] | NeoForge 21.1.172 | 21 | 14 | Passed |
| [x] | NeoForge 26.3.0.118 | 25 | 14 | Skipped, Mineflayer 4.39.0 lacks protocol 26.3 |
| [x] | Vanilla 26.3 with sidecar | 25 | 5 | Out of scope |

The separate proxy and Bukkit checks already completed:

- [x] BungeeCord 26.1 snapshot: console status/reload, invalid TOML retention,
  two successful destinations plus one HTTP 404, and key redaction.
- [x] Velocity 3.4.0 snapshot: console status/reload, invalid TOML retention,
  two successful destinations plus one HTTP 404, and key redaction.
- [x] Paper 1.21.11: RCON status/reload, invalid TOML retention, two successful
  destinations plus one HTTP 404, and key redaction.

## Checks covered by the matrix

- [x] Boot each server from an upstream download or installer in an isolated
  test directory. Record the exact server version and Java executable.
- [x] Verify console and RCON status/reload access where available.
- [x] Deny both player commands to a non-operator; allow them to a level-4
  operator on Mineflayer-supported versions.
- [x] Confirm status and reload replies reach only the invoking player.
- [x] Send snapshots to two accepted synthetic keys and one rejected key at the
  loopback receiver. Check matching payloads for accepted destinations and the
  `HTTP 404` result for the rejected destination.
- [x] Check destination order, status, last-success times, and key redaction.
- [x] Apply valid settings that disable and re-enable collection.
- [x] Reload invalid TOML, preserve the previous settings, and verify uploads
  continue.
- [x] Stop the server and receiver and remove the marked per-case scratch
  directory after each run. Failed server logs are kept in `failure-logs`.

## Limits

- Player simulation was skipped only on the three Minecraft 26.3 runtimes because
  the pinned Mineflayer release does not support that protocol. Their server,
  console/RCON, ingest, reload, status, and redaction checks passed.
- Vanilla uses a sidecar, so command checks do not apply.
- These tests use offline synthetic players, fake keys, and loopback HTTP. They
  do not verify live dashboard ingestion, Discord, gateway, or production
  credentials.
- The runner downloads upstream JARs or uses upstream installers. It does not
  compile CraftBukkit or Spigot and does not decompile Minecraft.

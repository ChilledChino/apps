# Aserith Apps

Open-source companion plugins, mods, and collectors for [Aserith](https://aserith.com).

Download prebuilt releases at **[apps.aserith.com](https://apps.aserith.com)**, or browse releases on [GitHub](https://github.com/chilledchino/apps/releases).

## Available apps

- **Minecraft Metrics** ([metrics/minecraft](metrics/minecraft/README.md)): Server, mod-loader, proxy, and standalone sidecar telemetry collector for Aserith's [Game Server Monitor](https://aserith.com/docs/server/engagement/game-server-monitor). Supports Bukkit / Spigot / Paper, Folia, Sponge (API 12 - 18), Fabric & Quilt (1.20 - 1.21.11 and 26.x), Forge (1.20.1), NeoForge (1.21.1 and 26.x), Velocity, BungeeCord, and Vanilla Java servers.

## Repository layout

```text
apps/
├── metrics/minecraft/   Java telemetry core, 10 platform adapters, and smoke tools
├── docs/                Static download portal for apps.aserith.com (index.html, apps.json)
└── .github/             CI build/release workflow and docs/apps.json catalog updater
```

## Releases and catalog updates

1. Bump `version=` in `metrics/minecraft/gradle.properties` and push to `master`.
2. `.github/workflows/metrics-minecraft.yml` builds all 11 modules, runs `tools/smoke.py`, publishes the `metrics-minecraft/v<version>` GitHub Release with all plugin/mod jars, and updates `docs/apps.json` via `.github/scripts/update-catalog.py`.

## Links

- Portal and downloads: [apps.aserith.com](https://apps.aserith.com)
- Main website: [aserith.com](https://aserith.com)
- Dashboard: [aserith.com/dashboard](https://aserith.com/dashboard)
- Documentation: [aserith.com/docs](https://aserith.com/docs)

"""Download server runtimes and run the isolated metrics integration matrix."""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / "tools" / "headless_runtime.py"
USER_AGENT = "AserithMinecraftMetricsHeadlessTests/1.0 (https://apps.aserith.com)"
MINEFLAYER_VERSION = "4.39.0"


@dataclass(frozen=True)
class Case:
    id: str
    name: str
    minecraft: str
    module: str
    java: int
    provider: str
    player: bool = True


CASES = [
    Case("spigot", "Spigot 1.21.11", "1.21.11", "bukkit", 21, "getbukkit-spigot"),
    Case("craftbukkit", "CraftBukkit 1.21.11", "1.21.11", "bukkit", 21, "getbukkit-craftbukkit"),
    Case("folia", "Folia 26.3", "26.3", "folia", 25, "folia", False),
    Case("sponge", "SpongeVanilla 1.21.10-17.0.0", "1.21.10", "sponge", 21, "sponge"),
    Case("fabric-1.20.4", "Fabric 1.20.4", "1.20.4", "fabric", 17, "fabric"),
    Case("fabric-1.21.11", "Fabric 1.21.11", "1.21.11", "fabric", 21, "fabric"),
    Case("quilt-1.20.4", "Quilt 1.20.4 with QFAPI/QSL", "1.20.4", "fabric", 17, "quilt"),
    Case("fabric-26.3", "Fabric 26.3", "26.3", "fabric26", 25, "fabric26", False),
    Case("forge-1.20.1", "Forge 1.20.1-47.2.0", "1.20.1", "forge", 17, "forge"),
    Case("neoforge-21.1", "NeoForge 21.1.172", "1.21.1", "neoforge", 21, "neoforge"),
    Case("neoforge-26.3", "NeoForge 26.3.0.118", "26.3", "neoforge26", 25, "neoforge26", False),
    Case("vanilla-26.3", "Vanilla 26.3 with sidecar", "26.3", "vanilla", 25, "vanilla", False),
]


def request_bytes(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def get_json(url: str):
    return json.loads(request_bytes(url).decode("utf-8"))


def download(url: str, destination: Path, hashes: dict | None = None, size: int | None = None):
    destination.parent.mkdir(parents=True, exist_ok=True)
    partial = destination.with_suffix(destination.suffix + ".partial")
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    digest = {name: hashlib.new(name) for name in (hashes or {})}
    count = 0
    try:
        with urllib.request.urlopen(request, timeout=90) as response, partial.open("wb") as output:
            while True:
                block = response.read(1024 * 1024)
                if not block:
                    break
                output.write(block)
                count += len(block)
                for checksum in digest.values():
                    checksum.update(block)
        if size is not None and count != size:
            raise ValueError("download size mismatch: expected {}, received {}".format(size, count))
        for name, expected in (hashes or {}).items():
            if digest[name].hexdigest().lower() != expected.lower():
                raise ValueError("download {} checksum mismatch".format(name))
        partial.replace(destination)
    except Exception:
        partial.unlink(missing_ok=True)
        raise
    return destination


def copy_artifact(module: str, run_dir: Path, artifact_dir: Path | None) -> Path:
    source_dirs = [ROOT / module / "build" / "libs"]
    if artifact_dir:
        source_dirs.append(artifact_dir)
    prefix = {"fabric26": "fabric-26", "neoforge26": "neoforge-26"}.get(module, module)
    for source_dir in source_dirs:
        candidates = sorted(
            (item for item in source_dir.glob("aserith-minecraft-metrics-{}-*.jar".format(prefix))
             if module not in ("fabric", "neoforge") or "-26-" not in item.name
             if not any(tag in item.name for tag in ("-sources", "-javadoc", "-dev"))),
            key=lambda item: item.stat().st_mtime,
            reverse=True,
        )
        if candidates:
            destination = run_dir / ("adapter-" + candidates[0].name)
            shutil.copy2(candidates[0], destination)
            return destination
    raise FileNotFoundError("no built {} adapter JAR in {}".format(module, ", ".join(map(str, source_dirs))))


def modrinth_file(project: str, minecraft: str, loader: str, destination: Path) -> Path:
    query = urllib.parse.urlencode({
        "game_versions": json.dumps([minecraft]),
        "loaders": json.dumps([loader]),
    })
    versions = get_json("https://api.modrinth.com/v2/project/{}/version?{}".format(project, query))
    if not versions and minecraft.count(".") >= 2:
        base = ".".join(minecraft.split(".")[:2])
        query = urllib.parse.urlencode({
            "game_versions": json.dumps([base]),
            "loaders": json.dumps([loader]),
        })
        versions = get_json("https://api.modrinth.com/v2/project/{}/version?{}".format(project, query))
    if not versions:
        raise RuntimeError("Modrinth has no {} build for Minecraft {}".format(project, minecraft))
    version = next((item for item in versions if not item.get("version_type") == "beta"), versions[0])
    file_info = next((item for item in version["files"] if item.get("primary")), version["files"][0])
    hashes = file_info.get("hashes", {})
    return download(file_info["url"], destination, {k: hashes[k] for k in ("sha512", "sha1") if k in hashes})


def getbukkit_server(kind: str, minecraft: str, run_dir: Path) -> Path:
    metadata = get_json("https://getbukkit.org/api/jars/{}/{}".format(kind, minecraft))
    if metadata.get("type") != kind or metadata.get("version") != minecraft:
        raise RuntimeError("GetBukkit returned metadata for a different server")
    url = metadata.get("downloadUrl", "")
    if url.startswith("/"):
        url = "https://getbukkit.org" + url
    if not url.startswith("https://"):
        raise RuntimeError("GetBukkit returned an invalid download URL")
    jar = run_dir / "server.jar"
    download(url, jar, {"sha256": metadata["sha256"]}, metadata.get("size"))
    return jar


def folia_server(run_dir: Path) -> Path:
    version = "26.3"
    builds = get_json("https://fill.papermc.io/v3/projects/folia/versions/{}/builds".format(version))
    build = next((item for item in builds if item.get("channel") == "STABLE"), None)
    if not build:
        raise RuntimeError("PaperMC has no stable Folia build for Minecraft {}".format(version))
    artifact = build["downloads"]["server:default"]
    return download(artifact["url"], run_dir / "server.jar",
                    {"sha256": artifact["checksums"]["sha256"]}, artifact.get("size"))


def fabric_server(minecraft: str, run_dir: Path) -> Path:
    loader_list = get_json("https://meta.fabricmc.net/v2/versions/loader/{}".format(minecraft))
    installer_list = get_json("https://meta.fabricmc.net/v2/versions/installer")
    loader = next((item for item in loader_list if item["loader"].get("stable")), loader_list[0])
    installer = next((item for item in installer_list if item.get("stable")), installer_list[0])
    url = "https://meta.fabricmc.net/v2/versions/loader/{}/{}/{}/server/jar".format(
        minecraft, loader["loader"]["version"], installer["version"]
    )
    jar = download(url, run_dir / "server.jar")
    modrinth_file("P7dR8mSH", minecraft, "fabric", run_dir / "mods" / "fabric-api.jar")
    return jar


def quilt_server(minecraft: str, run_dir: Path, java: str):
    installers = get_json("https://meta.quiltmc.org/v3/versions/installer")
    installer_version = next((item["version"] for item in installers if item.get("stable")), installers[0]["version"])
    installer_url = "https://maven.quiltmc.org/repository/release/org/quiltmc/quilt-installer/{0}/quilt-installer-{0}.jar".format(installer_version)
    installer = download(installer_url, run_dir / "quilt-installer.jar")
    completed = subprocess.run(
        [java, "-jar", str(installer), "install", "server", minecraft,
         "--download-server", "--install-dir=."],
        cwd=run_dir,
        capture_output=True,
        text=True,
        timeout=300,
    )
    if completed.returncode != 0:
        raise RuntimeError("Quilt installer failed: " + completed.stderr[-2000:] + completed.stdout[-2000:])
    launcher = run_dir / "quilt-server-launch.jar"
    if not launcher.exists():
        nested = run_dir / "server" / "quilt-server-launch.jar"
        if nested.exists():
            launcher = nested
        else:
            raise FileNotFoundError("Quilt installer did not create quilt-server-launch.jar")
    modrinth_file("qsl", minecraft, "quilt", run_dir / "mods" / "qfapi-qsl.jar")
    return launcher


def install_forge(minecraft: str, version: str, run_dir: Path, java: str) -> list[str]:
    relative = "net/minecraftforge/forge/{0}-{1}/forge-{0}-{1}-installer.jar".format(minecraft, version)
    installer = download("https://maven.minecraftforge.net/" + relative, run_dir / "installer.jar")
    result = subprocess.run([java, "-jar", str(installer), "--installServer"], cwd=run_dir,
                            capture_output=True, text=True, timeout=600)
    if result.returncode != 0 or not (run_dir / "run.bat").exists():
        raise RuntimeError("Forge server installer failed: " + result.stderr[-2000:] + result.stdout[-2000:])
    return ["cmd.exe", "/c", "run.bat", "nogui"]


def install_neoforge(version: str, run_dir: Path, java: str) -> list[str]:
    filename = "neoforge-{}-installer.jar".format(version)
    url = "https://maven.neoforged.net/releases/net/neoforged/neoforge/{}/{}".format(version, filename)
    installer = download(url, run_dir / "installer.jar")
    result = subprocess.run([java, "-jar", str(installer), "--installServer"], cwd=run_dir,
                            capture_output=True, text=True, timeout=600)
    if result.returncode != 0 or not (run_dir / "run.bat").exists():
        raise RuntimeError("NeoForge server installer failed: " + result.stderr[-2000:] + result.stdout[-2000:])
    return ["cmd.exe", "/c", "run.bat", "nogui"]


def vanilla_server(minecraft: str, run_dir: Path) -> Path:
    manifest = get_json("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json")
    entry = next((item for item in manifest["versions"] if item["id"] == minecraft), None)
    if not entry:
        raise RuntimeError("Mojang manifest has no Minecraft {} release".format(minecraft))
    version_data = get_json(entry["url"])
    server = version_data["downloads"]["server"]
    return download(server["url"], run_dir / "server.jar", {"sha1": server["sha1"]}, server["size"])


def java_executable(version: int, arguments) -> str:
    specified = getattr(arguments, "java_{}".format(version))
    candidates = [specified, os.environ.get("JAVA{}_HOME".format(version))]
    if os.environ.get("JAVA_HOME"):
        candidates.append(os.environ["JAVA_HOME"])
    found = shutil.which("java")
    if found:
        candidates.append(found)
    if os.name == "nt":
        for root in (Path("C:/Program Files/Eclipse Adoptium"), Path("C:/Program Files/Java"),
                     Path("F:/MinecraftMetricsHeadlessTests/jdk{}".format(version))):
            if root.exists():
                candidates.extend(root.glob("*/bin/java.exe"))
    for candidate in candidates:
        if not candidate:
            continue
        path = Path(candidate)
        if path.is_dir():
            path = path / "bin" / ("java.exe" if os.name == "nt" else "java")
        if not path.exists():
            continue
        try:
            result = subprocess.run([str(path), "-version"], capture_output=True, text=True, timeout=8)
            text = result.stderr + result.stdout
            if 'version "{}.'.format(version) in text or 'version "{}"'.format(version) in text:
                return str(path.resolve())
        except Exception:
            pass
    raise RuntimeError("Java {} not found; pass --java-{} or set JAVA{}_HOME".format(version, version, version))


def ensure_mineflayer(client_dir: Path):
    module = client_dir / "node_modules" / "mineflayer"
    if module.exists():
        return module
    npm = shutil.which("npm")
    if not npm:
        raise RuntimeError("npm is required for player permission/privacy checks")
    client_dir.mkdir(parents=True, exist_ok=True)
    print("[setup] installing Mineflayer {}".format(MINEFLAYER_VERSION), flush=True)
    subprocess.run([npm, "install", "--prefix", str(client_dir), "--no-save", "--no-audit", "--no-fund",
                    "mineflayer@" + MINEFLAYER_VERSION], check=True, timeout=300)
    return module


def test_case(case: Case, args, artifact_dir: Path | None, scratch: Path, client_module: Path | None):
    run_dir = scratch / "runs" / case.id
    if run_dir.exists():
        marker = run_dir / ".headless-test-scratch"
        if not marker.exists():
            raise RuntimeError("refusing to replace unmarked directory {}".format(run_dir))
        shutil.rmtree(run_dir)
    run_dir.mkdir(parents=True)
    (run_dir / ".headless-test-scratch").write_text("owned by headless_matrix.py\n", encoding="ascii")
    java = java_executable(case.java, args)
    adapter = copy_artifact(case.module, run_dir, artifact_dir)
    sidecar = None
    server = None
    if case.provider.startswith("getbukkit-"):
        kind = case.provider.removeprefix("getbukkit-")
        server = getbukkit_server(kind, case.minecraft, run_dir)
        (run_dir / "plugins").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "plugins" / adapter.name)
        command = [java, "-jar", str(server), "nogui"]
    elif case.provider == "folia":
        server = folia_server(run_dir)
        (run_dir / "plugins").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "plugins" / adapter.name)
        command = [java, "-jar", str(server), "nogui"]
    elif case.provider == "sponge":
        url = "https://repo.spongepowered.org/repository/maven-releases/org/spongepowered/spongevanilla/1.21.10-17.0.0/spongevanilla-1.21.10-17.0.0-universal.jar"
        server = download(url, run_dir / "server.jar")
        (run_dir / "mods").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "mods" / adapter.name)
        command = [java, "-Djava.net.useSystemProxies=true", "-jar", str(server)]
    elif case.provider in ("fabric", "fabric26"):
        server = fabric_server(case.minecraft, run_dir)
        (run_dir / "mods").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "mods" / adapter.name)
        command = [java, "-jar", str(server), "nogui"]
    elif case.provider == "quilt":
        server = quilt_server(case.minecraft, run_dir, java)
        (run_dir / "mods").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "mods" / adapter.name)
        command = [java, "-jar", str(server), "nogui"]
    elif case.provider == "forge":
        (run_dir / "mods").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "mods" / adapter.name)
        command = install_forge("1.20.1", "47.2.0", run_dir, java)
    elif case.provider == "neoforge":
        (run_dir / "mods").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "mods" / adapter.name)
        command = install_neoforge("21.1.172", run_dir, java)
    elif case.provider == "neoforge26":
        (run_dir / "mods").mkdir(exist_ok=True)
        shutil.copy2(adapter, run_dir / "mods" / adapter.name)
        command = install_neoforge("26.3.0.118", run_dir, java)
    elif case.provider == "vanilla":
        vanilla_server(case.minecraft, run_dir)
        sidecar = adapter
        command = [java, "-jar", str(run_dir / "server.jar"), "nogui"]
    else:
        raise ValueError("unknown server provider: " + case.provider)

    skip_player = ("skipped by --skip-players" if args.skip_players else
                   "Mineflayer {} does not support protocol {}".format(MINEFLAYER_VERSION, case.minecraft) if not case.player else None)
    invocation = [sys.executable, str(RUNTIME), "--name", case.name, "--minecraft-version", case.minecraft,
                  "--server-dir", str(run_dir), "--server-command", json.dumps(command), "--java", java,
                  "--startup-timeout", str(args.startup_timeout)]
    if sidecar:
        invocation.extend(["--sidecar", str(sidecar)])
    if case.provider == "sponge":
        invocation.append("--console-only")
    if skip_player:
        invocation.extend(["--skip-player", skip_player])
    env = dict(os.environ)
    env["JAVA_HOME"] = str(Path(java).parent.parent)
    env["PATH"] = str(Path(java).parent) + os.pathsep + env.get("PATH", "")
    if client_module:
        env["HEADLESS_MINEFLAYER_PATH"] = str(client_module)
    result = subprocess.run(invocation, cwd=ROOT, env=env, capture_output=True, text=True,
                            timeout=args.runtime_timeout)
    if result.returncode != 0:
        log_dir = scratch / "failure-logs"
        log_dir.mkdir(exist_ok=True)
        log = run_dir / "headless-test.log"
        if log.exists():
            shutil.copy2(log, log_dir / (case.id + ".log"))
        raise RuntimeError((result.stdout + "\n" + result.stderr)[-5000:])
    lines = [line for line in result.stdout.splitlines() if line.strip()]
    if not lines:
        raise RuntimeError("runtime harness returned no result")
    output = json.loads(lines[-1])
    output["serverJava"] = java
    output["serverArtifact"] = server.name if server else "installer-generated"
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--only", action="append", choices=[case.id for case in CASES], help="run selected case(s); repeatable")
    parser.add_argument("--scratch-dir", type=Path, default=Path(tempfile.gettempdir()) / "aserith-minecraft-headless")
    parser.add_argument("--artifact-dir", type=Path, help="use built adapter JARs from this directory")
    parser.add_argument("--skip-players", action="store_true", help="skip all Mineflayer player checks")
    parser.add_argument("--java-17")
    parser.add_argument("--java-21")
    parser.add_argument("--java-25")
    parser.add_argument("--startup-timeout", type=int, default=360)
    parser.add_argument("--runtime-timeout", type=int, default=600)
    parser.add_argument("--resume", action="store_true", help="skip cases already marked PASS in the JSON report")
    args = parser.parse_args()
    run_started = time.monotonic()

    scratch = args.scratch_dir.resolve()
    scratch.mkdir(parents=True, exist_ok=True)
    args.scratch_dir = scratch
    cases = [case for case in CASES if not args.only or case.id in args.only]
    report_path = scratch / "headless-results.json"
    report = {"results": []}
    if args.resume and report_path.exists():
        report = json.loads(report_path.read_text(encoding="utf-8"))
    valid_ids = {case.id for case in CASES}
    report["results"] = [item for item in report.get("results", []) if item.get("id") in valid_ids]
    completed = {item.get("id") for item in report.get("results", []) if item.get("result") == "PASS"}
    if args.resume:
        cases = [case for case in cases if case.id not in completed]
    needed_java = sorted({case.java for case in cases})
    resolved_java = {version: java_executable(version, args) for version in needed_java}
    if args.artifact_dir:
        artifact_dir = args.artifact_dir.resolve()
    else:
        artifact_dir = None
    needs_player = any(case.player for case in cases) and not args.skip_players
    client_module = ensure_mineflayer(scratch / "client") if needs_player else None
    report["results"] = [item for item in report.get("results", []) if item.get("id") not in {case.id for case in cases}]

    for case in cases:
        case_started = time.monotonic()
        print("[{}] {}".format(case.id, case.name), flush=True)
        try:
            result = test_case(case, args, artifact_dir, scratch, client_module)
            entry = {"id": case.id, "result": "PASS", "details": result}
        except Exception as error:
            entry = {"id": case.id, "result": "FAIL", "error": str(error)[-5000:]}
        entry["elapsedSeconds"] = round(time.monotonic() - case_started, 1)
        print(json.dumps(entry, separators=(",", ":")), flush=True)
        run_dir = scratch / "runs" / case.id
        marker = run_dir / ".headless-test-scratch"
        if marker.exists():
            shutil.rmtree(run_dir, ignore_errors=True)
        report["results"].append(entry)
        report["updatedUtc"] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    failures = [item for item in report["results"] if item.get("result") == "FAIL"]
    print("[summary] {}/{} recorded pass, {} recorded fail, {:.1f}s this run; report: {}".format(
        sum(item.get("result") == "PASS" for item in report["results"]),
        len(report["results"]), len(failures), time.monotonic() - run_started, report_path), flush=True)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())

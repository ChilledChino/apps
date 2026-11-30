"""Compile core and vanilla, run core self-checks, and verify plugin-mode /api/v1/monitor/ingest uploads."""
import queue
import subprocess
import tempfile
import threading
import uuid
from pathlib import Path

from receiver import Handler, TEST_TOKEN, ThreadingHTTPServer

BAD_TOKEN = "mtr_" + "f" * 48

root = Path(__file__).resolve().parents[1]
build = root / "build"
build.mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(dir=build) as scratch:
    fixture = Path(scratch)
    classes = fixture / "classes"
    sources = [str(path) for module in ("core", "vanilla")
               for path in (root / module / "src/main/java").rglob("*.java")]
    check_src = fixture / "SelfCheck.java"
    check_src.write_text(
        "import com.aserith.metrics.*;\n"
        "public final class SelfCheck {\n"
        "    public String hello() { return \"ok\"; }\n"
        "    public int count() { return 7; }\n"
        "    public static void main(String[] args) throws Exception {\n"
        "        TickTracker t = new TickTracker();\n"
        "        assert t.observedTps() == null;\n"
        "        t.reset(10);\n"
        "        t.recordTick();\n"
        "        Thread.sleep(20);\n"
        "        assert !t.tick(10);\n"
        "        double tps = t.observedTps().doubleValue();\n"
        "        assert tps > 0 && Double.isFinite(tps);\n"
        "        SelfCheck sc = new SelfCheck();\n"
        "        assert \"ok\".equals(Reflect.text(sc, \"missing\", \"hello\"));\n"
        "        assert Integer.valueOf(7).equals(Reflect.number(sc, \"count\"));\n"
        "        assert Reflect.call(null, \"hello\") == null;\n"
        "        int count = 0;\n"
        "        for (Object ignored : Reflect.iterable(new int[]{1, 2, 3})) count++;\n"
        "        assert count == 3;\n"
        "        assert \"world_1_2_3\".equals(MetricNames.identifier(\"1-2/3\"));\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )
    subprocess.run(["javac", "--release", "8", "-d", str(classes), *sources, str(check_src)], check=True)
    subprocess.run(["java", "-ea", "-cp", str(classes), "SelfCheck"], check=True, timeout=5)
    config = fixture / "config"
    config.mkdir()
    toml = config / "aserith-metrics.toml"
    received = queue.Queue()
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server.received = received.put
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            args = ["java", "-cp", str(classes), "com.aserith.metrics.vanilla.Vanilla", str(fixture), "1"]
            subprocess.run(args, check=True, timeout=5)
            assert toml.exists()
            assert "enabled = false" in toml.read_text(encoding="utf-8")

            # Enabled with empty allowlist and heartbeat=false does not upload.
            toml.write_text(
                f'enabled = true\ninterval_seconds = 10\nheartbeat = false\n'
                f'api_keys = ["{TEST_TOKEN}"]\n'
                f'base_url = "http://127.0.0.1:{server.server_port}"\n'
                f'metric_allowlist = []\n',
                encoding="utf-8",
            )
            subprocess.run(args, check=True, timeout=5)
            assert received.empty()

            # Curated default allowlist (omitted metric_allowlist) + heartbeat + 404 key fallback.
            toml.write_text(
                f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                f'api_keys = ["{BAD_TOKEN}", "{TEST_TOKEN}"]\n'
                f'base_url = "http://127.0.0.1:{server.server_port}"\n',
                encoding="utf-8",
            )
            with subprocess.Popen(args) as client:
                try:
                    payload, idem_key = received.get(timeout=8)
                    assert set(payload) == {"metrics", "heartbeat"}
                    assert payload["heartbeat"] is True
                    assert "volume.usable_bytes" in payload["metrics"]
                    assert "system.cpu.available_processors" not in payload["metrics"]
                    uuid.UUID(idem_key)
                finally:
                    client.terminate()

            # Heartbeat-only with metric_allowlist=[] still succeeds.
            toml.write_text(
                f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                f'api_keys = ["{TEST_TOKEN}"]\n'
                f'base_url = "http://127.0.0.1:{server.server_port}"\n'
                f'metric_allowlist = []\n',
                encoding="utf-8",
            )
            with subprocess.Popen(args) as client:
                try:
                    payload, _ = received.get(timeout=8)
                    assert payload == {"heartbeat": True}
                finally:
                    client.terminate()
        finally:
            server.shutdown()
            thread.join()
print("PASS: core self-check, disabled, empty allowlist, default plugin upload, 404 fallback, and heartbeat-only")

"""Compile core and vanilla, run core self-checks, and verify plugin-mode /api/v1/monitor/ingest uploads."""
import queue
import subprocess
import tempfile
import threading
import uuid
from pathlib import Path

from receiver import Handler, SECOND_TEST_TOKEN, TEST_TOKEN, ThreadingHTTPServer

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
    managed_src = fixture / "ManagedCheck.java"
    managed_src.write_text(
        "import com.aserith.metrics.*;\n"
        "import java.io.*;\n"
        "import java.nio.file.*;\n"
        "public final class ManagedCheck {\n"
        "    public static void main(String[] args) throws Exception {\n"
        "        Path root = Paths.get(args[0]);\n"
        "        Collector collector = Collector.open(root, \"smoke\",\n"
        "                sample -> sample.add(\"smoke.value\", () -> 1), message -> {});\n"
        "        if (!collector.status().contains(\"disabled\")) throw new AssertionError(collector.status());\n"
        "        System.out.println(\"READY\"); System.out.flush();\n"
        "        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));\n"
        "        String command;\n"
        "        while ((command = input.readLine()) != null) {\n"
        "            if (command.equals(\"reload\")) System.out.println(\"RELOAD\\t\" + collector.reload());\n"
        "            else if (command.equals(\"status\")) System.out.println(\"STATUS\\t\" + collector.status().replace('\\n', '|'));\n"
        "            else if (command.equals(\"exit\")) { collector.close(); return; }\n"
        "            System.out.flush();\n"
        "        }\n"
        "        collector.close();\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )
    subprocess.run(["javac", "--release", "8", "-d", str(classes), *sources, str(check_src), str(managed_src)], check=True)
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

            # Each configured key is a destination; an invalid destination does not stop later uploads.
            toml.write_text(
                f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                f'api_keys = ["{BAD_TOKEN}", "{TEST_TOKEN}", "{SECOND_TEST_TOKEN}"]\n'
                f'base_url = "http://127.0.0.1:{server.server_port}"\n',
                encoding="utf-8",
            )
            with subprocess.Popen(args) as client:
                try:
                    deliveries = [received.get(timeout=8) for _ in range(2)]
                    assert {item[0] for item in deliveries} == {TEST_TOKEN, SECOND_TEST_TOKEN}
                    payloads = [item[1] for item in deliveries]
                    assert payloads[0] == payloads[1]
                    idem_keys = [item[2] for item in deliveries]
                    assert all(idem_key for idem_key in idem_keys)
                    for idem_key in idem_keys: uuid.UUID(idem_key)
                    payload = payloads[0]
                    assert set(payload) == {"metrics", "heartbeat"}
                    assert payload["heartbeat"] is True
                    assert "volume.usable_bytes" in payload["metrics"]
                    assert "system.cpu.available_processors" not in payload["metrics"]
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
                    _, payload, _ = received.get(timeout=8)
                    assert payload == {"heartbeat": True}
                finally:
                    client.terminate()

            managed_root = fixture / "managed"
            (managed_root / "config").mkdir(parents=True)
            managed_config = managed_root / "config" / "aserith-metrics.toml"
            managed_config.write_text("enabled = false\n", encoding="utf-8")
            managed_args = ["java", "-cp", str(classes), "ManagedCheck", str(managed_root)]
            with subprocess.Popen(managed_args, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True) as client:
                try:
                    assert client.stdout.readline().strip() == "READY"
                    managed_config.write_text(
                        f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                        f'api_keys = ["{BAD_TOKEN}", "{TEST_TOKEN}", "{SECOND_TEST_TOKEN}"]\n'
                        f'base_url = "http://127.0.0.1:{server.server_port}"\n',
                        encoding="utf-8",
                    )
                    client.stdin.write("reload\n")
                    client.stdin.flush()
                    assert "Reloaded: enabled" in client.stdout.readline()
                    deliveries = [received.get(timeout=8) for _ in range(2)]
                    assert {item[0] for item in deliveries} == {TEST_TOKEN, SECOND_TEST_TOKEN}

                    status = ""
                    for _ in range(20):
                        client.stdin.write("status\n")
                        client.stdin.flush()
                        status = client.stdout.readline().strip()
                        if "Destination 1: HTTP 404" in status and status.count("HTTP 204") == 2:
                            break
                        threading.Event().wait(0.05)
                    assert "Destination 1: HTTP 404" in status
                    assert status.count("HTTP 204") == 2
                    assert all(token not in status for token in (BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN))

                    managed_config.write_text(
                        f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                        f'api_keys = ["mtr_invalid"]\n'
                        f'base_url = "http://127.0.0.1:{server.server_port}"\n',
                        encoding="utf-8",
                    )
                    client.stdin.write("reload\n")
                    client.stdin.flush()
                    assert "Reload failed; the active configuration is unchanged" in client.stdout.readline()
                    client.stdin.write("status\n")
                    client.stdin.flush()
                    status = client.stdout.readline().strip()
                    assert "destinations 3" in status
                    assert "Last reload error" in status
                    assert all(token not in status for token in (BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN))

                    managed_config.write_text(
                        f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                        f'api_keys = ["{TEST_TOKEN}", "{TEST_TOKEN}"]\n'
                        f'base_url = "http://127.0.0.1:{server.server_port}"\n',
                        encoding="utf-8",
                    )
                    client.stdin.write("reload\n")
                    client.stdin.flush()
                    assert "Reload failed; the active configuration is unchanged" in client.stdout.readline()
                    client.stdin.write("status\n")
                    client.stdin.flush()
                    status = client.stdout.readline().strip()
                    assert "destinations 3" in status
                    assert all(token not in status for token in (BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN))

                    # Removing an earlier key preserves status history for shifted keys.
                    managed_config.write_text(
                        f'enabled = true\ninterval_seconds = 10\nheartbeat = true\n'
                        f'api_keys = ["{TEST_TOKEN}", "{SECOND_TEST_TOKEN}"]\n'
                        f'base_url = "http://127.0.0.1:{server.server_port}"\n',
                        encoding="utf-8",
                    )
                    client.stdin.write("reload\n")
                    client.stdin.flush()
                    assert "Reloaded: enabled, interval 10s, 2 destination(s)." in client.stdout.readline()
                    client.stdin.write("status\n")
                    client.stdin.flush()
                    status = client.stdout.readline().strip()
                    assert "destinations 2" in status
                    assert status.count("HTTP 204") == 2
                finally:
                    client.stdin.write("exit\n")
                    client.stdin.flush()
                    client.wait(timeout=5)
        finally:
            server.shutdown()
            thread.join()
print("PASS: core self-check, disabled, empty allowlist, fan-out, reload, invalid-config retention, duplicate-key rejection, and heartbeat-only")

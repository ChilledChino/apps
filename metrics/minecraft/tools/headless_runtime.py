import argparse
import hashlib
import json
import os
import queue
import re
import socket
import struct
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from receiver import Handler, SECOND_TEST_TOKEN, TEST_TOKEN, ThreadingHTTPServer  # noqa: E402

BAD_TOKEN = "mtr_" + "f" * 48
RCON_PASSWORD = "headless-synthetic-password"
PLAYER_CHECK = Path(__file__).with_name("headless-player-check.js")


def write_config(path, port, enabled=True, interval=10, allowlist=None):
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        "enabled = {}".format(str(enabled).lower()),
        "interval_seconds = {}".format(interval),
        "heartbeat = true",
        "api_keys = [\"{}\", \"{}\", \"{}\"]".format(BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN),
        "base_url = \"http://127.0.0.1:{}\"".format(port),
    ]
    if allowlist is not None:
        lines.append("metric_allowlist = {}".format(allowlist))
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def write_server_files(server_dir):
    (server_dir / "eula.txt").write_text("eula=true\n", encoding="ascii")
    properties = {
        "server-ip": "127.0.0.1",
        "server-port": "25565",
        "online-mode": "false",
        "white-list": "false",
        "enforce-whitelist": "false",
        "max-players": "10",
        "op-permission-level": "4",
        "level-type": "minecraft:flat",
        "generate-structures": "false",
        "motd": "Aserith metrics isolated test instance",
        "enable-status": "true",
        "enable-rcon": "true",
        "rcon.port": "25575",
        "rcon.password": RCON_PASSWORD,
    }
    (server_dir / "server.properties").write_text(
        "".join("{}={}\n".format(key, value) for key, value in properties.items()),
        encoding="ascii",
    )
    admin_uuid = uuid.UUID(bytes=hashlib.md5(b"OfflinePlayer:metricsadmin").digest(), version=3)
    (server_dir / "ops.json").write_text(json.dumps([{
        "uuid": str(admin_uuid),
        "name": "metricsadmin",
        "level": 4,
        "bypassesPlayerLimit": False,
    }], indent=2) + "\n", encoding="utf-8")


def read_exact(sock, length):
    data = bytearray()
    while len(data) < length:
        chunk = sock.recv(length - len(data))
        if not chunk:
            raise ConnectionError("RCON socket closed early")
        data.extend(chunk)
    return bytes(data)


def rcon_packet(sock, request_id, packet_type, payload):
    body = struct.pack("<ii", request_id, packet_type) + payload.encode("utf-8") + b"\x00\x00"
    sock.sendall(struct.pack("<i", len(body)) + body)
    length = struct.unpack("<i", read_exact(sock, 4))[0]
    data = read_exact(sock, length)
    response_id, response_type = struct.unpack_from("<ii", data)
    response = data[8:-2].decode("utf-8", errors="replace")
    return response_id, response_type, response


def rcon(command, port=25575):
    with socket.create_connection(("127.0.0.1", port), timeout=4) as sock:
        sock.settimeout(4)
        auth_id, auth_type, _ = rcon_packet(sock, 1, 3, RCON_PASSWORD)
        if auth_id != 1 or auth_type != 2:
            raise PermissionError("RCON authentication failed")
        response_id, response_type, response = rcon_packet(sock, 2, 2, command)
        if response_id != 2 or response_type not in (0, 2):
            raise RuntimeError("Unexpected RCON response")
        return response


class ServerProcess:
    def __init__(self, command, server_dir, log_path):
        self.process = subprocess.Popen(
            command,
            cwd=server_dir,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
        )
        self.lines = queue.Queue()
        self.recent = []
        self.line_count = 0
        self.log = log_path.open("w", encoding="utf-8", errors="replace")
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        for raw in self.process.stdout:
            line = raw.rstrip("\r\n")
            self.log.write(line + "\n")
            self.log.flush()
            self.recent.append(line)
            del self.recent[:-200]
            self.line_count += 1
            self.lines.put(line)
        self.lines.put(None)

    def wait_for(self, predicate, timeout, label):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.process.poll() is not None:
                raise RuntimeError("server exited before {}: {}".format(label, "\n".join(self.recent[-30:])))
            try:
                line = self.lines.get(timeout=min(1, max(0.05, deadline - time.time())))
            except queue.Empty:
                continue
            if line is None:
                break
            if predicate(line):
                return line
        raise TimeoutError("timed out waiting for {}: {}".format(label, "\n".join(self.recent[-30:])))

    def send_console(self, command):
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def close_log(self):
        self.log.close()


def wait_rcon(timeout=60):
    deadline = time.time() + timeout
    last_error = None
    while time.time() < deadline:
        try:
            return rcon("list")
        except Exception as error:
            last_error = error
            time.sleep(1)
    raise TimeoutError("RCON did not become ready: {}".format(last_error))


def console_command(server, command, predicate, label):
    start = server.line_count
    server.send_console(command)
    server.wait_for(predicate, 15, label)
    first_recent_line = max(0, server.line_count - len(server.recent))
    return "\n".join(server.recent[max(0, start - first_recent_line):])


def collect_pair(received, timeout=18):
    items = [received.get(timeout=timeout), received.get(timeout=timeout)]
    if {item[0] for item in items} != {TEST_TOKEN, SECOND_TEST_TOKEN}:
        raise AssertionError("accepted destinations did not both receive a snapshot")
    if items[0][1] != items[1][1]:
        raise AssertionError("accepted destinations received different snapshots")
    if not all(item[1].get("heartbeat") is True for item in items):
        raise AssertionError("heartbeat missing from upload")
    if not all(isinstance(item[1].get("metrics", {}), dict) for item in items):
        raise AssertionError("metrics payload was invalid")
    if not all(0 < len(item[1].get("metrics", {})) <= 50 for item in items):
        raise AssertionError("metrics payload was empty or exceeded the ingest limit")
    if not all(item[2] for item in items):
        raise AssertionError("Idempotency-Key missing")
    for item in items:
        uuid.UUID(item[2])
    return len(items[0][1].get("metrics", {})), items[0][1]


def assert_status(status, enabled, interval, destinations=3):
    expected = "Aserith metrics: {}; interval {}s; destinations {}".format(
        "enabled" if enabled else "disabled", interval, destinations
    )
    if expected not in status:
        raise AssertionError("unexpected status line: {}".format(status))
    if enabled:
        for index, expected_result in enumerate(("HTTP 404", "HTTP 204", "HTTP 204"), start=1):
            match = re.search(
                r"Destination\s+{}:\s*(.*?)(?=Destination\s+\d+:|$)".format(index),
                status,
                re.DOTALL,
            )
            line = match.group(0) if match else ""
            if expected_result not in line:
                raise AssertionError("destination order/result mismatch: {}".format(status))
            if index > 1 and "; last success never" in line:
                raise AssertionError("successful destination has no last-success time: {}".format(line))
    for token in (BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN):
        if token in status:
            raise AssertionError("status exposed a configured key")


def run_sidecar(args, receiver, received, server, server_dir):
    sidecar = subprocess.Popen(
        [args.java, "-jar", args.sidecar, str(server_dir), "25565"],
        cwd=server_dir,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    try:
        metric_count, payload = collect_pair(received, timeout=20)
        if "minecraft.players.online" not in payload.get("metrics", {}):
            raise AssertionError("sidecar did not collect Minecraft status metrics")
        return {"metrics": metric_count, "heartbeat": payload.get("heartbeat"), "commands": "out of scope"}
    finally:
        sidecar.terminate()
        try:
            sidecar.wait(timeout=10)
        except subprocess.TimeoutExpired:
            sidecar.kill()
            sidecar.wait(timeout=5)


def run_commands(args, received, server, server_dir, receiver_port):
    metric_count, payload = collect_pair(received)
    if not payload.get("metrics"):
        raise AssertionError("server uploaded no Minecraft/JVM metrics")

    def execute(command, predicate, label):
        if args.console_only:
            return console_command(server, command, predicate, label)
        return rcon(command)

    status = execute("aserith status", lambda line: "Destination 3:" in line, "command status output")
    assert_status(status, True, 10)

    if not args.console_only:
        console_command(server, "aserith status", lambda line: "Aserith metrics:" in line, "console status reply")

    op_result = execute("op metricsadmin", lambda line: "operator" in line.lower() or "metricsadmin" in line.lower(),
                        "operator grant")
    if not any(value in op_result.lower() for value in
               ("metricsadmin", "made", "already an operator", "already is an operator")):
        raise AssertionError("could not grant synthetic operator through RCON: {}".format(op_result))
    player_result = None
    if args.skip_player:
        player_result = {"skipped": args.skip_player}
    else:
        player_env = dict(os.environ)
        mineflayer_path = player_env.get("HEADLESS_MINEFLAYER_PATH")
        if mineflayer_path:
            player_env["NODE_PATH"] = str(Path(mineflayer_path).parent)
        player = subprocess.run(
            ["node", str(PLAYER_CHECK), args.minecraft_version, "127.0.0.1", "25565"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            timeout=110,
            env=player_env,
        )
        if player.returncode != 0:
            ops = (server_dir / "ops.json").read_text(encoding="utf-8", errors="replace")
            raise AssertionError("player permission/privacy check failed: {}; ops={}".format(
                player.stderr[-3000:], ops[-1500:]))
        player_result = json.loads(player.stdout.strip().splitlines()[-1])

    while True:
        try:
            received.get_nowait()
        except queue.Empty:
            break
    config = server_dir / "config" / "aserith-metrics.toml"
    write_config(config, receiver_port, enabled=False, interval=15)
    disabled_reply = execute("aserith reload", lambda line: "Reloaded:" in line, "disabled reload reply")
    if "Reloaded: disabled, interval 15s, 3 destination(s)" not in disabled_reply:
        raise AssertionError("valid disable reload did not apply: {}".format(disabled_reply))
    disabled_status = execute("aserith status", lambda line: "Aserith metrics:" in line, "disabled status reply")
    assert_status(disabled_status, False, 15)
    time.sleep(2.5)
    if not received.empty():
        raise AssertionError("collection continued after disable reload")

    write_config(config, receiver_port, enabled=True, interval=15)
    enabled_reply = execute("aserith reload", lambda line: "Reloaded:" in line, "enabled reload reply")
    if "Reloaded: enabled, interval 15s, 3 destination(s)" not in enabled_reply:
        raise AssertionError("valid enable reload did not apply: {}".format(enabled_reply))
    reenabled_metrics, _ = collect_pair(received, timeout=10)
    enabled_status = execute("aserith status", lambda line: "Destination 3:" in line, "enabled status reply")
    assert_status(enabled_status, True, 15)

    config.write_text("enabled = [\n", encoding="utf-8")
    invalid_reply = execute("aserith reload", lambda line: "Reload failed; the active configuration is unchanged" in line,
                            "invalid reload reply")
    if "Reload failed; the active configuration is unchanged" not in invalid_reply:
        raise AssertionError("invalid TOML reload was not rejected: {}".format(invalid_reply))
    retained_status = execute("aserith status", lambda line: "Destination 3:" in line, "retained status reply")
    assert_status(retained_status, True, 15)
    if "Last reload error:" not in retained_status:
        raise AssertionError("invalid reload error was not reported")
    if any(token in invalid_reply + retained_status for token in (BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN)):
        raise AssertionError("reload/status output exposed a configured key")
    continuing_metrics, _ = collect_pair(received, timeout=20)

    log = (server_dir / "headless-test.log").read_text(encoding="utf-8", errors="replace")
    if any(token in log for token in (BAD_TOKEN, TEST_TOKEN, SECOND_TEST_TOKEN)):
        raise AssertionError("server logs exposed a configured key")
    return {
        "metrics": metric_count,
        "heartbeat": payload.get("heartbeat"),
        "statusOrder": ["HTTP 404", "HTTP 204", "HTTP 204"],
        "validDisableEnableReload": True,
        "invalidTomlRetention": True,
        "invalidConfigContinuedUploads": True,
        "statusAndLogsRedacted": True,
        "consoleStatus": True,
        "rconStatusAndReload": True,
        "player": player_result,
        "reenabledMetrics": reenabled_metrics,
        "continuedMetrics": continuing_metrics,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--name", required=True)
    parser.add_argument("--minecraft-version", required=True)
    parser.add_argument("--server-dir", required=True)
    parser.add_argument("--server-command", required=True, help="JSON array of executable and arguments")
    parser.add_argument("--java", default="java")
    parser.add_argument("--sidecar", help="Vanilla sidecar JAR; commands are out of scope")
    parser.add_argument("--skip-player", help="Record why the client-level permission check is unavailable")
    parser.add_argument("--console-only", action="store_true", help="use server console instead of RCON")
    parser.add_argument("--startup-timeout", type=int, default=300)
    args = parser.parse_args()

    server_dir = Path(args.server_dir).resolve()
    if not server_dir.is_dir():
        raise SystemExit("server directory does not exist: {}".format(server_dir))
    write_server_files(server_dir)

    received = queue.Queue()
    receiver = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    receiver.received = received.put
    receiver_thread = threading.Thread(target=receiver.serve_forever, daemon=True)
    receiver_thread.start()
    write_config(server_dir / "config" / "aserith-metrics.toml", receiver.server_port)

    server = None
    try:
        command = json.loads(args.server_command)
        server = ServerProcess(command, server_dir, server_dir / "headless-test.log")
        server.wait_for(lambda line: re.search(r"Done \(.*\)!", line) is not None,
                        args.startup_timeout, "server startup")
        time.sleep(1)
        if args.sidecar:
            result = run_sidecar(args, receiver, received, server, server_dir)
        else:
            if not args.console_only:
                wait_rcon()
            result = run_commands(args, received, server, server_dir, receiver.server_port)
        print(json.dumps({"name": args.name, "minecraftVersion": args.minecraft_version,
                          "result": "PASS", "details": result}, separators=(",", ":")))
    finally:
        if server is not None and server.process.poll() is None:
            try:
                if args.sidecar:
                    server.send_console("stop")
                else:
                    rcon("stop")
                server.process.wait(timeout=30)
            except Exception:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(server.process.pid), "/T", "/F"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                else:
                    server.process.terminate()
                try:
                    server.process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    server.process.kill()
                    server.process.wait(timeout=5)
        if server is not None:
            server.close_log()
        receiver.shutdown()
        receiver.server_close()
        receiver_thread.join(timeout=5)


if __name__ == "__main__":
    main()

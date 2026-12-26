"""Loopback only: parse-generated clients vs independent Xray inbound fixtures.

Run with XRAY_BINARY, KILINK_TRAFFIC_QA/subscriptions and optionally the Linux xray_fd bridge.
Temporary TLS material is used only by the two desktop processes.
"""
import json
import socket
import subprocess
import sys
import tempfile
from contextlib import contextmanager, nullcontext
from pathlib import Path

LOCAL = "127.0.0.1"
USER = {"id": "97305c7a-89c0-4b00-8673-604f63c64f54"}
SERVERS = {
    "vless": ("vless", {"clients": [USER], "decryption": "none"}),
    "vmess": ("vmess", {"clients": [USER]}),
    "ss": ("shadowsocks", {"method": "aes-128-gcm", "password": "sample"}),
    "trojan": ("trojan", {"clients": [{"password": "sample"}]}),
    "hy2": ("hysteria", {"version": 2, "users": [{"auth": "sample"}]}),
}


def stream(name, folder):
    if name in ("hy2", "trojan"):
        config = {"security": "tls", "tlsSettings": {"certificates": [{
            "certificateFile": str(folder / "test.crt"), "keyFile": str(folder / "test.key"),
        }]}}
        if name == "hy2":
            config.update(network="hysteria", hysteriaSettings={"version": 2})
            config["tlsSettings"]["alpn"] = ["h3"]
        return config
    return {
        "vless-ws": {"network": "ws", "wsSettings": {"path": "/demo"}},
        "ss-ws": {"network": "ws", "wsSettings": {"path": "/ws"}},
        "vless-grpc": {"network": "grpc", "grpcSettings": {"serviceName": "tunnel"}},
        "vless-xhttp": {"network": "xhttp", "xhttpSettings": {"path": "/api"}},
        "vless-upgrade": {"network": "httpupgrade", "httpupgradeSettings": {"path": "/api"}},
    }.get(name, {"network": "tcp"})


@contextmanager
def running(binary, folder, role, config, bridge=None):
    config["log"] = {"loglevel": "info"}
    path = folder / f"{role}.json"
    path.write_text(json.dumps(config))
    cmd = [bridge, binary, "--probe"] if bridge else [binary, "run", "-c", path]
    with path.open("rb") as source, subprocess.Popen(
            cmd, stdin=source, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as proc:
        started = []
        try:
            for line in proc.stdout:
                started.append(line)
                if b"started" in line:
                    break
            else:
                raise RuntimeError(f"{role} did not start")
            yield
        except Exception:
            proc.terminate()
            print(role, (b"".join(started) + proc.communicate(timeout=4)[0]).decode(errors="replace")[-2400:],
                  file=sys.stderr)
            raise
        finally:
            proc.terminate()
            proc.wait(timeout=4)


def exercise(binary, fixture, folder, bridge):
    name = fixture.stem
    client = json.loads(fixture.read_text())
    outbound = client["outbounds"][0]
    assert outbound["settings"]["address"] == LOCAL
    relay = name == "vless-uplink"
    assert len(client["outbounds"]) == (2 if relay else 1)
    assert len(client["inbounds"]) == 1
    assert client["inbounds"][0]["listen"] == LOCAL
    protocol, settings = SERVERS[name.split("-")[0]]
    assert protocol == outbound["protocol"]
    with socket.create_server((LOCAL, 0)) as sink:
        sink.settimeout(6)
        with socket.create_server((LOCAL, 0)) as front, socket.create_server((LOCAL, 0)) as back:
            port = front.getsockname()[1]
            upstream = back.getsockname()[1]
        client["inbounds"][0]["port"] = port
        outbound["settings"]["port"] = upstream
        if name in ("hy2", "trojan"):
            tls = outbound["streamSettings"]["tlsSettings"]
            tls.update(disableSystemRoot=True, certificates=[
                {"usage": "verify", "certificateFile": str(folder / "test.crt")}])
        server = {
            "inbounds": [{"listen": LOCAL, "port": upstream, "protocol": protocol,
                          "settings": settings, "streamSettings": stream(name, folder)}],
            "outbounds": [{"protocol": "freedom", "settings": {
                "firewall": [{"action": "allow", "network": "tcp", "ip": [LOCAL + "/32"],
                              "port": sink.getsockname()[1]}, {"action": "block"}],
                "redirect": f"{LOCAL}:{sink.getsockname()[1]}"}}],
        }
        extra = nullcontext()
        if relay:
            assert outbound["streamSettings"]["sockopt"]["dialerProxy"] == "uplink"
            via = client["outbounds"][1]
            assert via["tag"] == "uplink" and via["settings"]["address"] == LOCAL
            with socket.create_server((LOCAL, 0)) as local:
                relay_port = local.getsockname()[1]
            via["settings"]["port"] = relay_port
            # Only the SOCKS hop can reach the real server. A direct dial must fail.
            with socket.create_server((LOCAL, 0)) as unused:
                outbound["settings"]["port"] = unused.getsockname()[1]
            extra = running(binary, folder, "uplink", {
                "inbounds": [{"listen": LOCAL, "port": relay_port, "protocol": "socks",
                              "settings": {"auth": "password", "accounts": [
                                  {"user": "kilink", "pass": "fixture"}]}}],
                "outbounds": [{"protocol": "freedom", "settings": {
                    "firewall": [{"action": "allow", "network": "tcp", "ip": [LOCAL + "/32"],
                                  "port": upstream}, {"action": "block"}],
                    "redirect": f"{LOCAL}:{upstream}"}}],
            })
        with (running(binary, folder, "server", server), extra, running(binary, folder, "client", client, bridge),
              socket.create_connection((LOCAL, port), timeout=6) as sock):
            sock.sendall(b"\x05\x01\x02")
            assert sock.recv(2, socket.MSG_WAITALL) == b"\x05\x02"
            sock.sendall(b"\x01\x05probe\x07fixture")
            assert sock.recv(2, socket.MSG_WAITALL) == b"\x01\x00"
            sock.sendall(b"\x05\x01\x00\x01" + socket.inet_aton(LOCAL) + b"\x00\x50")
            assert sock.recv(10, socket.MSG_WAITALL)[:2] == b"\x05\x00"
            body = f"KiLink test {name}".encode()
            sock.sendall(body)
            conn, _ = sink.accept()
            with conn:
                conn.settimeout(4)
                assert conn.recv(len(body), socket.MSG_WAITALL) == body
                conn.sendall(body[::-1])
                assert sock.recv(len(body), socket.MSG_WAITALL) == body[::-1]
        print(f"{name}: SOCKS auth, proxy, response PASS", flush=True)


def main(binary, samples, bridge=None):
    fixtures = sorted(Path(samples).glob("*.json"))
    assert len(fixtures) == 11
    with tempfile.TemporaryDirectory(dir=samples) as temp:
        folder = Path(temp).resolve()
        subprocess.run(["openssl", "req", "-newkey", "rsa:2048", "-noenc", "-x509",
                        "-keyout", folder / "test.key", "-out", folder / "test.crt",
                        "-days", "1", "-subj", "/CN=localhost", "-addext",
                        "subjectAltName=DNS:localhost,IP:127.0.0.1"], stderr=subprocess.PIPE, check=True)
        for fixture in fixtures:
            exercise(str(Path(binary).resolve()), fixture, folder, bridge)


if __name__ == "__main__":
    main(*sys.argv[1:])

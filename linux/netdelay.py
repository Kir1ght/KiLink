"""Time a TCP handshake to a configured endpoint. Do not send application data."""
import ipaddress
import json
import os
import socket
import ssl
import struct
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from http.client import HTTPException, HTTPResponse
from pathlib import Path

LIMIT = 12
SOCKET = "\0kilink.tcp-delay.v1"


def endpoint(node):
    settings = node["settings"]
    servers = settings.get("vnext") or settings.get("servers") or [settings]
    return servers[0].get("address", ""), servers[0].get("port", 0)


def uplink():
    """Choose the lowest metric physical IPv4 gateway. Never guess a tunnel."""
    devices = []
    for row in Path("/proc/net/route").read_text().splitlines()[1:]:
        fields = row.split()
        if len(fields) < 8 or fields[1] != "00000000" or fields[7] != "00000000":
            continue
        dev = fields[0]
        if int(fields[3], 16) & 1 and (Path("/sys/class/net") / dev / "device").exists():
            devices.append((int(fields[6]), dev))
    if not devices:
        raise OSError("No physical IPv4 gateway")
    return min(devices)[1].encode() + b"\0"


def addresses(host, device, timeout):
    """DoH bootstrap on the same interface, outside both system DNS and HTTP proxies."""
    try:
        return [ipaddress.ip_address(host)]
    except ValueError:
        pass
    name = host.encode("idna")
    if not name or not name.replace(b".", b"").replace(b"-", b"").isalnum():
        return []
    for server in ("1.1.1.1", "1.0.0.1"):
        try:
            with socket.socket() as raw:
                raw.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, device)
                raw.settimeout(timeout)
                raw.connect((server, 443))
                with ssl.create_default_context().wrap_socket(raw, server_hostname=server) as tls:
                    tls.sendall(b"GET /dns-query?type=A&name=" + name + b" HTTP/1.1\r\nHost: " +
                                server.encode() + b"\r\nAccept: application/dns-json\r\nConnection: close\r\n\r\n")
                    with HTTPResponse(tls) as response:
                        response.begin()
                        if response.status == 200:
                            data = json.loads(response.read(32768))
                            return [ipaddress.IPv4Address(a["data"]) for a in data.get("Answer", [])
                                    if a.get("type") == 1][:3]
        except (OSError, ValueError, KeyError, HTTPException, TypeError, AttributeError):
            continue
    return []


def latency(address, timeout=2):
    host, port = address
    if not isinstance(host, str) or not 1 <= len(host) <= 253 or not isinstance(port, int) or not 1 <= port <= 65535:
        return -1
    try:
        device = uplink()
        candidates = addresses(host, device, timeout)
    except (OSError, ValueError, OverflowError):
        return -1
    for ip in candidates:
        try:
            if ip.version != 4 or not ip.is_global or ip.is_multicast or ip.is_reserved:
                continue
            with socket.socket() as sock:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, device)
                sock.settimeout(timeout)
                started = time.monotonic()
                sock.connect((str(ip), port))
                return max(1, round((time.monotonic() - started) * 1000))
        except (OSError, ValueError):
            continue
    return -1


def peer(sock):
    return struct.unpack("3i", sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[1]


def remote(targets, uid):
    with socket.socket(socket.AF_UNIX) as conn:
        conn.settimeout(12)
        conn.connect(SOCKET)
        if peer(conn) != uid:
            raise OSError("Not the KiLink worker")
        conn.sendall(json.dumps(targets).encode())
        conn.shutdown(socket.SHUT_WR)
        with conn.makefile("rb") as stream:
            result = json.loads(stream.read(1024))
        if not isinstance(result, list) or len(result) != len(targets) or not all(type(v) is int for v in result):
            raise ValueError
        return result


def serve(uid):
    # The desktop UID has a fail-closed routing rule. Only this unprivileged
    # service UID can measure during a session. No payload or open socket is returned.
    with socket.socket(socket.AF_UNIX) as listener, ThreadPoolExecutor(max_workers=8) as pool:
        listener.bind(SOCKET)
        listener.listen(2)
        while True:
            conn, _ = listener.accept()
            with conn:
                try:
                    if peer(conn) != uid:
                        continue
                    conn.settimeout(2)
                    with conn.makefile("rb") as stream:
                        targets = json.loads(stream.read(8192))
                    if not isinstance(targets, list) or not 1 <= len(targets) <= 8 or not all(
                        isinstance(t, list) and len(t) == 2 and isinstance(t[0], str) and type(t[1]) is int
                        for t in targets
                    ):
                        continue
                    conn.sendall(json.dumps(list(pool.map(latency, targets))).encode())
                except (OSError, ValueError, TypeError):
                    continue


def main():
    # This worker runs as the Xray service account, outside the desktop UID's TUN.
    # It only receives unique host/port pairs; no subscription URLs or credentials.
    if not 0 < os.geteuid() < 1000:
        raise SystemExit(1)
    if len(sys.argv) == 3 and sys.argv[1] == "--serve":
        return serve(int(sys.argv[2]))
    targets = json.loads(sys.stdin.buffer.readline(32768))
    if not isinstance(targets, list) or not 1 <= len(targets) <= LIMIT:
        raise SystemExit(1)
    with ThreadPoolExecutor(max_workers=len(targets)) as workers:
        jobs = {workers.submit(latency, address, .8): i for i, address in enumerate(targets)}
        for job in as_completed(jobs):
            print(jobs[job], job.result(), flush=True)


if __name__ == "__main__":
    main()

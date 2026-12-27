"""Time a TCP handshake to a configured endpoint. Do not send application data."""
import ipaddress
import json
import os
import socket
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed

LIMIT = 12


def endpoint(node):
    settings = node["settings"]
    servers = settings.get("vnext") or settings.get("servers") or [settings]
    return servers[0].get("address", ""), servers[0].get("port", 0)


def latency(address, timeout=2):
    host, port = address
    if not isinstance(host, str) or not 1 <= len(host) <= 253 or not isinstance(port, int) or not 1 <= port <= 65535:
        return -1
    try:
        addresses = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except (OSError, ValueError, OverflowError):
        return -1
    for family, kind, proto, _, remote in addresses:
        try:
            ip = ipaddress.ip_address(remote[0])
            if not ip.is_global or ip.is_multicast or ip.is_reserved:
                continue
            with socket.socket(family, kind, proto) as sock:
                sock.settimeout(timeout)
                started = time.monotonic()
                sock.connect(remote)
                return max(1, round((time.monotonic() - started) * 1000))
        except (OSError, ValueError):
            continue
    return -1


def main():
    # This worker runs as the Xray service account, outside the desktop UID's TUN.
    # It only receives unique host/port pairs; no subscription URLs or credentials.
    if not 0 < os.geteuid() < 1000:
        raise SystemExit(1)
    targets = json.loads(sys.stdin.buffer.readline(32768))
    if not isinstance(targets, list) or not 1 <= len(targets) <= LIMIT:
        raise SystemExit(1)
    with ThreadPoolExecutor(max_workers=len(targets)) as workers:
        jobs = {workers.submit(latency, address, .8): i for i, address in enumerate(targets)}
        for job in as_completed(jobs):
            print(jobs[job], job.result(), flush=True)


if __name__ == "__main__":
    main()

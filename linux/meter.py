"""Interface byte accounting. No addresses, timestamps or connection logs on disk."""
import contextlib
import json
import os
import time
from pathlib import Path

DEVICE = Path("/sys/class/net/kilink0")
TOTAL = Path("/var/lib/kilink/bytes")
PROXY = Path("/run/kilink.proxy")


def proxy_counters():
    index, down, up = json.loads(PROXY.read_text())
    return index, down, up


def add_proxy(usage, previous):
    index, down, up = proxy_counters()
    value = [index, down + max(0, usage[0] - previous[0]), up + max(0, usage[1] - previous[1])]
    tmp = PROXY.with_suffix(".tmp")
    tmp.write_text(json.dumps(value))
    tmp.chmod(0o644)
    tmp.replace(PROXY)


def completed():
    try:
        value = json.loads(TOTAL.read_text())
        if isinstance(value, list) and len(value) == 2 and all(type(n) is int and n >= 0 for n in value):
            return value
    except (OSError, ValueError):
        pass
    return [0, 0]


def counters():
    try:
        index = int((DEVICE / "ifindex").read_text())
        rx, tx = (int((DEVICE / "statistics" / name).read_text()) for name in ("rx_bytes", "tx_bytes"))
        if index == int((DEVICE / "ifindex").read_text()):
            return index, rx, tx
    except (OSError, ValueError):
        pass
    return 0, 0, 0


def sample(active):
    index, rx, tx = counters() if active else (0, 0, 0)
    if active and not index:
        with contextlib.suppress(ValueError, OSError):
            index, rx, tx = proxy_counters()
    return {"index": index, "down": rx, "up": tx, "total": sum(completed()) + rx + tx,
            "time": time.monotonic()}


@contextlib.contextmanager
def account(proxy=False):
    # Read once while the supervisor still owns the TUN, even if the core has exited.
    if proxy:
        PROXY.write_text(json.dumps([-time.monotonic_ns() // 1000000, 0, 0]))
        PROXY.chmod(0o644)
    try:
        yield
    finally:
        if os.geteuid() == 0:
            _, rx, tx = proxy_counters() if proxy else counters()
            if proxy:
                PROXY.unlink(missing_ok=True)
            if rx or tx:
                with contextlib.suppress(OSError):
                    down, up = completed()
                    temp = TOTAL.with_suffix(".new")
                    temp.write_text(json.dumps([down + rx, up + tx]))
                    temp.chmod(0o644)
                    temp.replace(TOTAL)

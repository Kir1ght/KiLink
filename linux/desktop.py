"""Opt-in SOCKS integration, running as the desktop user, outside the VPN service."""
import fcntl
import json
import os
import subprocess
import sys
import time
from pathlib import Path

SCHEMA = "org.gnome.system.proxy"
STATUS = Path("/run/kilink.status")
RUNTIME = Path(f"/run/user/{os.getuid()}")
BACKUP = Path(os.environ.get("XDG_STATE_HOME") or Path.home() / ".local/state") / "kilink/proxy.json"
LOCK = RUNTIME / "kilink-settings.lock"


def setting(key, value=None):
    schema, _, name = key.rpartition(".")
    args = ["/usr/bin/gsettings", "get" if value is None else "set", SCHEMA + ("." + schema if schema else ""), name]
    if value is not None:
        args.append(value)
    return subprocess.run(args, check=True, capture_output=True, timeout=4, text=True).stdout.strip()


def restore():
    if not BACKUP.exists():
        return
    before, ours = json.loads(BACKUP.read_text())
    # Never overwrite changes made by the user or a different proxy manager.
    endpoint_changed = any(setting(key) != ours[key] for key in ("socks.host", "socks.port"))
    if endpoint_changed and setting("mode") == ours["mode"]:
        BACKUP.unlink()
        return
    for key in ("mode", "socks.port", "socks.host"):
        if setting(key) == ours[key]:
            setting(key, before[key])
    BACKUP.unlink()


def activate(port):
    if BACKUP.exists() or setting("mode") != "'none'":
        raise ValueError
    if any(setting(proto + ".host") != "''" for proto in ("http", "https", "ftp")):
        raise ValueError
    ours = {"socks.host": "'127.0.0.1'", "socks.port": str(port), "mode": "'manual'"}
    before = {key: setting(key) for key in ours}
    BACKUP.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with BACKUP.open("x") as stream:
        os.fchmod(stream.fileno(), 0o600)
        json.dump([before, ours], stream)
    try:
        for key, value in ours.items():
            setting(key, value)
            if setting(key) != value:
                raise ValueError
    except BaseException:
        restore()
        raise


def update(port=None):
    with LOCK.open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if port is None:
            restore()
            return
        if STATUS.read_text() != "proxy":
            raise ValueError
        activate(port)
        try:
            subprocess.Popen(["/usr/bin/python", "-I", str(Path(__file__).resolve()), "--watch", str(BACKUP.stat().st_ino)],
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             start_new_session=True)
        except OSError:
            restore()
            raise


def watch(inode):
    while True:
        time.sleep(1)
        with LOCK.open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if not BACKUP.exists() or BACKUP.stat().st_ino != inode:
                return
            if not STATUS.exists() or STATUS.read_text() != "proxy" or subprocess.run(
                ["/usr/bin/systemctl", "is-active", "--quiet", "kilink.service"], check=False, timeout=4
            ).returncode:
                restore()
                return


if __name__ == "__main__" and sys.argv[1:2] == ["--watch"]:
    watch(int(sys.argv[2]))

#!/usr/bin/env python3
"""Kiritunnel VPS kit. All commands are local to the selected Linux host; no SSH client."""
import argparse
import hashlib
import ipaddress
import json
import os
import platform
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "mobile/app/src/main/assets"
ABIS = {"x86_64": "amd64", "amd64": "amd64", "aarch64": "arm64", "arm64": "arm64",
        "armv7l": "armv7", "armv7": "armv7", "armhf": "armv7"}
FIELDS = ("main_password", "web_login", "web_password", "web_path")


def asset(machine):
    abi = ABIS.get(machine.lower())
    if not abi:
        raise ValueError(f"Unsupported Linux architecture: {machine}")
    name = "csqtt-linux-" + abi
    release = json.loads((ASSETS / "csqtt.server-provenance.json").read_text())
    artifact = next(v for v in release["artifacts"] if v["assetName"] == name)
    binary = ASSETS / name
    data = binary.read_bytes()
    if (len(data) != artifact["binarySize"] or hashlib.sha256(data).hexdigest() !=
            artifact["binarySha256"].lower() or data[:4] != b"\x7fELF"):
        raise ValueError(f"Invalid server artifact: {name}")
    return binary, release["wireProtocolRevision"], release["version"]


def new_config(path):
    data = {field: secrets.token_urlsafe(24) for field in FIELDS}
    data["web_login"] = "kiri"
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as stream:
        json.dump(data, stream, indent=2)
        stream.write("\n")


def credentials(path):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)) as src:
        info = os.fstat(src.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077 or info.st_size > 8192:
            raise ValueError("Credentials must be a private regular file (chmod 600; <= 8 KiB)")
        obj = json.load(src)
    # Strictly portable for systemd and Docker env files. 'init' always produces safe values.
    if not isinstance(obj, dict) or set(obj) != set(FIELDS) or any(
        not isinstance(obj[k], str) or not re.fullmatch(r"[a-zA-Z0-9._~-]{1,160}", obj[k])
        for k in FIELDS
    ) or min(len(obj[k]) for k in ("main_password", "web_password")) < 16:
        raise ValueError("Invalid credentials file; use init to generate one")
    return obj


def installer(stage, action, settings):
    # No inherited CSQTT overrides (explicit host/ports/instance only).
    env = {k: v for k, v in os.environ.items() if not k.startswith("CSQTT_")}
    env.update(settings)
    return subprocess.run(["bash", str(stage / "deploy.sh"), action], env=env, check=False).returncode


def health(instance, runtime, peer, web, run=subprocess.run):
    service, iface = ("csqtt25", "csqtt25") if instance == "side" else ("csqtt", "csqtt1")
    def check(cmd):
        result = run(cmd, capture_output=True, text=True, timeout=8)
        return result.returncode == 0, result.stdout.strip()
    if runtime == "docker":
        ok, value = check(["docker", "inspect", "-f", "{{.State.Running}}", service])
        running = ok and value == "true"
    else:
        running, _ = check(["systemctl", "is-active", "--quiet", service])
    device, _ = check(["ip", "link", "show", "dev", iface])
    u, udp = check(["ss", "-H", "-lun", f"sport = :{peer}"])
    t, tcp = check(["ss", "-H", "-ltn", f"sport = :{web}"])
    results = (("runtime", running), ("TUN", device), ("UDP", u and bool(udp)), ("panel", t and bool(tcp)))
    print(" | ".join(f"{key}: {'ok' if ok else 'NOT READY'}" for key, ok in results))
    return 0 if all(value for _, value in results) else 1


def main(args=None):
    cli = argparse.ArgumentParser(description="Kiritunnel • local Linux VPS installation")
    cli.add_argument("action", choices=["plan", "init", "install", "update", "status", "health"], nargs="?", default="plan")
    cli.add_argument("--config", type=Path, default=Path("kiritunnel.private.json"))
    cli.add_argument("--instance", choices=["main", "side"], default="main")
    cli.add_argument("--runtime", choices=["systemd", "docker"], default="systemd")
    cli.add_argument("--peer-port", type=int)
    cli.add_argument("--web-port", type=int)
    cli.add_argument("--ssh-port", type=int, default=22)
    cli.add_argument("--public-ip", type=ipaddress.IPv4Address)
    cli.add_argument("--apply", action="store_true", help="allow changes to this VPS")
    a = cli.parse_args(args)
    if a.action == "init":
        new_config(a.config)
        print(f"Credentials created: {a.config}. Do not share the file.")
        return 0
    side = a.instance == "side"
    peer = (46100 if side else 46000) if a.peer_port is None else a.peer_port
    web = (46102 if side else 46002) if a.web_port is None else a.web_port
    if not (all(1 <= n <= 65535 for n in (peer, web, a.ssh_port)) and
            len({peer, web, a.ssh_port}) == 3 and 80 not in (peer, web)):
        cli.error("ports must be distinct, 1..65535; TCP/80 is reserved")
    binary, revision, version = asset(platform.machine())
    cfg = Path("/etc/csqtt25" if side else "/etc/csqtt")
    print(f"Kiritunnel • {version} / {revision} • {binary.name}\n"
          f"Instance: {a.instance} ({cfg}); runtime: {a.runtime}; UDP/{peer}, TCP/{web}; SSH/{a.ssh_port}",
          flush=True)
    if a.action == "plan":
        print("Read-only. No network or service changes.")
        return 0
    if platform.system() != "Linux" or os.geteuid() != 0:
        cli.error("run this command on your Linux VPS as root")
    if a.action == "health":
        return health(a.instance, a.runtime, peer, web)
    if a.action != "status" and not a.apply:
        cli.error("no changes made; review plan, take a VPS snapshot, then pass --apply")
    if a.action in ("install", "update") and a.public_ip is None:
        cli.error("--public-ip is required (public IPv4 of your own server)")
    if a.action == "install" and (cfg.exists() or cfg.is_symlink()):
        cli.error(f"{cfg} already exists. Use update; clean installs never replace an existing configuration.")
    if a.action == "update" and not all((cfg / x).is_file() for x in ("csqtt.env", "deploy-overrides.json")):
        cli.error(f"No existing profile in {cfg}. Not falling back to an install.")
    settings = {
        "CSQTT_INSTANCE": a.instance, "CSQTT_DEPLOY_MODE": a.runtime,
        "CSQTT_PEER_PORT": str(peer), "CSQTT_WEB_PORT": str(web), "CSQTT_SSH_PORT": str(a.ssh_port),
    }
    if a.public_ip is not None:
        settings["CSQTT_PUBLIC_IP"] = str(a.public_ip)
    with tempfile.TemporaryDirectory(prefix="kiritunnel.", dir="/tmp") as tmp:
        stage = Path(tmp)
        shutil.copyfile(ASSETS / "deploy.sh", stage / "deploy.sh")
        if a.action != "status":
            shutil.copyfile(binary, stage / "server.bin")
        if a.action == "install":
            info = credentials(a.config)
            (stage / "web.env").write_text(
                f"CSQTT_WEB_USER={info['web_login']}\nCSQTT_WEB_PASS={info['web_password']}\n"
                f"CSQTT_WEB_SECRET_PATH={info['web_path']}\nCSQTT_PUBLIC_IP={a.public_ip}\n")
            (stage / "overrides.json").write_text(json.dumps({"main_password": info["main_password"]}))
        return installer(stage, a.action, settings)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        sys.exit(main())
    except (OSError, KeyError, ValueError, StopIteration, subprocess.TimeoutExpired) as error:
        sys.exit(f"Kiritunnel: {error}")

#!/usr/bin/python -I
"""Foreground supervisor for kilink.service. Only the supervisor manages routes."""
import base64
import contextlib
import fcntl
import ipaddress
import json
import os
import pwd
import re
import secrets
import select
import signal
import socket
import ssl
import stat
import struct
import subprocess
import sys
import time
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from pathlib import Path

if __name__ == "__main__":
    sys.path.insert(0, "/usr/lib/kilink")

import meter
import netdelay
import routing

DEVICE = "kilink0"
TABLE = "22490"
CONFIG = "/etc/kilink/config.json"
EXAMPLE = "/usr/share/kilink/config.example.json"
IP = "/usr/bin/ip"
XRAY = "/usr/bin/xray"
VK = "/usr/lib/kilink/client"
MANUAL = "/run/kilink.manual"
STATUS = "/run/kilink.status"
HELP = f"""KiLink · фоновая служба для Arch Linux

  kilink                      Открыть локальную веб-панель без запуска VPN
  kilink panel                Открыть панель и в консольном сеансе
  kilink --close-panel        Завершить только веб-панель текущего пользователя
  kilink status               Состояние службы
  kilink start | kilink stop  Подключить или отключить сохранённый профиль

В панели: откройте профиль и добавьте подписку или ссылку участника.
Для настройки вручную:
  sudo kilink --init          Создать шаблон, сохранив существующий профиль
  sudoedit {CONFIG}
  sudo kilink --check         Проверить файл без подключения

Укажите свой сервер в nodes (auto / direct) или заполните vk (режим vk).
Пример из пакета не подключается к интернету.

Управление после настройки:
  systemctl status kilink       Состояние службы
  kilink start                  Подключить выбранный вручную режим
  sudo systemctl stop kilink    Отключить VPN
  sudo systemctl enable kilink  Включить автозапуск при загрузке

Инструкция: /usr/share/doc/kilink/README.md"""


def require(condition):
    if not condition:
        raise ValueError("Invalid KiLink configuration or session")


def check_config(config):
    routing.policy(config.get("routing", {}))
    check_network(config.get("network", {}))
    require(type(config["uid"]) is int and 1000 <= config["uid"] < 65534)
    mode = config["mode"]
    require(mode in ("auto", "direct", "vk"))
    if mode == "vk":
        vk = config["vk"]
        host, port = vk["peer"].rsplit(":", 1)
        try:
            address = ipaddress.ip_address(host.strip("[]"))
        except ValueError:
            require(len(host) <= 253 and host.lower() != "localhost" and
                    all(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9-]{0,62}", label) for label in host.split(".")))
        else:
            require(not (address.is_loopback or address.is_unspecified or address.is_multicast))
        require(port.isdigit() and 1 <= int(port) <= 65535)
        token = vk.get("token") or config.get("vk_account", {}).get("token")
        credential = vk.get("hashes") or token
        # A participant link may be saved before login or kept after signing out.
        values = [vk["password"]]
        if credential:
            values.append(credential)
        for value in values:
            require(isinstance(value, str) and 0 < len(value) < 16000 and "\0" not in value)
        require(not (vk.get("hashes") and vk.get("token")))
        require(type(vk.get("workers", 4)) is int and 1 <= vk.get("workers", 4) <= 32)
    else:
        nodes = config["nodes"]
        require(isinstance(nodes, list) and 1 <= len(nodes) <= 512)
        if "groups" in config:
            groups, sources = config["groups"], config.get("sources", [])
            require(isinstance(groups, list) and len(groups) == len(nodes))
            require(isinstance(sources, list) and len(sources) <= 128)
            require(all(type(g) is int and -1 <= g < len(sources) for g in groups))
        for node in nodes:
            require(node["protocol"] in ("vless", "vmess", "trojan", "shadowsocks", "hysteria"))
            require(isinstance(node["settings"], dict))
        index = config.get("selected", 0)
        require(type(index) is int and 0 <= index < len(nodes))
    return config


def read_config(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o077:
            raise SystemExit(f"KiLink: {path} должен быть обычным файлом root с правами 0600.")
        require(info.st_size <= 1024 * 1024)
        return check_config(json.load(stream))


def caller_uid():
    uid = os.environ.get("SUDO_UID") or os.environ.get("PKEXEC_UID", "")
    if not uid.isdecimal() or not 1000 <= int(uid) < 65534:
        raise SystemExit("KiLink: запустите команду из-под обычного пользователя.")
    return int(uid)


@contextlib.contextmanager
def profile_dir():
    directory = os.path.dirname(CONFIG)
    try:
        os.mkdir(directory, 0o700)
    except FileExistsError:
        pass
    parent = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        info = os.fstat(parent)
        if info.st_uid != 0 or info.st_mode & 0o022:
            raise SystemExit(f"KiLink: проверьте владельца root и права 0700 на {directory}.")
        fcntl.flock(parent, fcntl.LOCK_EX)
        yield parent
    finally:
        os.close(parent)


def init_config():
    uid = caller_uid()
    with open(EXAMPLE, encoding="utf-8") as source:
        config = json.load(source)
    config["uid"] = uid
    data = json.dumps(check_config(config), indent=2) + "\n"
    name = os.path.basename(CONFIG)
    with profile_dir() as parent:
        try:
            fd = os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=parent)
        except FileExistsError:
            print(f"KiLink: {CONFIG} уже существует. Файл оставлен без изменений.")
        else:
            with os.fdopen(fd, "w", encoding="utf-8") as output:
                output.write(data)
            print(f"KiLink: создан шаблон для UID {uid}. VPN не запускался.")
    print(f"Укажите параметры сервера: sudoedit {CONFIG}\nПроверка: sudo kilink --check")


def profile_request(request, uid=None):
    """Local GUI pipe. Never put profiles on the command line or in the journal."""
    if uid is None:
        uid = caller_uid()
    name = os.path.basename(CONFIG)
    with profile_dir() as parent:
        try:
            info = os.stat(name, dir_fd=parent, follow_symlinks=False)
            current = read_config(CONFIG)
            require(current["uid"] == uid)
            revision = f"{info.st_ino}:{info.st_mtime_ns}"
        except FileNotFoundError:
            current, revision = None, ""
        if request["action"] == "read":
            return {"profile": current, "revision": revision}
        require(request["action"] == "save")
        if request["revision"] != revision:
            return {"error": "Профиль изменён. Загрузите его заново."}
        config = check_config(request["profile"])
        require(config["uid"] == uid)
        check_profile(config)
        if config.get("boot_mode"):
            check_profile(check_config(dict(config, mode=config["boot_mode"])))
        data = json.dumps(config, allow_nan=False).encode()
        require(len(data) <= 1024 * 1024)
        temp = f".profile-{secrets.token_hex(12)}"
        fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=parent)
        try:
            with os.fdopen(fd, "wb") as stream:
                stream.write(data)
                stream.flush()
                os.fsync(stream.fileno())
                info = os.fstat(stream.fileno())
            os.replace(temp, name, src_dir_fd=parent, dst_dir_fd=parent)
        finally:
            with contextlib.suppress(FileNotFoundError):
                os.unlink(temp, dir_fd=parent)
        return {"revision": f"{info.st_ino}:{info.st_mtime_ns}"}


def check_profile(config):
    if config["mode"] == "vk":
        vk = config["vk"]
        if vk["peer"] == "192.0.2.1:9000" or any(
            vk.get(key, "").startswith("REPLACE_WITH_") for key in ("hashes", "password")
        ):
            raise SystemExit(f"KiLink: замените пример vk.peer, vk.hashes и vk.password в {CONFIG}.")
    else:
        for node in config["nodes"]:
            text = json.dumps(node)
            if '"vpn.example.org"' in text or '"00000000-0000-4000-8000-000000000001"' in text:
                raise SystemExit(f"KiLink: в nodes остался пример. Укажите свой сервер в {CONFIG}.")


def ip(*args, check=True):
    return subprocess.run([IP, *args], check=check, timeout=5, capture_output=True).stdout


def rules(uid, family):
    selector = ["uidrange", f"{uid}-{uid}"]
    yield [family, "rule", "add", "priority", "12491", *selector, "unreachable"]
    yield [family, "rule", "add", "priority", "12490", *selector, "lookup", TABLE]


def add_rule(stack, rule):
    # A stop between the kernel accepting a rule and registering its undo
    # would leave the desktop user's traffic blocked after systemctl stop.
    old = signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGTERM, signal.SIGINT})
    try:
        ip(*rule)
        stack.callback(ip, rule[0], "rule", "del", *rule[3:], check=False)
    finally:
        signal.pthread_sigmask(signal.SIG_SETMASK, old)


@contextlib.contextmanager
def tunnel(uid, vk):
    # An exclusive TUN prevents accidental reuse of a foreign persistent interface.
    with open("/dev/net/tun", "r+b", buffering=0) as tun, contextlib.ExitStack() as stack:
        flags = 0x0001 | 0x1000 | 0x8000  # IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL
        fcntl.ioctl(tun, 0x400454CA, struct.pack("16sH22x", DEVICE.encode(), flags))
        ip("link", "set", DEVICE, "mtu", "1280", "up")
        for family in ("-4", "-6"):
            entries = json.loads(ip("-j", family, "rule", "show"))
            require(all(r.get("priority") not in (12490, 12491) for r in entries))
            require(not ip(family, "route", "show", "table", TABLE, check=False).strip())
            for rule in rules(uid, family):
                add_rule(stack, rule)
        if not vk:
            ip("addr", "add", "198.18.249.1/32", "dev", DEVICE)
            ip("-6", "addr", "add", "fd00:249::1/128", "dev", DEVICE, "nodad")
            for family in ("-4", "-6"):
                ip(family, "route", "add", "default", "dev", DEVICE, "table", TABLE)
        yield tun.fileno()


@contextlib.contextmanager
def child(command, env, account, fds=(), output=subprocess.DEVNULL):
    process = subprocess.Popen(
        command, env=env, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.DEVNULL,
        user=account.pw_uid, group=account.pw_gid, extra_groups=[], pass_fds=fds, cwd="/",
    )
    try:
        yield process
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()
        process.stdin.close()
        if process.stdout:
            process.stdout.close()


def check_network(net):
    require(isinstance(net, dict) and not net.keys() - {"capture", "port", "dns", "mtu"})
    require(net.get("capture", "tun") in ("tun", "proxy", "both"))
    for key, default, low, high in (("mtu", 1280, 1280, 1500), ("port", 10809, 1024, 65535)):
        value = net.get(key, default)
        require(type(value) is int and low <= value <= high)
    if net.get("dns"):
        address = ipaddress.ip_address(net["dns"])
        require(isinstance(net["dns"], str) and address.is_global and not address.is_multicast and "%" not in net["dns"])


def transport(node):
    out = {k: v for k, v in node.items() if k != "kiTitle"}
    if node.get("protocol") != "freedom":
        stream = dict(out.get("streamSettings", {}))
        stream["sockopt"] = dict(stream.get("sockopt", {}), domainStrategy="ForceIPv4")
        out["streamSettings"] = stream
    return out


def dns_config(nodes, preferred=None, routes=()):
    # Resolve only the VPN endpoint names outside the VPN. Both upstream
    # addresses are literals: the proxied resolver cannot bootstrap itself.
    bootstrap = set()
    for node in nodes:
        if not node.get("settings"):
            continue
        host, _ = netdelay.endpoint(node)
        download = node.get("streamSettings", {}).get("xhttpSettings", {}).get("extra", {}).get("downloadSettings", {})
        for value in (host, download.get("address")):
            if value:
                try:
                    ipaddress.ip_address(value)
                except ValueError:
                    bootstrap.add("full:" + value)
    servers = []
    if bootstrap:
        for address in ("1.1.1.1", "8.8.8.8"):
            servers.append({"address": f"https+local://{address}/dns-query", "domains": sorted(bootstrap),
                            "skipFallback": True, "finalQuery": address == "8.8.8.8"})
    resolvers = ["1.1.1.1", "8.8.8.8"]
    if preferred and preferred in ("1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9"):
        resolvers.insert(0, preferred)
    secure = [f"https://{addr}/dns-query" for addr in dict.fromkeys(resolvers)]
    # Freedom may resolve an HTTP Host/SNI again after destination override.
    # Mirror the ordered domain policy; a failed proxy lookup must never fall
    # through to a less specific direct suffix.
    if any(r["outboundTag"] == "direct" and r.get("domain") for r in routes):
        for rule in routes:
            if not rule.get("domain") or rule["outboundTag"] == "block":
                continue
            group = ["tcp+local://77.88.8.8:53"] if rule["outboundTag"] == "direct" else secure
            for url in group:
                servers.append({"address": url, "domains": rule["domain"], "skipFallback": True,
                                "finalQuery": url == group[-1]})
    servers.extend(secure)
    return {"servers": servers, "tag": "secure-dns", "queryStrategy": "UseIPv4", "disableFallbackIfMatch": True}


def dns_outbound(routes):
    # Reuse the ordered domain policy. A proxy exception within .ru must
    # never fall through to a direct resolver even on a failed DoH query.
    decisions = [{"action": "return", "qType": 28, "rCode": 0}]
    for route in routes:
        if "domain" in route:
            action = {"block": "return", "direct": "direct", "proxy": "hijack"}[route["outboundTag"]]
            decisions.append({"qType": 1, "domain": route["domain"], "action": action})
    decisions.append({"action": "hijack", "qType": 1})
    return {"protocol": "dns", "tag": "resolver", "settings": {
        "rewriteAddress": "77.88.8.8", "rewritePort": 53, "rules": decisions}}


def xray_config(node, port, password, routes=None, net=None):
    net = net or {}
    check_network(net)
    proxy = net.get("capture") == "proxy"
    routes = list(routes or [])
    # Only the captured data plane, never the health/metrics listener.
    # A user block also covers a DNS server's IP. Nothing else (including
    # explicit direct CIDRs) may divert port 53 away from the tunnel.
    dns_index = next((i for i, rule in enumerate(routes) if rule["outboundTag"] != "block"), len(routes))
    routes[dns_index:dns_index] = [
        {"type": "field", "inboundTag": ["desktop"], "port": "853", "outboundTag": "block"},
        {"type": "field", "inboundTag": ["desktop"], "ip": ["::/0"], "outboundTag": "block"},
        {"type": "field", "inboundTag": ["desktop"], "network": "udp", "port": "443", "outboundTag": "block"},
        {"type": "field", "inboundTag": ["desktop"], "port": "53", "outboundTag": "resolver"},
    ]
    config = {
        "log": {"loglevel": "none"},
        "inbounds": [
            {"protocol": "tun", "settings": {"name": DEVICE, "mtu": min(1360, net.get("mtu", 1280))}},
            {"protocol": "socks", "listen": "127.0.0.1", "port": port,
             "settings": {"auth": "password", "accounts": [{"user": "probe", "pass": password}]}},
        ],
        "outbounds": [dict(transport(node), tag="proxy"), dns_outbound(routes)],
        "dns": dns_config([node], net.get("dns"), routes),
    }
    mixed = {"protocol": "mixed", "listen": "127.0.0.1",
             "port": net.get("port", 10809), "settings": {"auth": "noauth"}}
    if proxy:
        config["inbounds"][0] = mixed
        config["inbounds"][1]["tag"] = "health"
        config.update(stats={}, metrics={"tag": "metrics"},
                      policy={"system": {"statsInboundUplink": True, "statsInboundDownlink": True}})
        routes.insert(0, {"type": "field", "inboundTag": ["health"], "port": "8080", "outboundTag": "metrics"})
    if routes:
        tun = config["inbounds"][0]
        tun["tag"] = "desktop"
        # A destination rewrite discards the original IP. Preserve it for explicit
        # user CIDRs, otherwise carry the sniffed domain to the exit.
        keep_ip = any("ip" in r and r["ip"] != ["::/0"] and
                      any(x not in routing.LAN and x != "geoip:ru" for x in r["ip"]) for r in routes)
        tun["sniffing"] = {"enabled": True, "routeOnly": keep_ip, "destOverride": ["http", "tls"]}
        for tag, protocol in (("direct", "freedom"), ("block", "blackhole")):
            if any(rule["outboundTag"] == tag for rule in routes):
                config["outbounds"].append({"tag": tag, "protocol": protocol,
                    "settings": {"domainStrategy": "ForceIPv4"} if tag == "direct" else {}})
        routes.append({"type": "field", "inboundTag": ["secure-dns"], "outboundTag": "proxy"})
        config["routing"] = {"domainStrategy": "AsIs", "rules": routes}
    if net.get("capture") == "both":
        mixed["tag"] = "local"
        if "sniffing" in config["inbounds"][0]:
            mixed["sniffing"] = config["inbounds"][0]["sniffing"]
        config["inbounds"].append(mixed)
        if routes:
            config["routing"]["rules"] = [
                dict(rule, inboundTag=["desktop", "local"])
                if rule.get("inboundTag") == ["desktop"] else rule
                for rule in routes
            ]
    return config


def verify(port, password, host, *, stats=False, timeout=5, context=None):
    # TLS handshake over an authenticated loopback SOCKS connection to this core.
    with socket.create_connection(("127.0.0.1", port), timeout=1 if stats else timeout) as conn:
        def exact(count):
            data = b""
            while len(data) < count:
                part = conn.recv(count - len(data))
                require(part)
                data += part
            return data

        conn.sendall(b"\x05\x01\x02")
        require(exact(2) == b"\x05\x02")
        conn.sendall(b"\x01\x05probe" + bytes([len(password)]) + password.encode())
        require(exact(2) == b"\x01\x00")
        conn.sendall(b"\x05\x01\x00\x03" + bytes([len(host)]) + host.encode() + struct.pack("!H", 8080 if stats else 443))
        require(exact(3) == b"\x05\x00\x00")
        kind = exact(1)[0]
        size = exact(1)[0] if kind == 3 else {1: 4, 4: 16}.get(kind)
        require(size)
        exact(size + 2)
        if stats:
            from http.client import HTTPException, HTTPResponse
            conn.sendall(b"GET /debug/vars HTTP/1.1\r\nHost: localhost\r\n\r\n")
            try:
                with HTTPResponse(conn) as response:
                    response.begin()
                    require(response.status == 200)
                    body = response.read(262144)
            except HTTPException as error:
                raise ValueError from error
            usage = json.loads(body)["stats"]["inbound"]["desktop"]
            return int(usage["downlink"]), int(usage["uplink"])
        with (context or ssl.create_default_context()).wrap_socket(conn, server_hostname=host) as tls:
            tls.sendall(f"GET /generate_204 HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode())
            with tls.makefile("rb") as response:
                require(response.readline(256).split()[1] in (b"200", b"204"))


def report(state, index=None, milliseconds=None, tcp=None):
    # Ephemeral non-secret status for the local panel, never server addresses.
    if os.geteuid() != 0:
        return
    with contextlib.suppress(OSError):
        fd = os.open(STATUS, os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW | os.O_WRONLY, 0o644)
        with os.fdopen(fd, "w") as stream:
            os.fchmod(fd, 0o644)
            if tcp is not None and milliseconds is None:
                milliseconds = 0
            stream.write(" ".join(str(v) for v in (state, index, milliseconds, tcp) if v is not None))


def run_xray(node, fd, account, routes, net=None, index=None, milliseconds=None, tcp=None, changed=lambda: False):
    password = secrets.token_hex(24)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    proxy = fd is None
    with child([XRAY, "run", "-format", "json", "-c", "stdin:"],
               {"XRAY_LOCATION_ASSET": routing.ASSETS, **({} if proxy else {"XRAY_TUN_FD": str(fd)})},
               account, () if proxy else (fd,)) as proc:
        proc.stdin.write(json.dumps(xray_config(node, port, password, routes, net)).encode())
        proc.stdin.close()
        failures = 0
        delay = .12
        warmup = time.monotonic() + 1
        deadline = 0
        previous = (0, 0)
        while proc.poll() is None:
            try:
                proc.wait(timeout=min(.25, delay))
                break
            except subprocess.TimeoutExpired:
                pass
            if changed():
                return
            if not proxy and time.monotonic() < deadline:
                continue
            if proxy and delay >= 1:
                try:
                    usage = verify(port, password, "localhost", stats=True)
                    meter.add_proxy(usage, previous)
                    previous = usage
                except (OSError, ValueError, KeyError, TypeError, IndexError):
                    pass
                if time.monotonic() < deadline:
                    continue
            for host in ("cp.cloudflare.com", "www.gstatic.com"):
                try:
                    verify(port, password, host)
                    if delay != 30:
                        print("Xray: туннель отвечает", flush=True)
                        report("proxy" if proxy else "online", index, milliseconds, tcp)
                    failures = 0
                    delay = 30
                    break
                except ConnectionRefusedError:
                    if time.monotonic() < warmup:
                        # The loopback listener may still be starting. Retry promptly.
                        break
                    continue
                except (OSError, ValueError, IndexError):
                    continue
            else:
                failures += 1
                delay = 3
                if failures >= 2:
                    break
            deadline = time.monotonic() + delay


def vk_address(line):
    prefix = b"__CSQTT_EVENT__|CONFIG|"
    if not line.startswith(prefix):
        return None
    fields = json.loads(line[len(prefix):])["config"].split(":")
    if fields[0] != "TUNCONF":
        return None
    addr = ipaddress.IPv4Address(fields[1])
    require(not (addr.is_multicast or addr.is_loopback or addr.is_unspecified or addr.is_reserved))
    return str(addr)


def send_tun(name, fd, pid, uid):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
        conn.settimeout(4)
        conn.connect("\0" + name)
        peer = struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        require(peer[:2] == (pid, uid))
        require(socket.send_fds(conn, [b"\x01"], [fd]) == 1 and conn.recv(1) == b"\x01")


def vk_command(profile, name):
    automatic = not profile.get("hashes")
    args = [VK, "--peer", profile["peer"], "--vk-auth-mode", "auto_js" if automatic else "vkcalls",
            "--tun-uds", name, "--workers", str(profile.get("workers", 4))]
    env = {"CSQTT_PASSWORD": profile["password"], "CSQTT_EVENTS": "1"}
    bootstrap = None
    if automatic:
        args.extend(["--vk-hash-mode", "auto_js"])
        payload = json.dumps({"token": profile["token"]}).encode()
        bootstrap = b"VK_JS_BOOTSTRAP:" + base64.b64encode(payload) + b"\n"
    else:
        env["KILINK_VK"] = profile["hashes"]
    return args, env, bootstrap


def run_vk(profile, fd, account, routes, changed=lambda: False):
    name = "kilink_" + secrets.token_hex(18)
    args, env, bootstrap = vk_command(profile, name)
    env["KILINK_TRAFFIC"] = routes
    with child(args, env, account, output=subprocess.PIPE) as proc:
        if bootstrap:
            proc.stdin.write(bootstrap)
            proc.stdin.flush()
        deadline = time.monotonic() + 120
        buffer = b""
        active = None
        # A short-lived client may already have exited with an unread error in the pipe.
        while not changed():
            if not active and time.monotonic() >= deadline:
                return
            if not select.select([proc.stdout], [], [], .25)[0]:
                continue
            chunk = os.read(proc.stdout.fileno(), 65536)
            if not chunk:
                return
            buffer += chunk
            require(len(buffer) <= 1024 * 1024)
            while b"\n" in buffer:
                line, buffer = buffer.split(b"\n", 1)
                if line.startswith(b"__CSQTT_EVENT__|ERROR|") and (b"vk_auth" in line or b"vk_limit" in line):
                    report("auth")
                    # Preserve the TUN until explicit stop. Repeated attempts can lock the account.
                    while not changed():
                        time.sleep(.25)
                    return
                if line.startswith(b"__CSQTT_EVENT__|TUN_LOST|"):
                    return
                address = vk_address(line)
                if not address or address == active:
                    continue
                if active:
                    return
                ip("-4", "addr", "flush", "dev", DEVICE)
                ip("-4", "addr", "add", address + "/32", "dev", DEVICE)
                send_tun(name, fd, proc.pid, account.pw_uid)
                ip("-4", "route", "replace", "default", "dev", DEVICE, "table", TABLE)
                active = address
                report("vk")
                print("VK Звонки: интерфейс передан клиенту", flush=True)


def candidates(config, failed):
    """Stay within the selected subscription and give untried nodes a turn."""
    first = config.get("selected", 0)
    count = len(config["nodes"])
    groups = config.get("groups", [-1] * count)
    group = [i for i in range(count) if groups[i] == groups[first]]
    pool = [i for i in group if i not in failed]
    if not pool:
        last = failed[-1]
        failed.clear()
        pool = [i for i in group if i != last] or group
    preferred = first if first in pool else pool[0]
    others = [i for i in pool if i != preferred]
    if len(others) >= netdelay.LIMIT:
        others = secrets.SystemRandom().sample(others, netdelay.LIMIT - 1)
    return [preferred, *others]


def direct_scores(nodes, pool, account):
    """Measure outside the TUN as the transport UID. Never relax the user's rules."""
    targets = {}
    for i in pool:
        node = nodes[i]
        if node.get("protocol") == "hysteria" or not node.get("settings"):
            continue
        try:
            host, port = netdelay.endpoint(node)
        except (IndexError, TypeError, KeyError, AttributeError):
            continue
        if isinstance(host, str) and 1 <= len(host) <= 253 and type(port) is int and 1 <= port <= 65535:
            targets.setdefault((host.lower(), port), []).append(i)
    if not targets:
        return {}
    indices = list(targets.values())
    payload = json.dumps(list(targets)).encode() + b"\n"
    command = ["/usr/bin/python", "-I", "-B", "/usr/lib/kilink/netdelay.py"]
    with child(command, {}, account, output=subprocess.PIPE) as proc:
        try:
            data, _ = proc.communicate(payload, timeout=1.3)
        except subprocess.TimeoutExpired as exc:
            # One hung resolver must not discard the completed handshakes.
            data = exc.output or b""
    scores = {}
    for line in data.splitlines(keepends=True):
        if not line.endswith(b"\n"):
            continue
        with contextlib.suppress(ValueError):
            slot, ms = map(int, line.split())
            if 0 <= slot < len(indices) and 0 < ms <= 1300:
                scores.update(dict.fromkeys(indices[slot], ms))
    return scores


def comparison_config(nodes, ports, password):
    # Each authenticated loopback listener has exactly one exit, with no direct route.
    config = {"log": {"loglevel": "none"}, "inbounds": [], "outbounds": [], "routing": {"rules": []},
              "dns": dns_config([nodes[i] for i in ports])}
    for index, port in ports.items():
        src, dst = f"in-{index}", f"out-{index}"
        config["inbounds"].append({
            "tag": src, "listen": "127.0.0.1", "port": port, "protocol": "socks",
            "settings": {"auth": "password", "accounts": [{"user": "probe", "pass": password}]},
        })
        config["outbounds"].append(dict(transport(nodes[index]), tag=dst))
        config["routing"]["rules"].append({"type": "field", "inboundTag": [src], "outboundTag": dst})
    return config


def fastest(nodes, pool, account):
    if len(pool) == 1:
        return pool[0], None, None
    direct = {}
    with contextlib.suppress(OSError, ValueError, subprocess.SubprocessError):
        direct = direct_scores(nodes, pool, account)
    fallback = min(pool, key=lambda i: direct.get(i, float("inf")))
    winner, https = fallback, None
    with contextlib.suppress(OSError, ValueError, subprocess.SubprocessError):
        winner, https = compare_https(nodes, pool, account, direct, fallback)
    return winner, https, direct.get(winner)


def compare_https(nodes, pool, account, direct, fallback):
    """HTTPS validates the exit. TCP to its actual endpoint determines preference."""
    password = secrets.token_hex(24)
    context = ssl.create_default_context()
    with contextlib.ExitStack() as stack:
        ports = {}
        for index in pool:
            sock = stack.enter_context(socket.socket())
            sock.bind(("127.0.0.1", 0))
            ports[index] = sock.getsockname()[1]
        payload = json.dumps(comparison_config(nodes, ports, password)).encode()

    def probe(port):
        begin = time.monotonic()
        try:
            verify(port, password, "cp.cloudflare.com", timeout=2, context=context)
        except (OSError, ValueError, IndexError):
            return None
        return max(1, round(1000 * (time.monotonic() - begin)))

    with (
        ThreadPoolExecutor(max_workers=len(pool)) as workers,
        child([XRAY, "run", "-format", "json", "-c", "stdin:"], {}, account) as proc,
    ):
        proc.stdin.write(payload)
        proc.stdin.close()
        deadline = time.monotonic() + 1
        while proc.poll() is None and time.monotonic() < deadline:
            try:
                with socket.create_connection(("127.0.0.1", ports[pool[0]]), timeout=.1):
                    break
            except OSError:
                time.sleep(.025)
        else:
            return fallback, None
        tasks = {workers.submit(probe, port): i for i, port in ports.items()}
        pending = set(tasks)
        deadline = time.monotonic() + 2.2
        times = {}
        while pending and (left := deadline - time.monotonic()) > 0:
            done, pending = wait(pending, timeout=left, return_when=FIRST_COMPLETED)
            for task in done:
                ms = task.result()
                if ms is not None:
                    times[tasks[task]] = ms
            if times:
                best = min(direct.get(i, float("inf")) for i in times)
                # Give closer endpoints time to authenticate even when a more distant
                # server has a faster onward route to the check site.
                if all(direct.get(tasks[task], float("inf")) >= best for task in pending):
                    deadline = min(deadline, time.monotonic() + .04)
        if times:
            winner = min(times, key=lambda i: (direct.get(i, float("inf")), times[i], pool.index(i)))
            return winner, times[winner]
    return fallback, None


def revision():
    try:
        info = os.stat(CONFIG, follow_symlinks=False)
        return info.st_ino, info.st_mtime_ns, info.st_ctime_ns
    except OSError:
        return None


def switch_interface(vk, mtu):
    # The unreachable rule for each family stays installed even during a mode change.
    for family in ("-4", "-6"):
        ip(family, "route", "flush", "table", TABLE)
        ip(family, "addr", "flush", "dev", DEVICE)
    ip("link", "set", DEVICE, "mtu", str(min(1360, mtu)))
    if not vk:
        ip("addr", "add", "198.18.249.1/32", "dev", DEVICE)
        ip("-6", "addr", "add", "fd00:249::1/128", "dev", DEVICE, "nodad")
        for family in ("-4", "-6"):
            ip(family, "route", "replace", "default", "dev", DEVICE, "table", TABLE)


def serve(config, initial=None):
    account = pwd.getpwnam("kilink")
    require(0 < account.pw_uid < 1000 and account.pw_gid != 0)
    uid = config["uid"]
    vk = config["mode"] == "vk"
    if not os.access(VK if vk else XRAY, os.X_OK):
        raise SystemExit("KiLink: установите клиент VK" if vk else "KiLink: установите xray")
    proxy = not vk and config.get("network", {}).get("capture") == "proxy"
    interface = contextlib.nullcontext() if proxy else tunnel(uid, vk)
    current = revision() if initial is None else initial

    def changed():
        return revision() != current

    # Route ownership is outside the retry loop: no child exit, invalid revision,
    # missing core or parse failure can unwind the caller's kill switch.
    worker = ["/usr/bin/python", "-I", "-B", "/usr/lib/kilink/netdelay.py", "--serve", str(uid)]
    with interface as fd, meter.account(proxy), child(worker, {}, account):
        while True:
            try:
                if changed():
                    candidate = revision()
                    fresh = load_settings(["--reload"])
                    require(fresh["uid"] == uid)
                    next_vk = fresh["mode"] == "vk"
                    next_proxy = not next_vk and fresh.get("network", {}).get("capture") == "proxy"
                    require(proxy == next_proxy)
                    if not proxy and next_vk != vk:
                        switch_interface(next_vk, fresh.get("network", {}).get("mtu", 1280))
                    vk, config, current = next_vk, fresh, candidate
                    if changed():
                        continue
                run_generation(config, fd, account, changed)
                continue
            except SystemExit as error:
                if not isinstance(error.code, str):
                    raise
            except (OSError, ValueError, TypeError, AttributeError, KeyError, IndexError, subprocess.SubprocessError):
                pass
            report("retry")
            time.sleep(1)


def run_generation(config, fd, account, changed):
    mode = config["mode"]
    vk = dict(config.get("vk") or {}) if mode == "vk" else {}
    if mode == "vk" and not vk.get("hashes") and not vk.get("token"):
        vk["token"] = config["vk_account"]["token"]
    require(os.access(VK if mode == "vk" else XRAY, os.X_OK))
    index = config.get("selected", 0)
    policy = routing.policy(config.get("routing", {}))
    routes = routing.vk_policy(policy) if mode == "vk" else routing.xray_rules(policy)
    backoff = 1
    failed = []
    net = config.get("network", {}) if mode != "vk" else {}
    if fd is not None:
        ip("link", "set", DEVICE, "mtu", str(min(1360, net.get("mtu", 1280))))
    while not changed():
        report("starting")
        started = time.monotonic()
        try:
            if mode == "vk":
                run_vk(vk, fd, account, routes, changed)
            else:
                ms = tcp = None
                if mode == "auto":
                    pool = candidates(config, failed)
                    index = pool[0]
                    if len(pool) > 1:
                        report("selecting")
                        index, ms, tcp = fastest(config["nodes"], pool, account)
                if changed():
                    return
                report("starting", index, ms, tcp)
                run_xray(config["nodes"][index], fd, account, routes, net, index, ms, tcp, changed)
        except (OSError, ValueError, KeyError, IndexError, subprocess.SubprocessError):
            pass
        if changed():
            return
        report("retry")
        if time.monotonic() - started > 90:
            backoff = 1
            failed.clear()
        if mode == "auto":
            failed.append(index)
        for _ in range(4 * backoff):
            if changed():
                return
            time.sleep(.25)
        backoff = min(60, 2 * backoff)


def stop(*_):
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    signal.signal(signal.SIGINT, signal.SIG_IGN)
    raise SystemExit(0)


def mark_manual():
    fd = os.open(MANUAL, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    os.close(fd)


def control_request(uid, request):
    action = request["action"]
    if action in ("read", "save"):
        return profile_request(request, uid)
    require(action in ("start", "stop", "enable", "disable"))
    require(read_config(CONFIG)["uid"] == uid)
    if action == "start":
        load_settings(["--start"])
        mark_manual()
    subprocess.run(["/usr/bin/systemctl", action, "kilink.service"], check=True,
                   timeout=35, capture_output=True)
    return {}


def controller(uid):
    require(1000 <= uid < 65534 and os.environ.get("LISTEN_PID") == str(os.getpid()))
    with socket.socket(fileno=3) as listener:
        listener.settimeout(20)
        while True:
            try:
                conn, _ = listener.accept()
            except TimeoutError:
                return
            with conn:
                conn.settimeout(4)
                try:
                    peer = struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[1]
                    require(peer == uid)
                    with conn.makefile("rb") as stream:
                        raw = stream.read(2**21 + 1)
                    require(len(raw) <= 2**21)
                    response = control_request(uid, json.loads(raw))
                except SystemExit as exc:
                    if exc.code == 0:
                        raise
                    response = {"error": "Проверьте профиль и срок входа VK."}
                except (ValueError, KeyError, TypeError, AttributeError, IndexError, OSError, RecursionError,
                        OverflowError, subprocess.SubprocessError):
                    response = {"error": "Проверьте права, параметры профиля и состояние службы."}
                with contextlib.suppress(OSError):
                    conn.sendall(json.dumps(response).encode())


def close_panel():
    """Only stop this user's installed panel, never the service or a reused PID."""
    if os.geteuid() == 0:
        raise SystemExit("Запустите kilink --close-panel без sudo.")
    subprocess.run(["/usr/bin/systemctl", "--user", "stop", "kilink-panel.service"], check=False)
    for path in Path("/proc").iterdir():
        if not path.name.isdecimal():
            continue
        try:
            if path.stat().st_uid != os.getuid():
                continue
            pidfd = os.pidfd_open(int(path.name))
            try:
                if (path / "cmdline").read_bytes() != b"python\0-I\0/usr/lib/kilink/panel.py\0":
                    continue
                signal.pidfd_send_signal(pidfd, signal.SIGINT)
                if not select.select([pidfd], [], [], 4)[0]:
                    raise SystemExit("Дождитесь завершения операции в старой панели и закройте её.")
                print("Веб-панель завершена. Служба VPN не изменена.")
            finally:
                os.close(pidfd)
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue


def main(args):
    if args == ["--close-panel"]:
        return close_panel()
    if args == ["panel"] or (not args and (os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))):
        if os.geteuid() == 0:
            raise SystemExit("Откройте панель командой kilink без sudo.")
        os.execv("/usr/bin/python", ["python", "-I", "/usr/lib/kilink/panel.py"])
    if not args or args in (["--help"], ["-h"]):
        print(HELP)
        return
    if args in (["status"], ["start"], ["stop"]):
        command = ["/usr/bin/systemctl", args[0], "kilink.service"]
        if args == ["start"]:
            command = ["/usr/bin/kilink", "--start"]
        if args != ["status"] and os.geteuid() != 0:
            command.insert(0, "/usr/bin/sudo")
        os.execv(command[0], command)
    if len(args) == 2 and args[0] == "--control" and os.geteuid() == 0:
        return controller(int(args[1]))
    if args in (["--grant"], ["--revoke"]) and os.geteuid() == 0:
        uid = caller_uid()
        grant = args == ["--grant"]
        if grant:
            with profile_dir():
                if os.path.exists(CONFIG):
                    require(read_config(CONFIG)["uid"] == uid)
        os.execv("/usr/bin/systemctl", ["systemctl", "enable" if grant else "disable",
                                         "--now", f"kilink-control@{uid}.socket"])
    if args not in (["--init"], ["--check"], ["--serve"], ["--profile"], ["--start"]):
        raise SystemExit("KiLink: неизвестная команда. Справка: kilink --help")
    if os.geteuid() != 0:
        command = "sudo systemctl start kilink" if args == ["--serve"] else f"sudo kilink {args[0]}"
        raise SystemExit(f"KiLink: нужны права администратора. Команда: {command}")
    initial = revision() if args == ["--serve"] else None
    try:
        settings = load_settings(args)
    except SystemExit as error:
        if args != ["--serve"] or not isinstance(error.code, str):
            raise
        print(error.code, file=sys.stderr)
        raise SystemExit(78) from None
    if args == ["--start"]:
        # /run is cleared on reboot. Manual starts in this boot use the current profile.
        mark_manual()
        os.execv("/usr/bin/systemctl", ["systemctl", "start", "kilink.service"])
    elif args == ["--check"]:
        print(f"KiLink: режим {settings['mode']}, структура проверена без подключения.")
    elif args == ["--serve"]:
        try:
            serve(settings, initial)
        except (OSError, ValueError, TypeError, KeyError, IndexError, subprocess.SubprocessError) as exc:
            raise SystemExit(f"KiLink: {type(exc).__name__}. Проверьте службу, права и маршруты.") from None
        finally:
            with contextlib.suppress(OSError):
                os.unlink(STATUS)


def load_settings(args):
    try:
        if args == ["--profile"]:
            require(not sys.stdin.isatty() and not sys.stdout.isatty())
            data = sys.stdin.buffer.read(2**21 + 1)
            require(len(data) <= 2**21)
            print(json.dumps(profile_request(json.loads(data))))
            return
        if args == ["--init"]:
            init_config()
            return
        settings = read_config(CONFIG)
        if args == ["--serve"] and settings.get("boot_mode") and not os.path.exists(MANUAL):
            settings = check_config(dict(settings, mode=settings["boot_mode"]))
        if settings["mode"] != "vk" and settings.get("groups"):
            group = settings["groups"][settings.get("selected", 0)]
            if group >= 0 and not settings["sources"][group].get("enabled", True):
                raise SystemExit("KiLink: выбранная подписка отключена.")
        check_profile(settings)
        if settings["mode"] == "vk" and not (settings["vk"].get("hashes") or settings["vk"].get("token")):
            account = settings.get("vk_account", {})
            if not account.get("token") or account.get("expires", 0) <= time.time():
                raise SystemExit("KiLink: нужен действующий вход в VK. Войдите в панели kilink.")
        return settings
    except FileNotFoundError as exc:
        if exc.filename == EXAMPLE:
            raise SystemExit("KiLink: шаблон отсутствует. Переустановите пакет kilink.") from None
        raise SystemExit(f"KiLink: не найден {CONFIG}. Создайте шаблон: sudo kilink --init") from None
    except routing.InvalidRules as exc:
        raise SystemExit(f"KiLink: {exc}") from None
    except json.JSONDecodeError as exc:
        raise SystemExit(f"KiLink: ошибка JSON в {CONFIG}, строка {exc.lineno}, столбец {exc.colno}.") from None
    except OSError:
        raise SystemExit(f"KiLink: проверьте доступ к {CONFIG} и каталогу профиля.") from None
    except (ValueError, KeyError, TypeError, IndexError, AttributeError):
        raise SystemExit(f"KiLink: проверьте uid, mode и параметры выбранного режима в {CONFIG}.") from None


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    main(sys.argv[1:])

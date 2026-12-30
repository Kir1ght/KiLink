"""Loopback-only KiLink panel. Never serve a profile, credentials or arbitrary files."""
import json
import os
import pwd
import secrets
import select
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import webbrowser
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qsl, urlsplit

ROOT = Path(__file__).resolve().parent
if __name__ == "__main__":
    # Installed alongside this script in a root-owned directory; Python runs with -I.
    sys.path.insert(0, str(ROOT))

import desktop
import meter
import routing
import speed
from netdelay import endpoint, latency, remote
from participant import Login, participant
from profiles import (
    MODES,
    SYSTEMCTL,
    UNIT,
    Notice,
    control_path,
    describe,
    import_nodes,
    node_key,
    privileged,
    profile,
    service_status,
    unwrap,
)

CLIENT_ERRORS = (ValueError, KeyError, TypeError, IndexError, AttributeError, RecursionError, OverflowError)
SYSTEM_ERRORS = (OSError, HTTPException, subprocess.SubprocessError)
ASSETS = {"/": ("index.html", "text/html"), "/panel.js": ("panel.js", "text/javascript"),
          "/theme.js": ("theme.js", "text/javascript"), "/theme.css": ("theme.css", "text/css"),
          "/choices.js": ("choices.js", "text/javascript"),
          "/panel.css": ("panel.css", "text/css"), "/kiri_expression.png": ("kiri_expression.png", "image/png")}


def session():
    try:
        parts = Path("/run/kilink.status").read_text().split()
        return {"phase": parts[0], "node": int(parts[1]) if len(parts) > 1 else None,
                "latency": (int(parts[2]) or None) if len(parts) > 2 else None,
                "tcp": int(parts[3]) if len(parts) > 3 else None}
    except (OSError, ValueError, IndexError):
        return {"phase": "starting"}


def status():
    info = service_status()
    state = info.get("ActiveState")
    if state not in ("active", "activating", "reloading", "deactivating", "failed", "inactive"):
        raise Notice("Служба недоступна. Проверьте установку KiLink.")
    current = session() if state == "active" else {"phase": ""}
    return {"active": state not in ("failed", "inactive"), "state": state, **current,
            "desktop": desktop.BACKUP.exists(), "access": os.path.exists(control_path()),
            "enabled": info.get("UnitFileState") == "enabled", "manual": Path("/run/kilink.manual").exists()}


def enabled(cfg, index):
    group = cfg["groups"][index]
    return group < 0 or cfg["sources"][group].get("enabled", True)


def source_view(source):
    usage = source.get("usage", {})
    return {"name": source["name"], "refresh": bool(source.get("url")),
            "updated": source.get("updated"), "skipped": source.get("skipped", 0),
            "enabled": source.get("enabled", True), "auto": source.get("auto", False),
            "rollback": bool(source.get("previous", {}).get("nodes")),
            "usage": {k: usage[k] for k in ("upload", "download", "expire", "total")
                      if type(usage.get(k)) is int}}


class Panel:
    def __init__(self):
        self.lock = threading.Lock()
        self.revision = None
        self.config = {}
        self.dirty = False
        self.login = None
        self.scores = {}
        self.rates = {}

    def view(self):
        cfg = self.config
        vk = cfg.get("vk", {})
        account = cfg.get("vk_account", {})
        return {
            "loaded": self.revision is not None, "dirty": self.dirty,
            "routing": cfg.get("routing", {}),
            "network": cfg.get("network", {}),
            "sources": [source_view(s) for s in cfg.get("sources", [])],
            "titles": [node.get("kiTitle", "") for node in cfg.get("nodes", [])],
            "rates": [self.rates.get(node_key(n)) for n in cfg.get("nodes", [])],
            "scores": [self.scores.get(endpoint(n)) if n["protocol"] != "hysteria" else None
                       for n in cfg.get("nodes", [])],
            "groups": cfg.get("groups", []),
            "mode": cfg.get("mode", "auto"), "boot": cfg.get("boot_mode") or cfg.get("mode", "auto"),
            "nodes": [describe(node) for node in cfg.get("nodes", [])], "selected": cfg.get("selected", 0),
            "peer": vk.get("peer", ""), "calls": bool(vk.get("hashes")), "linked": bool(vk.get("token")),
            "account": account.get("uid", ""), "expired": account.get("expires", 0) <= time.time(),
            "client": account.get("client", ""), "workers": vk.get("workers", 4),
        }

    def load(self):
        reply = profile({"action": "read"})
        cfg = reply["profile"] or {"mode": "auto", "uid": os.getuid()}
        nodes = cfg.get("nodes", [])
        selected = cfg.get("selected", 0)
        cfg.setdefault("sources", [])
        if len(cfg.get("groups", [])) != len(nodes):
            cfg["groups"] = [-1] * len(nodes)
        keep = [i for i, node in enumerate(nodes) if endpoint(node)[0] != "vpn.example.org"]
        cfg["nodes"] = [nodes[i] for i in keep]
        cfg["groups"] = [cfg["groups"][i] for i in keep]
        cfg["selected"] = keep.index(selected) if selected in keep else 0
        if cfg.get("vk", {}).get("peer") == "192.0.2.1:9000":
            del cfg["vk"]
        self.config, self.revision = cfg, reply["revision"]
        self.scores.clear()
        self.rates.clear()
        self.login = None
        self.dirty = False

    def validate(self, mode, *, connecting=True):
        view = self.view()
        if mode not in MODES:
            raise Notice("Выберите режим.")
        if mode != "vk":
            if not view["nodes"]:
                raise Notice("Для этого режима импортируйте хотя бы один сервер Xray.")
            if connecting and not enabled(self.config, view["selected"]):
                raise Notice("Включите подписку или выберите сервер из активного профиля.")
            return
        if not view["peer"]:
            raise Notice("Вставьте ссылку участника csqtt://.")
        if connecting and not (view["calls"] or view["linked"]) and (not view["account"] or view["expired"]):
            raise Notice("Для этой ссылки нужен вход в VK или ссылка с данными звонков.")

    def save(self, data, enabled):
        mode = data["mode"]
        self.validate(mode, connecting=data["action"] == "start")
        boot = data["boot"]
        if boot not in MODES:
            raise Notice("Неизвестный режим при загрузке.")
        if enabled:
            self.validate(boot)
        settings = data.get("routing", self.config.get("routing", {}))
        try:
            routing.policy(settings)
        except routing.InvalidRules as error:
            raise Notice(str(error)) from None
        net = data.get("network", self.config.get("network", {}))
        if net.get("dns") and net["dns"] not in ("1.1.1.1", "8.8.8.8", "9.9.9.9"):
            raise Notice("Выберите провайдера DoH из списка.")
        if not (1024 <= net.get("port", 10809) <= 65535 and 1280 <= net.get("mtu", 1280) <= 1360):
            raise Notice("Проверьте порт (1024–65535) и MTU (1280–1360).")
        cfg = dict(self.config, mode=mode, boot_mode=boot if enabled else None, routing=settings, network=net)
        if len(json.dumps(cfg)) > 1024 * 1024:
            raise Notice("Профиль больше 1 МиБ. Удалите часть узлов.")
        response = profile({"action": "save", "profile": cfg, "revision": self.revision})
        self.config = cfg
        self.revision = response["revision"]
        self.dirty = False

    def complete_login(self, query):
        if not self.login or self.revision is None:
            raise Notice("Начните вход из панели KiLink.")
        account = self.login.complete(query)
        self.login = None
        self.config["vk_account"] = account
        self.dirty = True

    def subscription(self, action, data):
        cfg = self.config
        nodes = list(cfg["nodes"])
        groups = list(cfg.get("groups", [-1] * len(nodes)))
        sources = list(cfg.get("sources", []))
        previous = (nodes[cfg["selected"]], groups[cfg["selected"]]) if nodes else None
        if action == "import":
            raw = unwrap(data["text"])
            url = raw if raw.startswith("https://") and len(raw.splitlines()) == 1 else ""
            name = data.get("name", "").strip()[:60] or (urlsplit(url).hostname or "" if url else "")
            if "://" in name or "?" in name or "/" in name:
                raise Notice("Укажите название профиля без ссылки.")
            if len(url) > 8192 or len(sources) >= 128:
                raise Notice("Слишком длинная ссылка или слишком много профилей.")
            if url and any(src.get("url") == url for src in sources):
                raise Notice("Подписка уже добавлена. Выберите профиль и нажмите «Обновить».")
            group = len(sources)
            sources.append({"name": name or f"Профиль {group + 1}", "url": url,
                            "format": data.get("format", "auto") if url else "auto"})
        else:
            group = int(data["group"])
            if not 0 <= group < len(sources):
                raise Notice("Выберите профиль.")
            if action == "configureSource":
                option = data["option"]
                if option not in ("enabled", "auto") or type(data["value"]) is not bool:
                    raise ValueError
                if option == "auto" and not sources[group].get("url"):
                    raise Notice("Для автообновления нужна ссылка.")
                sources[group][option] = data["value"]
                self.choose_enabled()
                self.dirty = True
                return {}
            raw = sources[group]["url"]
            snapshot = {key: sources[group].get(key) for key in ("updated", "usage", "skipped")}
            snapshot["nodes"] = [n for n, g in zip(nodes, groups) if g == group]
            pairs = [(node, g) for node, g in zip(nodes, groups) if g != group]
            nodes = [node for node, _ in pairs]
            groups = [g for _, g in pairs]
        if action == "deleteSource":
            sources.pop(group)
            groups = [g - (g > group) for g in groups]
            if previous and previous[1] > group:
                previous = (previous[0], previous[1] - 1)
            elif previous and previous[1] == group:
                previous = None
            message = "Профиль удалён. Сохраните изменения."
        else:
            source = dict(sources[group])
            if action == "restoreSource":
                backup = source.get("previous") or {}
                if not backup.get("nodes"):
                    raise Notice("Копия не найдена.")
                parsed, skipped = backup["nodes"], backup.get("skipped") or 0
                source.update(updated=backup.get("updated"), usage=backup.get("usage") or {}, auto=False)
            else:
                usage = {}
                parsed, skipped = import_nodes(raw, source.get("format", "auto"), usage)
                source.update(updated=int(time.time()), usage=usage)
            source["skipped"] = skipped
            if action != "import":
                source["previous"] = snapshot
            sources[group] = source
            if len(parsed) + len(nodes) > 512:
                raise Notice("Можно сохранить до 512 серверов. Удалите часть профилей.")
            nodes.extend(parsed)
            groups.extend([group] * len(parsed))
            if action == "import" or not previous:
                previous = (parsed[0], group)
            elif previous[1] == group:
                old_key = node_key(previous[0])
                previous = (next((n for n in parsed if node_key(n) == old_key), parsed[0]), group)
            message = f"Серверов: {len(parsed)}. Пропущено: {skipped}. Сохраните изменения."
        selected = next((i for i, pair in enumerate(zip(nodes, groups)) if pair == previous), 0)
        candidate = dict(cfg, nodes=nodes, selected=selected, sources=sources, groups=groups)
        if len(json.dumps(candidate)) > 1024 * 1024:
            raise Notice("С копией подписки профиль превышает 1 МиБ. Предыдущий список сохранён.")
        cfg.update(candidate)
        self.choose_enabled()
        self.dirty = True
        return {"message": message}

    def choose_enabled(self):
        cfg = self.config
        if cfg["nodes"] and not enabled(cfg, cfg["selected"]):
            cfg["selected"] = next((i for i in range(len(cfg["nodes"])) if enabled(cfg, i)), 0)

    def measure(self, indices):
        if not isinstance(indices, list) or not 1 <= len(indices) <= 8:
            raise ValueError
        targets = set()
        for i in indices:
            if type(i) is not int or not 0 <= i < len(self.config["nodes"]):
                raise ValueError
            node = self.config["nodes"][i]
            if node["protocol"] != "hysteria" and enabled(self.config, i):
                targets.add(endpoint(node))
        if not targets:
            return {}
        if status()["active"]:
            try:
                times = remote(list(targets), pwd.getpwnam("kilink").pw_uid)
            except (OSError, ValueError, KeyError) as error:
                raise Notice("Измеритель KiLink недоступен. Повторите замер после запуска службы.") from error
            self.scores.update(zip(targets, times))
        else:
            with ThreadPoolExecutor(max_workers=8) as pool:
                self.scores.update(zip(targets, pool.map(latency, targets)))
        return {}

    def edit(self, action, data):
        nodes = self.config["nodes"]
        if action == "participant":
            self.config["vk"] = participant(data["text"])
            self.config["mode"] = "vk"
        elif action == "manual":
            password = data["password"]
            hashes = data["hashes"].strip()
            workers = int(data["workers"])
            if not password or not hashes or not 1 <= workers <= 32:
                raise Notice("Заполните пароль, хеши и число потоков от 1 до 32.")
            self.config["vk"] = {"peer": data["peer"].strip(), "hashes": hashes,
                                 "password": password, "workers": workers}
            self.config["mode"] = "vk"
        elif action == "forget":
            self.config.pop("vk", None)
        elif action == "logout":
            self.config.pop("vk_account", None)
            self.login = None
        elif action == "measure":
            return self.measure(data["indices"])
        elif action == "speed":
            index = data["index"]
            if type(index) is not int or not 0 <= index < len(nodes) or not enabled(self.config, index):
                raise Notice("Выберите сервер активного профиля.")
            if status()["active"]:
                raise Notice("Сначала отключите KiLink, чтобы замер не прошёл через два сервера.")
            key = node_key(nodes[index])
            self.rates.pop(key, None)
            rate = speed.benchmark(nodes[index])
            self.rates[key] = rate
            return {"rate": rate}
        elif action in ("import", "refreshSource", "deleteSource", "restoreSource", "configureSource"):
            return self.subscription(action, data)
        elif action in ("select", "remove"):
            index = int(data["index"])
            if not 0 <= index < len(nodes):
                raise Notice("Сервер уже удалён.")
            if action == "remove":
                selected = self.config["selected"]
                nodes.pop(index)
                if self.config.get("groups"):
                    self.config["groups"].pop(index)
                index = 0 if index == selected else selected - (selected > index)
            elif not enabled(self.config, index):
                raise Notice("Сначала включите подписку.")
            self.config["selected"] = index
            self.choose_enabled()
        else:
            raise Notice("Команда недоступна. Закройте старые вкладки и выполните kilink --close-panel, затем kilink.")
        self.dirty = True
        return {}

    def command(self, data):
        action = data["action"]
        if action == "validateRu":
            try:
                if "document" in data:
                    def unique(pairs):
                        if len(pairs) != len(dict(pairs)):
                            raise ValueError
                        return dict(pairs)
                    data["rules"] = json.loads(data["document"], object_pairs_hook=unique)
                return {"rules": routing.portable_rules(data.get("rules"))}
            except routing.InvalidRules as error:
                raise Notice(str(error)) from None
            except (TypeError, ValueError, RecursionError):
                raise Notice("Не удалось прочитать JSON. Правила не изменены.") from None
        if action == "status":
            service = status()
            return {"service": service, "traffic": meter.sample(service["active"])}
        if action == "traffic":
            return {"traffic": meter.sample(True), "session": session()}
        if action == "phase":
            return {"session": session()}
        if action == "view":
            if self.revision is None and os.path.exists(control_path()):
                self.load()
            return {}
        if action in ("grant", "revoke"):
            privileged(["/usr/bin/kilink", "--" + action])
            if action == "grant":
                if self.revision is None:
                    self.load()
                return {"message": "Доступ разрешён для вашего пользователя Linux."}
            return {"message": "Разрешение отозвано."}
        if action == "systemProxy":
            if desktop.BACKUP.exists():
                desktop.update()
                return {"message": "Прежние настройки прокси восстановлены."}
            if status()["phase"] != "proxy":
                raise Notice("Сначала подключитесь в режиме «Только прокси».")
            net = profile({"action": "read"})["profile"].get("network", {})
            try:
                desktop.update(net.get("port", 10809))
            except (ValueError, *SYSTEM_ERRORS):
                raise Notice("Проверьте GSettings. KiLink не заменяет другой настроенный прокси.") from None
            return {"message": "Включён системный SOCKS для приложений с поддержкой GSettings."}
        if action == "stop":
            privileged([SYSTEMCTL, "stop", UNIT])
            if desktop.BACKUP.exists():
                desktop.update()
            return {"message": "VPN отключён."}
        if action == "load":
            self.load()
            return {"message": "Профиль открыт."}
        if action == "start" and self.revision is None:
            raise Notice("Сначала откройте профиль и проверьте режим.")
        if self.revision is None:
            raise Notice("Сначала откройте профиль.")
        if action == "login":
            self.login = Login(data["client"].strip())
            return {"url": self.login.url()}
        if action in ("start", "save"):
            current = status()
            if current["active"]:
                if action == "start":
                    raise Notice("VPN уже работает. Используйте «Применить».")
                net = data.get("network", self.config.get("network", {}))
                new_proxy = data["mode"] != "vk" and net.get("capture") == "proxy"
                old_proxy = current["phase"] == "proxy" or (
                    current["phase"] not in ("online", "vk") and self.config.get("mode") != "vk"
                    and self.config.get("network", {}).get("capture") == "proxy")
                if new_proxy != old_proxy:
                    raise Notice("Смена охвата TUN ↔ только прокси доступна до подключения.")
            enabled = data["enabled"]
            if type(enabled) is not bool:
                raise ValueError
            self.save(data, enabled)
            if enabled != current["enabled"]:
                privileged([SYSTEMCTL, "enable" if enabled else "disable", UNIT])
            if action == "start":
                privileged(["/usr/bin/kilink", "--start"])
                return {"message": "Запуск VPN…"}
            if current["active"]:
                return {"message": "Настройки сохранены. Служба обновляет подключение."}
            return {"message": "Профиль и настройки запуска сохранены."}
        return self.edit(action, data)


def browser_owned_by_user(conn):
    """Look up the *client* side of the established loopback pair in this namespace."""
    host, port = conn.getsockname()
    peer, source = conn.getpeername()
    if host != "127.0.0.1" or peer != host:
        return False
    # Browsers may connect using an IPv4-mapped IPv6 socket.
    for table, addr in (("tcp", "0100007F"), ("tcp6", "0000000000000000FFFF00000100007F")):
        try:
            with open("/proc/self/net/" + table, encoding="ascii") as sockets:
                for row in sockets:
                    fields = row.split()
                    if len(fields) >= 10 and fields[1:4] == [f"{addr}:{source:04X}", f"{addr}:{port:04X}", "01"]:
                        return fields[7] == str(os.getuid()) and fields[9] != "0"
        except OSError:
            continue
    return False


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        # A callback URL may include a temporary OAuth code.
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(8)

    def send(self, code, body=b"", mime="text/plain"):
        self.send_response(code)
        self.send_header("Content-Type", mime + ("; charset=utf-8" if mime.startswith("text/") else ""))
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; "
                         "object-src 'none'; base-uri 'none'; form-action 'none'")
        self.end_headers()
        self.wfile.write(body)

    def host_ok(self):
        return self.headers.get_all("Host") == [self.server.host]

    def do_GET(self):
        if not self.host_ok():
            return self.send(403)
        if self.path.startswith("/vk/callback?"):
            try:
                query = dict(parse_qsl(urlsplit(self.path).query, max_num_fields=16))
                with self.server.panel.lock:
                    self.server.panel.complete_login(query)
            except Notice as error:
                return self.send(400, str(error).encode())
            except (*CLIENT_ERRORS, *SYSTEM_ERRORS):
                return self.send(400, "Не удалось завершить вход в VK ID.".encode())
            return self.send(200, "Вход подтверждён. Вернитесь в KiLink и сохраните профиль.".encode())
        if self.path not in ASSETS:
            return self.send(404)
        name, mime = ASSETS[self.path]
        # A package update must not pair new controls with an older API.
        self.send(200, self.server.assets[name] if name in self.server.assets else (ROOT / name).read_bytes(), mime)

    def do_POST(self):
        if (not self.host_ok()
                or self.headers.get_all("Origin") != ["http://" + self.server.host]
                or self.headers.get_content_type() != "application/json"
                or self.headers.get("Transfer-Encoding")):
            return self.send(403)
        if self.path == "/session":
            if (self.headers.get_all("X-KiLink") != ["open"] or not browser_owned_by_user(self.connection)):
                return self.send(403)
            return self.send(200, self.server.key)
        if self.path != "/api" or not secrets.compare_digest(self.headers.get("X-KiLink", "").encode(), self.server.key):
            return self.send(403)
        try:
            size = int(self.headers.get("Content-Length", 0))
            if not 0 < size <= 1500000:
                return self.send(413)
            data = json.loads(self.rfile.read(size))
            panel = self.server.panel
            with panel.lock:
                result = panel.command(data)
                if data["action"] not in ("status", "traffic", "phase"):
                    result["profile"] = panel.view()
        except Notice as error:
            result = {"error": str(error)}
        except CLIENT_ERRORS:
            result = {"error": "Проверьте параметры профиля и формат ссылки."}
        except SYSTEM_ERRORS:
            result = {"error": "Операция не выполнена. Проверьте сеть и права доступа."}
        self.send(200, json.dumps(result).encode(), "application/json")


class LocalServer(ThreadingHTTPServer):
    def __init__(self, port=24980):
        self.assets = {name: (ROOT / name).read_bytes() for name, mime in ASSETS.values() if mime.startswith("text/")}
        super().__init__(("127.0.0.1", port), Handler)
        self.host = f"127.0.0.1:{self.server_port}"
        self.key = secrets.token_urlsafe(32).encode()
        self.panel = Panel()
        self.timeout = 2

    def handle_error(self, *_):
        print("KiLink: запрос прерван.", file=sys.stderr)


def same_user(conn):
    _, uid, _ = struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
    return uid == os.getuid()


def reopen(address):
    # A user service may have started before DISPLAY was available. In that case
    # launch the bookmark from this graphical process without exchanging secrets.
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
        conn.settimeout(3)
        conn.connect(address)
        if not same_user(conn):
            return False
        reply = conn.recv(1)
        if reply == b"2":
            webbrowser.open("http://127.0.0.1:24980/")
            return True
        return reply == b"1"


def open_again(listener, start):
    conn, _ = listener.accept()
    with conn:
        if same_user(conn):
            if start is None:
                conn.sendall(b"2")
                return
            conn.sendall(b"1")
            threading.Thread(target=webbrowser.open, args=(start.as_uri(),), daemon=True).start()


def serve(server, listener, start):
    # Hidden/suspended tabs do not poll. Their absence says nothing about
    # the user's intent to close the panel. Wait without a periodic wakeup.
    while True:
        ready, _, _ = select.select([server, listener], [], [])
        if server in ready:
            server.handle_request()
        if listener in ready:
            try:
                open_again(listener, start)
            except OSError:
                continue


def main():
    if os.geteuid() == 0:
        raise SystemExit("Запустите kilink без sudo.")
    background = sys.argv[1:] == ["--background"]
    address = f"\0kilink-panel-{os.getuid()}"
    try:
        server = LocalServer()
    except OSError:
        if background:
            raise SystemExit("Не удалось открыть локальный порт KiLink.") from None
        try:
            if reopen(address):
                print("Открыта действующая панель KiLink.")
                return
        except OSError:
            pass
        raise SystemExit("Порт 24980 занят. Вернитесь в открытую панель или завершите её через Ctrl+C.") from None
    with server, socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener, \
            tempfile.TemporaryDirectory(prefix="kilink-") as directory:
        try:
            listener.bind(address)
            listener.listen(4)
        except OSError:
            raise SystemExit("Локальная панель уже открыта. Проверьте другой терминал.") from None
        # Only the user's browser can read the private launch file. Keep the key out of argv.
        start = Path(directory) / "open.html"
        address = f"http://{server.host}/#{server.key.decode()}"
        start.write_text(f'<meta name="referrer" content="no-referrer"><meta http-equiv="refresh" content="0;url={address}">')
        try:
            if not background:
                print("KiLink · http://127.0.0.1:24980 · Ctrl+C закрывает панель, VPN продолжает работу.")
                webbrowser.open(start.as_uri())
            serve(server, listener, None if background else start)
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()

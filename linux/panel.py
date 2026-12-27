"""Loopback-only KiLink panel. Never serve a profile, credentials or arbitrary files."""
import json
import os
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
from http.client import HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qsl, urlsplit

ROOT = Path(__file__).resolve().parent
if __name__ == "__main__":
    # Installed alongside this script in a root-owned directory; Python runs with -I.
    sys.path.insert(0, str(ROOT))

import meter
import routing
from participant import Login, participant
from profiles import (
    MODES,
    SYSTEMCTL,
    UNIT,
    Notice,
    describe,
    import_nodes,
    privileged,
    profile,
    service_status,
)

CLIENT_ERRORS = (ValueError, KeyError, TypeError, IndexError, AttributeError, RecursionError, OverflowError)
SYSTEM_ERRORS = (OSError, HTTPException, subprocess.SubprocessError)
ASSETS = {"/": ("index.html", "text/html"), "/panel.js": ("panel.js", "text/javascript"),
          "/panel.css": ("panel.css", "text/css"), "/kiri_expression.png": ("kiri_expression.png", "image/png")}


def status():
    info = service_status()
    state = info.get("ActiveState")
    if state not in ("active", "activating", "reloading", "deactivating", "failed", "inactive"):
        raise Notice("Служба недоступна. Проверьте установку KiLink.")
    phase = ""
    if state == "active":
        try:
            phase = Path("/run/kilink.status").read_text()
        except OSError:
            phase = "starting"
    return {"active": state not in ("failed", "inactive"), "state": state, "phase": phase,
            "enabled": info.get("UnitFileState") == "enabled", "manual": Path("/run/kilink.manual").exists()}


class Panel:
    def __init__(self):
        self.lock = threading.Lock()
        self.revision = None
        self.config = {}
        self.dirty = False
        self.login = None

    def view(self):
        cfg = self.config
        vk = cfg.get("vk", {})
        account = cfg.get("vk_account", {})
        return {
            "loaded": self.revision is not None, "dirty": self.dirty,
            "routing": cfg.get("routing", {}),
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
        original = nodes[selected] if 0 <= selected < len(nodes) else None
        nodes = [node for node in nodes if '"vpn.example.org"' not in json.dumps(node)]
        cfg["nodes"] = nodes
        cfg["selected"] = nodes.index(original) if original in nodes else 0
        if cfg.get("vk", {}).get("peer") == "192.0.2.1:9000":
            del cfg["vk"]
        self.config, self.revision = cfg, reply["revision"]
        self.login = None
        self.dirty = False

    def validate(self, mode, *, connecting=True):
        view = self.view()
        if mode not in MODES:
            raise Notice("Выберите режим.")
        if mode != "vk":
            if not view["nodes"]:
                raise Notice("Для этого режима импортируйте хотя бы один сервер Xray.")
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
        cfg = dict(self.config, mode=mode, boot_mode=boot if enabled else None, routing=settings)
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
        elif action == "import":
            parsed, skipped = import_nodes(data["text"])
            new = [node for node in parsed if node not in nodes]
            if len(new) + len(nodes) > 64:
                raise Notice("Можно сохранить до 64 серверов.")
            nodes.extend(new)
            self.config["selected"] = nodes.index(parsed[0])
            self.dirty = True
            return {"message": f"Добавлено: {len(new)}. Пропущено: {skipped}. Сохраните изменения."}
        elif action in ("select", "remove"):
            index = int(data["index"])
            if not 0 <= index < len(nodes):
                raise Notice("Сервер уже удалён.")
            if action == "remove":
                previous = nodes[self.config["selected"]]
                nodes.pop(index)
                index = nodes.index(previous) if previous in nodes else 0
            self.config["selected"] = index
        else:
            raise Notice("Неизвестная команда.")
        self.dirty = True
        return {}

    def command(self, data):
        action = data["action"]
        if action == "status":
            service = status()
            return {"service": service, "traffic": meter.sample(service["active"])}
        if action == "traffic":
            return {"traffic": meter.sample(True)}
        if action == "view":
            return {}
        if action == "stop":
            privileged([SYSTEMCTL, "stop", UNIT])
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
                raise Notice("Перед сохранением остановите VPN.")
            enabled = data["enabled"]
            if type(enabled) is not bool:
                raise ValueError
            self.save(data, enabled)
            if enabled != current["enabled"]:
                privileged([SYSTEMCTL, "enable" if enabled else "disable", UNIT])
            if action == "start":
                privileged(["/usr/bin/kilink", "--start"])
                return {"message": "Запуск VPN…"}
            return {"message": "Профиль и настройки запуска сохранены."}
        return self.edit(action, data)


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
        self.send(200, (ROOT / name).read_bytes(), mime)

    def do_POST(self):
        if (self.path != "/api" or not self.host_ok()
                or self.headers.get_all("Origin") != ["http://" + self.server.host]
                or self.headers.get_content_type() != "application/json"
                or not secrets.compare_digest(self.headers.get("X-KiLink", "").encode(), self.server.key)
                or self.headers.get("Transfer-Encoding")):
            return self.send(403)
        try:
            size = int(self.headers.get("Content-Length", 0))
            if not 0 < size <= 1500000:
                return self.send(413)
            data = json.loads(self.rfile.read(size))
            self.server.idle = time.monotonic()
            panel = self.server.panel
            with panel.lock:
                result = panel.command(data)
                if data["action"] not in ("status", "traffic"):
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
        super().__init__(("127.0.0.1", port), Handler)
        self.host = f"127.0.0.1:{self.server_port}"
        self.key = secrets.token_urlsafe(32).encode()
        self.idle = time.monotonic()
        self.panel = Panel()
        self.timeout = 2

    def handle_error(self, *_):
        print("KiLink: запрос прерван.", file=sys.stderr)


def same_user(conn):
    _, uid, _ = struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
    return uid == os.getuid()


def reopen(address):
    # Ask the existing process to launch its own private file. Never pass the key.
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
        conn.settimeout(3)
        conn.connect(address)
        return same_user(conn) and conn.recv(1) == b"1"


def open_again(listener, start):
    conn, _ = listener.accept()
    with conn:
        if same_user(conn):
            conn.sendall(b"1")
            webbrowser.open(start.as_uri())


def main():
    if os.geteuid() == 0:
        raise SystemExit("Запустите kilink без sudo.")
    address = f"\0kilink-panel-{os.getuid()}"
    try:
        server = LocalServer()
    except OSError:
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
        print("KiLink · локальная панель. Для повторного открытия:", start.as_uri(), flush=True)
        print("Ctrl+C закрывает панель, VPN продолжает работу.")
        try:
            webbrowser.open(start.as_uri())
            while time.monotonic() - server.idle < 1800:
                ready, _, _ = select.select([server, listener], [], [], 2)
                if server in ready:
                    server.handle_request()
                if listener in ready:
                    try:
                        open_again(listener, start)
                    except OSError:
                        continue
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()

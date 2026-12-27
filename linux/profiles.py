"""Import Xray subscriptions and communicate with the system service."""
import base64
import binascii
import json
import os
import subprocess
from http.client import HTTPSConnection
from urllib.parse import parse_qs, unquote, urlsplit

UNIT = "kilink.service"
SYSTEMCTL = "/usr/bin/systemctl"
MODES = ("auto", "direct", "vk")
LIMIT = 1024 * 1024


class Notice(Exception):
    """Only these messages are safe to display. Never echo URLs or credentials."""


def decode(value):
    return base64.b64decode(value + "=" * (-len(value) % 4), altchars=b"-_", validate=True).decode()


def parse_node(link):
    url = urlsplit(link)
    if (url.scheme not in ("vless", "trojan") or not url.hostname or not url.port
            or not url.username or url.password is not None):
        raise ValueError
    fields = parse_qs(url.query, max_num_fields=80)

    def field(name, default=""):
        return fields.get(name, [default])[0]

    security = field("security", "tls" if url.scheme == "trojan" else "none")
    network = field("type", "tcp")
    if security not in ("tls", "reality", "none") or network not in ("tcp", "raw", "ws", "grpc", "xhttp"):
        raise ValueError
    if url.scheme == "trojan" and security == "none":
        raise ValueError
    if field("headerType", "none") != "none" or field("encryption", "none") != "none":
        raise ValueError
    stream = {"network": network, "security": security}
    if security != "none":
        tls = {"serverName": field("sni") or url.hostname}
        if field("fp"):
            tls["fingerprint"] = field("fp")
        if security == "reality":
            if not field("pbk"):
                raise ValueError
            tls.update(publicKey=field("pbk"), shortId=field("sid"), spiderX=field("spx"))
            tls.setdefault("fingerprint", "chrome")
        elif field("alpn"):
            tls["alpn"] = field("alpn").split(",")
        stream[security + "Settings"] = tls
    if network == "ws":
        stream["wsSettings"] = {"path": field("path", "/"), "host": field("host")}
    elif network == "grpc":
        stream["grpcSettings"] = {"serviceName": field("serviceName"), "multiMode": field("mode") == "multi"}
    elif network == "xhttp":
        stream["xhttpSettings"] = {"path": field("path", "/"), "host": field("host"), "mode": field("mode", "auto")}
    server = {"address": url.hostname, "port": url.port}
    if url.scheme == "vless":
        user = {"id": unquote(url.username), "encryption": "none"}
        if field("flow"):
            user["flow"] = field("flow")
        server["users"] = [user]
        settings = {"vnext": [server]}
    else:
        server["password"] = unquote(url.username)
        settings = {"servers": [server]}
    return {"protocol": url.scheme, "settings": settings, "streamSettings": stream}


def import_nodes(text):
    text = text.strip()
    if text.startswith("https://"):
        url = urlsplit(text)
        if url.username is not None or not url.hostname or url.port not in (None, 443):
            raise Notice("Нужна прямая HTTPS-ссылка на подписку, порт 443.")
        connection = HTTPSConnection(url.hostname, timeout=12)
        try:
            path = (url.path or "/") + ("?" + url.query if url.query else "")
            connection.request("GET", path, headers={"User-Agent": "KiLink/2.4.9"})
            response = connection.getresponse()
            if response.status != 200:
                raise Notice("Сервер не вернул подписку. Используйте прямую ссылку без перенаправлений.")
            raw = response.read(LIMIT + 1)
            if len(raw) > LIMIT:
                raise Notice("Размер подписки превышает 1 МиБ.")
            text = raw.decode("utf-8-sig").strip()
        finally:
            connection.close()
    if "://" not in text:
        try:
            text = decode("".join(text.split()))
        except (binascii.Error, ValueError):
            raise Notice("Вставьте ссылку VLESS, Trojan или HTTPS-подписку.") from None
    nodes = []
    skipped = 0
    for line in text.splitlines():
        if not line.strip():
            continue
        try:
            node = parse_node(line.strip())
        except (ValueError, UnicodeError):
            skipped += 1
            continue
        if node not in nodes:
            nodes.append(node)
        if len(nodes) > 64:
            raise Notice("Слишком много серверов. Максимум — 64.")
    if not nodes:
        raise Notice("Подходящих серверов нет. Поддерживаются ссылки VLESS и Trojan.")
    return nodes, skipped


def describe(node):
    settings = node["settings"]
    servers = settings.get("vnext") or settings.get("servers") or [settings]
    return f"{node['protocol'].upper()}  ·  {servers[0].get('address', 'Сервер')}"


def privileged(command, request=None):
    gui = bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))
    env = os.environ.copy()
    if gui:
        env["SUDO_ASKPASS"] = "/usr/lib/kilink/askpass"
    result = subprocess.run(
        ["/usr/bin/sudo", *(["-A"] if gui else []), "--", *command],
        env=env, check=False, capture_output=True, timeout=120,
        input=json.dumps(request).encode() if request else b"",
    )
    if result.returncode:
        if b"nodes" in result.stderr or b"vk.peer" in result.stderr:
            raise Notice("В профиле остался пример. Укажите свой сервер.")
        if b"--init" in result.stderr:
            raise Notice("Профиль ещё не создан. Откройте профиль и сохраните параметры.")
        raise Notice("Команда отменена или недоступна. Проверьте права sudo и параметры профиля.")
    if request:
        response = json.loads(result.stdout)
        if "error" in response:
            raise Notice(response["error"])
        return response


def profile(request):
    return privileged(["/usr/bin/kilink", "--profile"], request)


def service_status():
    result = subprocess.run(
        [SYSTEMCTL, "show", UNIT, "-p", "ActiveState", "-p", "UnitFileState", "-p", "SubState"],
        text=True, capture_output=True, check=True, timeout=4,
    )
    return dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)

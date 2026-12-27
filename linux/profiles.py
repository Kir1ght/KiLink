"""Import Xray subscriptions and communicate with the system service."""
import json
import os
import socket
import struct
import subprocess
from http.client import HTTPSConnection
from urllib.parse import unquote, urlsplit

from formats import entries, parse_node

UNIT = "kilink.service"
SYSTEMCTL = "/usr/bin/systemctl"
MODES = ("auto", "direct", "vk")
LIMIT = 1024 * 1024


class Notice(Exception):
    """Only these messages are safe to display. Never echo URLs or credentials."""


def unwrap(text):
    text = text.strip()
    for scheme in ("happ://add/", "hiddify://import/", "v2rayng://install-config?url=", "clash://install-config?url=", "clash-meta://install-config?url="):
        if text.lower().startswith(scheme):
            inner = text[len(scheme):]
            return inner if inner.startswith("https://") else unquote(inner.split("&")[0])
    return text


def import_nodes(text):
    text = unwrap(text)
    if len(text.encode()) > LIMIT:
        raise Notice("Размер подписки превышает 1 МиБ.")
    if text.startswith("https://") and len(text.splitlines()) == 1:
        url = urlsplit(text)
        if url.username is not None or not url.hostname or url.port == 0:
            raise Notice("Нужна прямая HTTPS-ссылка на подписку.")
        connection = HTTPSConnection(url.hostname, url.port or 443, timeout=12)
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
    try:
        items = entries(text)
    except (ValueError, RecursionError):
        raise Notice("Не удалось прочитать подписку. Проверьте формат JSON, YAML или Base64.") from None
    nodes = []
    skipped = 0
    for line in items:
        try:
            node = parse_node(line)
        except (ValueError, TypeError, KeyError, AttributeError, IndexError, OverflowError):
            skipped += 1
            continue
        if node not in nodes:
            nodes.append(node)
        if len(nodes) > 512:
            raise Notice("Слишком много серверов. Максимум — 512.")
    if not nodes:
        raise Notice("Подходящих серверов нет. Проверьте протокол и параметры подключения.")
    return nodes, skipped


def describe(node):
    settings = node["settings"]
    servers = settings.get("vnext") or settings.get("servers") or [settings]
    return f"{node['protocol'].upper()}  ·  {servers[0].get('address', 'Сервер')}"


def control_path():
    return f"/run/kilink-control-{os.getuid()}.sock"


def control(command, request):
    # A user-authorized systemd socket accepts only fixed KiLink operations.
    if command == ["/usr/bin/kilink", "--profile"]:
        data = request
    elif command == ["/usr/bin/kilink", "--start"]:
        data = {"action": "start"}
    elif len(command) == 3 and command[0] == SYSTEMCTL and command[2] == UNIT:
        data = {"action": command[1]}
    else:
        raise Notice("Недоступная команда.")
    with socket.socket(socket.AF_UNIX) as conn:
        conn.settimeout(45)
        conn.connect(control_path())
        if struct.unpack("3i", conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[1] != 0:
            raise Notice("Служба управления не принадлежит root.")
        conn.sendall(json.dumps(data).encode())
        conn.shutdown(socket.SHUT_WR)
        with conn.makefile("rb") as stream:
            result = json.loads(stream.read(2**21))
    if "error" in result:
        raise Notice(result["error"])
    return result


def privileged(command, request=None):
    if command[-1] not in ("--grant", "--revoke") and os.path.exists(control_path()):
        return control(command, request)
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

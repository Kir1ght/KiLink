"""Import Xray subscriptions and communicate with the system service."""
import json
import os
import socket
import ssl
import struct
import subprocess
import zlib
from http.client import HTTPException, HTTPSConnection
from urllib.parse import parse_qs, unquote, urljoin, urlsplit

from formats import entries, parse_node
from netdelay import endpoint

UNIT = "kilink.service"
SYSTEMCTL = "/usr/bin/systemctl"
MODES = ("auto", "direct", "vk")
LIMIT = 1024 * 1024
CLIENTS = {
    "auto": "KiLink/2.5.2",
    "v2ray": "v2rayNG/1.10.0",
    "clash": "Clash.Meta/1.19.0",
    "singbox": "sing-box/1.12.0",
}


class Notice(Exception):
    """Only these messages are safe to display. Never echo URLs or credentials."""


def unwrap(text):
    text = text.strip().lstrip("\ufeff").strip()
    if "\n" in text:
        return text
    lower = text.lower()
    if lower.startswith("https://"):
        return "https://" + text[8:]
    for scheme in ("happ://add/", "hiddify://import/", "hiddify://install-sub/", "v2raytun://import/"):
        if lower.startswith(scheme):
            inner = text[len(scheme):]
            return inner if inner.startswith("https://") else unquote(inner)
    if lower.startswith(("clash://", "clash-meta://", "mihomo://", "v2rayng://", "sing-box://",
                         "singbox://", "nekobox://", "hiddify://", "stash://")):
        params = parse_qs(urlsplit(text).query.replace("+", "%2B"), max_num_fields=40)
        return (params.get("url") or params.get("subscription") or [text])[0]
    return text


def feed_body(response):
    encoding = response.getheader("Content-Encoding", "")
    encoding = encoding.strip().lower() if isinstance(encoding, str) else ""
    raw = response.read(LIMIT + 1)
    if len(raw) > LIMIT:
        raise Notice("Размер подписки превышает 1 МиБ.")
    if type(response.length) is int and response.length > 0:
        raise Notice("Сервер прервал загрузку подписки. Повторите импорт.")
    if encoding in ("gzip", "deflate"):
        decoder = zlib.decompressobj(31 if encoding == "gzip" else 15)
        try:
            raw = decoder.decompress(raw, LIMIT + 1)
        except zlib.error:
            raise Notice("Не удалось распаковать подписку.") from None
        if len(raw) > LIMIT or not decoder.eof or decoder.unused_data:
            raise Notice("Подписка повреждена или после распаковки превышает 1 МиБ.")
    elif encoding not in ("", "identity"):
        raise Notice("Сервер использовал неизвестное сжатие. Попробуйте импорт файла.")
    try:
        decoded = raw.decode("utf-8-sig").strip()
    except UnicodeError:
        raise Notice("Нужна текстовая подписка в UTF-8.") from None
    if decoded.startswith("<"):
        raise Notice("Получена веб-страница. Скопируйте ссылку экспорта или выберите другой формат ответа.")
    if not decoded:
        raise Notice("Сервер вернул пустую подписку. Проверьте срок действия и формат ответа.")
    return decoded


def download(address, client, metadata):
    if client not in CLIENTS:
        raise Notice("Выберите формат ответа сервера.")
    original = urlsplit(address)
    for _ in range(4):
        url = urlsplit(address)
        if (url.scheme != "https" or not url.hostname or url.username is not None or url.port == 0
                or (url.hostname, url.port or 443) != (original.hostname, original.port or 443)):
            raise Notice("Нужна прямая HTTPS-ссылка. Перенаправление на другой сервер или порт запрещено.")
        connection = HTTPSConnection(url.hostname, url.port or 443, timeout=12)
        try:
            path = (url.path or "/") + ("?" + url.query if url.query else "")
            connection.request("GET", path, headers={"User-Agent": CLIENTS[client], "Accept-Encoding": "gzip, deflate"})
            response = connection.getresponse()
            if response.status in (301, 302, 303, 307, 308):
                location = response.getheader("Location")
                if not isinstance(location, str) or not location or len(location) > 8192:
                    raise Notice("Проверьте прямую ссылку на подписку.")
                address = urljoin(address, location)
                continue
            if response.status != 200:
                raise Notice(f"Сервер ответил HTTP {response.status}. Проверьте ссылку и срок подписки.")
            body = feed_body(response)
            info = response.getheader("Subscription-Userinfo")
            if isinstance(info, str):
                for part in info.split(";"):
                    key, _, value = part.strip().partition("=")
                    if key.lower() in ("upload", "download", "total", "expire") and value.isdecimal() and len(value) < 19:
                        metadata[key.lower()] = int(value)
            return body
        except ssl.SSLCertVerificationError:
            raise Notice("Не удалось проверить сертификат HTTPS. Запросите у провайдера адрес с верным сертификатом.") from None
        except TimeoutError:
            raise Notice("Сервер подписки не ответил вовремя. Повторите импорт.") from None
        except (HTTPException, OSError):
            raise Notice("Не удалось загрузить подписку. Проверьте адрес сервера и доступность сети.") from None
        finally:
            connection.close()
    raise Notice("Слишком много перенаправлений. Нужна прямая ссылка.")


def import_nodes(text, client="auto", metadata=None):
    text = unwrap(text)
    if len(text.encode()) > LIMIT:
        raise Notice("Размер подписки превышает 1 МиБ.")
    if text.startswith("https://") and len(text.splitlines()) == 1:
        text = download(text, client, metadata if metadata is not None else {})
    if text.startswith("http://"):
        raise Notice("Для загрузки нужна HTTPS-ссылка. Можно импортировать уже скачанный файл.")
    try:
        items = entries(text)
    except (ValueError, RecursionError):
        raise Notice("Не удалось прочитать подписку. Проверьте формат JSON, YAML или Base64.") from None
    nodes = []
    seen = set()
    skipped = 0
    for line in items:
        try:
            node = parse_node(line)
        except (ValueError, TypeError, KeyError, AttributeError, IndexError, OverflowError, RecursionError):
            skipped += 1
            continue
        identity = node_key(node)
        if identity not in seen:
            seen.add(identity)
            nodes.append(node)
        if len(nodes) > 512:
            raise Notice("Слишком много серверов. Максимум — 512.")
    if not nodes:
        raise Notice("Подходящих серверов нет. Попробуйте другой формат ответа или импорт файла.")
    return nodes, skipped


def node_key(node):
    return json.dumps({k: v for k, v in node.items() if k != "kiTitle"}, sort_keys=True)


def describe(node):
    host, port = endpoint(node)
    stream = node.get("streamSettings", {})
    server = node["settings"].get("vnext", [{}])[0]
    user = server.get("users", [{}])[0]
    labels = [node["protocol"], stream.get("network", "tcp"), stream.get("security")]
    if user.get("flow") == "xtls-rprx-vision":
        labels.append("Vision")
    if user.get("encryption", "none") != "none":
        labels.append("VLESS Enc")
    if ":" in host:
        host = f"[{host}]"
    return " · ".join([item.upper() for item in labels if item and item != "none"] + [f"{host}:{port}"])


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
        if not gui and not os.isatty(0):
            raise Notice("Нет доступа к окну sudo. В графическом терминале выполните systemctl --user "
                         "import-environment DISPLAY WAYLAND_DISPLAY XAUTHORITY и затем "
                         "systemctl --user restart kilink-panel.service.")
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

"""Compatible with Android CsqttLink, and a separate VK ID authorization flow."""
import base64
import hashlib
import ipaddress
import json
import re
import secrets
import time
from http.client import HTTPSConnection
from urllib.parse import unquote, urlencode

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from profiles import Notice

REDIRECT = "http://127.0.0.1:24980/vk/callback"


def valid(condition):
    if not condition:
        raise ValueError


def decode(value):
    valid(not re.search(r"%(?![0-9a-fA-F]{2})", value))
    return unquote(value, errors="strict")


def open_body(text):
    text = text.strip()
    valid(text[:8].lower() == "csqtt://" and 8 < len(text) <= 65536)
    body = text[8:].strip()
    if body.lower().startswith("connect?") or "@" in body:
        return body
    encoded = "".join(body.split())
    raw = base64.b64decode(encoded + "=" * (-len(encoded) % 4), altchars=b"-_", validate=True)
    valid(len(raw) >= 28)
    # Public interoperability constant from UiUtils.kt. Treat the entire link as a secret.
    key = hashlib.sha256(b"csqtt-chiper-key").digest()
    body = AESGCM(key).decrypt(raw[:12], raw[12:], None).decode().strip()
    if body[:8].lower() == "csqtt://":
        body = body[8:]
    if not body.lower().startswith("connect?") and "@" not in body and "host=" in body:
        body = "connect?" + body
    return body


def parse_fields(query):
    fields = {}
    query = query.replace("&amp;", "&")
    if query.startswith("v=2host="):
        query = re.sub(r"(?<=\w)(?=(?:host|peer|password|hashes|token|power|workers|client)=)", "&", query)
    for pair in re.split("[&;]", query):
        if not pair:
            continue
        key, sep, value = pair.partition("=")
        key = decode(key)
        valid(sep and key and key not in fields)
        fields[key] = value
    valid(decode(fields["v"]) == "2")
    return fields


def call_hash(raw):
    value = re.sub(r"^(?:https?://)?(?:m\.)?vk\.(?:ru|com)/call/join/", "", decode(raw), flags=re.IGNORECASE)
    value = re.split("[?#]", value)[0].rstrip("/")
    valid(16 <= len(value) <= 2048 and value.isprintable() and not re.search(r"[\s,]", value))
    return value


def participant(text):
    try:
        body = open_body(text)
        if body.lower().startswith("connect?"):
            fields = parse_fields(body[8:].split("#", 1)[0])
            host = decode(fields["host"])
            port = int(decode(fields["peer"]))
            password = decode(fields.get("password", ""))
        else:
            raw, sep, addr = body.rpartition("@")
            valid(sep and raw)
            host, port = addr.rsplit(":", 1)
            port, password, fields = int(port), decode(raw), {}
        valid(0 < port < 65536)
        if ":" in host:
            ip = ipaddress.IPv6Address(host.strip("[]"))
            valid(not (ip.is_loopback or ip.is_unspecified or ip.is_multicast))
            host = f"[{ip}]"
        else:
            host = host.encode("idna").decode("ascii").lower()
            valid(len(host) <= 253 and host not in ("localhost", "0.0.0.0") and not host.startswith("127."))
            valid(all(re.fullmatch(r"[a-z0-9][a-z0-9-]{0,62}", label) for label in host.split(".")))
        if not password:
            raise Notice("Ссылка не содержит пароль туннеля. Попросите полную ссылку участника.")
        valid(len(password.encode()) <= 128 and password.isprintable() and not re.search(r"[\s|]", password))
        hashes = [call_hash(item) for item in fields["hashes"].split("+")] if "hashes" in fields else []
        valid(len(hashes) == len(set(hashes)) <= 6)
        token = decode(fields.get("token", ""))
        if "token" in fields:
            valid(not hashes and 0 < len(token) <= 4096 and token.isprintable() and not re.search(r"\s", token))
        power = int(decode(fields.get("power", fields.get("workers", "0"))))
        return {"peer": f"{host}:{port}", "password": password, "hashes": ",".join(hashes),
                "token": token, "workers": min(32, max(10, power)) if power > 0 else 10}
    except (InvalidTag, ValueError, KeyError, UnicodeError) as exc:
        raise Notice("Не удалось прочитать ссылку участника. Скопируйте csqtt:// целиком.") from exc


class Login:
    """Single-use VK ID PKCE authorization for a registered desktop application."""

    def __init__(self, client):
        if not re.fullmatch(r"[1-9][0-9]{1,14}", client):
            raise Notice("Укажите ID приложения VK ID, зарегистрированного для локального входа.")
        self.client = client
        self.state = secrets.token_urlsafe(32)
        self.verifier = secrets.token_urlsafe(48)
        self.deadline = time.monotonic() + 300

    def url(self):
        digest = hashlib.sha256(self.verifier.encode()).digest()
        return "https://id.vk.ru/authorize?" + urlencode({
            "response_type": "code", "client_id": self.client, "redirect_uri": REDIRECT,
            "state": self.state, "code_challenge_method": "S256",
            "code_challenge": base64.urlsafe_b64encode(digest).decode().rstrip("="),
        })

    def complete(self, query):
        if time.monotonic() >= self.deadline or not secrets.compare_digest(query.get("state", ""), self.state):
            raise Notice("Вход устарел или был начат в другой вкладке.")
        self.deadline = 0
        if not query.get("code"):
            raise Notice("Вход отменён в VK ID.")
        params = urlencode({"grant_type": "authorization_code", "client_id": self.client,
                            "redirect_uri": REDIRECT, "state": self.state, "code_verifier": self.verifier,
                            "device_id": query.get("device_id", "")})
        connection = HTTPSConnection("id.vk.ru", timeout=12)
        try:
            connection.request("POST", "/oauth2/auth?" + params, urlencode({"code": query["code"]}),
                               {"Content-Type": "application/x-www-form-urlencoded"})
            response = connection.getresponse()
            data = json.loads(response.read(65536))
            if (response.status != 200 or not data.get("access_token") or not data.get("user_id")
                    or data.get("state", self.state) != self.state):
                raise Notice("VK ID не подтвердил вход. Проверьте регистрацию приложения.")
            return {"token": data["access_token"], "uid": str(int(data["user_id"])), "client": self.client,
                    "expires": int(time.time()) + int(data.get("expires_in", 3600))}
        finally:
            connection.close()

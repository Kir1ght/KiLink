"""One local policy for Xray TUN and the VK client. No external rule downloads."""
import ipaddress
import json
import re
from pathlib import Path

ASSETS = Path("/usr/share/kilink")
GROUPS = ("block", "proxy", "direct")
LABELS = {"block": "Блокировать", "proxy": "Через VPN", "direct": "Напрямую"}
LAN = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16"]


class InvalidRules(ValueError):
    pass


def parse_entry(text):
    try:
        if "%" in text:
            raise ValueError
        if "/" in text or ":" in text or re.fullmatch(r"[0-9.]+", text):
            # A typo in the network address must never widen a direct exception.
            return "ip:" + str(ipaddress.ip_network(text, strict=True))
        value = text.removeprefix("*.").removesuffix(".").encode("idna").decode().lower()
        if len(value) > 253 or "." not in value or not re.search("[a-z]", value.split(".")[-1]):
            raise ValueError
        if not all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", s) for s in value.split(".")):
            raise ValueError
        return "domain:" + value
    except ValueError:
        raise InvalidRules("Нужен домен без https://, IP или адрес сети с префиксом.") from None


def policy(settings):
    if not isinstance(settings, dict) or settings.keys() - {"mode", "ru", "lan", "ads", "fallback", *GROUPS}:
        raise InvalidRules("Неизвестный формат правил.")
    if settings.get("mode", "simple") not in ("simple", "normal"):
        raise InvalidRules("Выберите режим правил.")
    if any(type(settings.get(key, False)) is not bool for key in ("ru", "ads", "lan")):
        raise InvalidRules("Проверьте переключатели правил.")
    groups = {k: [] for k in GROUPS}
    for key in GROUPS:
        raw = settings.get(key, "")
        if not isinstance(raw, str) or len(raw) > 32768:
            raise InvalidRules("Список слишком длинный.")
        if settings.get("mode") != "normal":
            continue
        for line, item in enumerate(raw.splitlines(), 1):
            if not item.strip():
                continue
            try:
                groups[key].append(parse_entry(item.strip()))
            except InvalidRules as exc:
                raise InvalidRules(f"«{LABELS[key]}», строка {line}. {exc}") from None
        groups[key] = list(dict.fromkeys(groups[key]))
    if settings.get("ru"):
        groups["direct"].append("geosite:category-ru")
    if settings.get("ads"):
        groups["block"].append("geosite:category-ads-all")
    if settings.get("fallback", "proxy") not in ("proxy", "direct"):
        raise InvalidRules("Выберите маршрут для остальных адресов.")
    selective = settings.get("mode") == "normal" and settings.get("fallback") == "direct"
    if selective and not groups["proxy"]:
        raise InvalidRules("Добавьте хотя бы один адрес в «Через VPN», иначе весь трафик пойдёт напрямую.")
    result = {"global": not selective, "lan": settings.get("lan", False), **groups}
    if sum(map(len, groups.values())) > 1024 or len(json.dumps(result)) > 49152:
        raise InvalidRules("Сократите списки: до 1024 правил и 48 КиБ вместе с наборами.")
    return result


def vk_policy(rules):
    # IPv6 is blocked at the routing table in VK mode; the relay only parses IPv4.
    result = rules.copy()
    for key in GROUPS:
        result[key] = [item for item in rules[key] if not (item.startswith("ip:") and ":" in item[3:])]
    return json.dumps(result, separators=(",", ":"))


def xray_rules(rules):
    result = []
    for key in GROUPS:
        domains = []
        networks = LAN + ["fc00::/7", "fe80::/10"] if key == "direct" and rules["lan"] else []
        for entry in rules[key]:
            kind, value = entry.split(":", 1)
            if kind == "geosite":
                domains.extend((ASSETS / (value + ".txt")).read_text(encoding="utf-8").splitlines())
            elif kind == "ip":
                networks.append(value)
            else:
                domains.append(entry)
        # Separate rules: Xray combines different fields in a rule with AND.
        for field, values in (("domain", domains), ("ip", networks)):
            if values:
                result.append({"type": "field", "inboundTag": ["desktop"], "outboundTag": key, field: values})
    if not rules["global"]:
        result.append({"type": "field", "inboundTag": ["desktop"], "network": "tcp,udp", "outboundTag": "direct"})
    return result

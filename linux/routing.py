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


def entries(raw, key):
    if not isinstance(raw, str) or len(raw) > 32768:
        raise InvalidRules("Список слишком длинный.")
    result = {}
    for line, item in enumerate(raw.splitlines(), 1):
        if not item.strip():
            continue
        try:
            result[parse_entry(item.strip())] = None
        except InvalidRules as exc:
            raise InvalidRules(f"«{LABELS[key]}», строка {line}. {exc}") from None
    return list(result)


def portable_rules(data, *, active=True):
    if (not isinstance(data, dict) or set(data) != {"format", "ip", "lan", "proxy", "direct"}
            or data["format"] != "kilink-ru-1" or type(data["ip"]) is not bool or type(data["lan"]) is not bool):
        raise InvalidRules("Ожидается файл правил KiLink RU.")
    if not all(isinstance(data[k], str) for k in ("proxy", "direct")):
        raise InvalidRules("Ожидаются два списка адресов.")
    if len((data["proxy"] + data["direct"]).encode("utf-16-le")) > 32768:
        raise InvalidRules("Сократите списки до 16 384 символов.")
    # Inactive drafts have no effect on other modes. Check syntax before activation.
    if not active:
        return data
    rules = entries(data["proxy"], "proxy") + entries(data["direct"], "direct")
    if len(rules) > 512 or sum(map(len, rules)) > 32768:
        raise InvalidRules("Сократите списки: до 512 правил и 16 384 символов.")
    return data


def policy(settings):
    allowed = {"mode", "ru", "simpleRu", "ruRules", "lan", "ads", "fallback", *GROUPS}
    if not isinstance(settings, dict) or settings.keys() - allowed:
        raise InvalidRules("Неизвестный формат правил.")
    if settings.get("mode", "simple") not in ("simple", "normal"):
        raise InvalidRules("Выберите режим правил.")
    if any(type(settings.get(key, False)) is not bool for key in ("ru", "simpleRu", "ads", "lan")):
        raise InvalidRules("Проверьте переключатели правил.")
    normal = settings.get("mode") == "normal"
    # Before 2.5.3 "ru" meant domains only, in both modes. Never widen that on upgrade.
    simple_ru = not normal and settings.get("simpleRu", False)
    if "ruRules" in settings or settings.get("simpleRu"):
        portable_rules(settings.get("ruRules"), active=simple_ru)
    groups = {k: [] for k in GROUPS}
    for key in GROUPS:
        raw = settings.get(key, "")
        if not isinstance(raw, str) or len(raw) > 32768:
            raise InvalidRules("Список слишком длинный.")
        if normal:
            groups[key] = entries(raw, key)
    lan = settings.get("lan", False)
    if simple_ru:
        preset = settings["ruRules"]
        lan = preset["lan"]
        for key in ("proxy", "direct"):
            groups[key] = entries(preset[key], key)
        if preset["ip"]:
            groups["direct"].append("geoip:ru")
    if simple_ru or ((normal or "simpleRu" not in settings) and settings.get("ru")):
        groups["direct"].append("geosite:category-ru")
    if settings.get("ads"):
        groups["block"].append("geosite:category-ads-all")
    if settings.get("fallback", "proxy") not in ("proxy", "direct"):
        raise InvalidRules("Выберите маршрут для остальных адресов.")
    selective = settings.get("mode") == "normal" and settings.get("fallback") == "direct"
    if selective and not groups["proxy"]:
        raise InvalidRules("Добавьте хотя бы один адрес в «Через VPN», иначе весь трафик пойдёт напрямую.")
    result = {"global": not selective, "lan": lan, **groups}
    if simple_ru:
        result["proxy_dns"] = True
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
    # Xray uses first match. Resolve all user actions before any built-in category.
    if rules.get("proxy_dns"):
        result.append({"type": "field", "inboundTag": ["desktop"], "outboundTag": "proxy", "port": "53"})
    split = "geosite:category-ads-all" in rules["block"]
    stages = (("block", False), ("proxy", False), ("direct", False))
    if split:
        stages += (("block", True), ("direct", True))
    for key, preset in stages:
        domains = []
        networks = LAN + ["fc00::/7", "fe80::/10"] if preset == split and key == "direct" and rules["lan"] else []
        for entry in rules[key]:
            kind, value = entry.split(":", 1)
            if split and (kind in ("geosite", "geoip")) != preset:
                continue
            if kind == "geosite":
                domains.extend((ASSETS / (value + ".txt")).read_text(encoding="utf-8").splitlines())
            elif entry == "geoip:ru":
                networks.extend((ASSETS / "geoip-ru.txt").read_text(encoding="ascii").splitlines())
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

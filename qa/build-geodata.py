"""Reproduce the two offline Xray protobuf assets and the Rust suffix list."""
import ipaddress
import re
import sys
from pathlib import Path

BASE = Path(__file__).resolve().parents[1] / "mobile/app/src/main/assets/geosite"
GROUPS = {
    "google", "youtube", "meta", "twitter", "discord", "openai", "anthropic", "github",
    "netflix", "spotify", "twitch", "cloudflare", "russia-blocked", "international",
}
REQUIRED = (
    "google", "youtube", "gmail", "android", "chrome", "blogger", "googlemail", "googleusercontent",
    "facebook", "instagram", "whatsapp", "threads", "twitter", "discord", "telegram", "signal",
    "openai", "chatgpt", "anthropic", "claude", "github", "gitlab", "cloudflare", "proton", "docker",
    "spotify", "netflix", "twitch", "steam", "steampowered", "steamcommunity", "epicgames", "xbox",
    "playstation", "nintendo", "microsoft", "apple", "adobe", "nvidia", "intel", "amd", "wikipedia",
    "wikimedia", "rutracker", "rutor", "flibusta", "meduza", "bbc", "dw", "svoboda", "novayagazeta",
)
ZONES = ("ru", "su", "xn--p1ai")


def varint(number):
    return bytes([number]) if number < 128 else bytes([128 | (number & 127)]) + varint(number >> 7)


def field(key, payload):
    return bytes([key * 8 + 2]) + varint(len(payload)) + payload


def record(name, entries):
    return field(1, field(1, name.upper().encode()) + b"".join(field(2, item) for item in entries))


def save(name, data):
    path = BASE / name
    if "--check" in sys.argv:
        if path.read_bytes() != data:
            raise ValueError(f"{name}: stale asset")
    else:
        path.write_bytes(data)


def generate():
    groups = {}
    seen = set()
    for line in (BASE / "force-vpn.txt").read_text().splitlines():
        if not line or line.startswith("#"):
            continue
        if line.startswith("["):
            current = line[1:-1]
            if not line.endswith("]") or current in groups or current not in GROUPS:
                raise ValueError(f"Bad Force VPN category: {line}")
            groups[current] = []
            continue
        names = [line[2:] + "." + tld for tld in ZONES] if line.startswith("*:") else [line]
        for name in names:
            if not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", name) or name in seen:
                raise ValueError(name)
            seen.add(name)
            groups[current].append("domain:" + name)
    if groups.keys() != GROUPS or not all(groups.values()):
        raise ValueError("Missing or empty Force VPN category")
    missing = {f"{label}.{zone}" for label in REQUIRED for zone in ZONES} - seen
    if missing:
        raise ValueError(f"Missing Force VPN entries: {sorted(missing)}")
    save("force-vpn-domains.txt", "".join(f"domain:{name}\n" for name in sorted(seen)).encode())
    for key in ("category-ru", "category-ads-all"):
        groups[key] = (BASE / (key + ".txt")).read_text().splitlines()
    groups["aliexpress"] = ["domain:" + domain for domain in
        ("aliexpress.ru", "aliexpress.com", "aliexpress-media.com", "alicdn.com", "aliimg.com", "mmstat.com")]
    if not set(groups["aliexpress"]).issubset(groups["category-ru"]):
        raise ValueError("Incomplete AliExpress category")
    for entry in groups["category-ru"]:
        kind, host = entry.split(":", 1)
        if kind not in {"domain", "full"} or host != host.lower().strip("."):
            raise ValueError(entry)
        if host not in ZONES and any(
            host == d or host.endswith("." + d) or (kind == "domain" and d.endswith("." + host)) for d in seen
        ):
            raise ValueError(f"Force VPN overlaps RU: {entry}")

    def domain(entry):
        kind, text = entry.split(":", 1)
        return bytes([8, {"regexp": 1, "domain": 2, "full": 3}[kind]]) + field(2, text.encode())

    sites = b"".join(record(k, map(domain, rows)) for k, rows in groups.items())
    networks = [ipaddress.ip_network(row) for row in (BASE / "geoip-ru.txt").read_text().splitlines()]
    ips = record("ru", (field(1, n.network_address.packed) + b"\x10" + varint(n.prefixlen) for n in networks))
    save("geosite.dat", sites)
    save("geoip.dat", ips)
    print(f"Force VPN: {len(seen)}, RU: {len(groups['category-ru'])}, CIDR: {len(networks)}")


if __name__ == "__main__":
    generate()

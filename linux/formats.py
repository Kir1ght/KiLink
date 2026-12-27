"""Rebuild individual outbounds from known fields. Never run an imported config."""
import base64
import ipaddress
import json
import re
from urllib.parse import parse_qs, unquote, urlsplit

import yaml


def decode(value):
    return base64.b64decode(value + "=" * (-len(value) % 4), altchars=b"-_", validate=True).decode("utf-8-sig")


def check(ok):
    if not ok:
        raise ValueError


def text(value):
    check(isinstance(value, str) and len(value) <= 8192 and not any(ord(c) < 32 for c in value))
    return value


def endpoint(host, port):
    host = text(host).strip("[]")
    try:
        host = str(ipaddress.ip_address(host))
    except ValueError:
        host = host.encode("idna").decode()
        check(len(host) <= 253 and all(re.fullmatch(r"[a-zA-Z0-9_-]{1,63}", s) for s in host.split(".")))
    check(str(port).isdecimal() and 0 < int(port) <= 65535)
    return {"address": host, "port": int(port)}


def xhttp_extra(value):
    if isinstance(value, str):
        value = json.loads(text(value))
    check(isinstance(value, dict) and not value.get("downloadSettings"))
    allowed = {}
    for key in ("xPaddingBytes", "xPaddingKey", "xPaddingHeader", "xPaddingPlacement", "xPaddingMethod",
                "uplinkHTTPMethod", "scMaxEachPostBytes", "scMinPostsIntervalMs", "scStreamUpServerSecs"):
        if key in value:
            allowed[key] = text(str(value[key]))
    for key in ("noGRPCHeader", "noSSEHeader", "xPaddingObfsMode"):
        if key in value:
            check(type(value[key]) is bool)
            allowed[key] = value[key]
    return allowed


def build(proto, host, port, secret, opts):
    proto = {"ss": "shadowsocks", "hy2": "hysteria", "hysteria2": "hysteria"}.get(proto, proto)
    check(proto in ("vless", "trojan", "vmess", "shadowsocks", "hysteria"))
    check(text(secret))
    server = endpoint(host, port)
    security = opts.get("security") or ("tls" if proto in ("trojan", "hysteria") else "none")
    network = (opts.get("type") or "tcp").lower()
    network = {"websocket": "ws", "splithttp": "xhttp", "http-upgrade": "httpupgrade"}.get(network, network)
    if proto == "hysteria":
        network = "hysteria"
    else:
        check(network in ("tcp", "raw", "ws", "grpc", "xhttp", "httpupgrade"))
    check(security in ("tls", "reality", "none"))
    check(proto not in ("trojan", "hysteria") or security == "tls" or (proto == "trojan" and security == "reality"))
    check(opts.get("headerType", "none") in ("", "none") and not opts.get("plugin") and not opts.get("obfs"))
    encryption = text(opts.get("encryption") or "none")
    if encryption != "none":
        check(proto == "vless" and encryption.startswith("mlkem768x25519plus."))
    stream = {"network": network, "security": security}
    if security != "none":
        tls = {"serverName": text(opts.get("sni") or server["address"])}
        if opts.get("fp"):
            tls["fingerprint"] = text(opts["fp"])
        if security == "reality":
            check(opts.get("pbk"))
            tls.update(publicKey=text(opts["pbk"]), shortId=text(opts.get("sid") or ""),
                       spiderX=text(opts.get("spx") or ""))
            if opts.get("pqv"):
                tls["mldsa65Verify"] = text(opts["pqv"])
            tls.setdefault("fingerprint", "chrome")
        elif opts.get("alpn"):
            value = opts["alpn"]
            tls["alpn"] = [text(s) for s in value] if isinstance(value, list) else text(value).split(",")
        stream[security + "Settings"] = tls
    if network in ("ws", "httpupgrade", "xhttp"):
        settings = {"path": text(opts.get("path") or "/"), "host": text(opts.get("host") or "")}
        if network == "xhttp":
            settings["mode"] = text(opts.get("mode") or "auto")
            check(settings["mode"] in ("auto", "packet-up", "stream-up", "stream-one"))
            if opts.get("extra"):
                extra = xhttp_extra(opts["extra"])
                if extra:
                    settings["extra"] = extra
        stream[network + "Settings"] = settings
    elif network == "grpc":
        stream["grpcSettings"] = {"serviceName": text(opts.get("serviceName") or ""),
                                  "multiMode": opts.get("mode") == "multi"}
        if opts.get("authority"):
            stream["grpcSettings"]["authority"] = text(opts["authority"])
    if proto in ("vless", "vmess"):
        user = {"id": secret}
        if proto == "vless":
            user["encryption"] = encryption
            if opts.get("flow"):
                user["flow"] = text(opts["flow"])
        else:
            check(not int(opts.get("aid") or 0))
            user["security"] = text(opts.get("cipher") or "auto")
        server["users"] = [user]
        settings = {"vnext": [server]}
    elif proto == "hysteria":
        stream["hysteriaSettings"] = {"version": 2, "auth": secret}
        settings = dict(server, version=2)
    else:
        server["password"] = secret
        if proto == "shadowsocks":
            method = text(opts["cipher"]).lower()
            check(method in ("aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "chacha20-poly1305",
                             "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305"))
            server["method"] = method
        settings = {"servers": [server]}
    return {"protocol": proto, "settings": settings, "streamSettings": stream}


def display_name(value):
    if not isinstance(value, str):
        return ""
    name = re.sub(r"[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]", "", value).strip()
    return "" if "://" in name or "?" in name else name[:120]


def parse_node(link):
    if isinstance(link, dict):
        title = link.get("remarks") or link.get("name") or link.get("ps") or link.get("tag")
        node = structured(link)
    else:
        if "://" not in link and "%3a%2f%2f" in link.lower():
            link = unquote(link)
        title = unquote(link.partition("#")[2])
        if link.lower().startswith("vmess://") and "@" not in link.partition("#")[0]:
            payload = json.loads(decode(unquote(link[8:].split("#")[0])))
            title = title or payload.get("ps")
            node = vmess(payload)
        else:
            node = from_uri(link)
    if name := display_name(title):
        node["kiTitle"] = name
    return node


def vmess(v):
    return build("vmess", v["add"], v["port"], v["id"], {
        "type": v.get("net"), "security": v.get("tls"), "cipher": v.get("scy"), "aid": v.get("aid"),
        "host": v.get("host"), "path": v.get("path"), "serviceName": v.get("path"),
        "headerType": v.get("type", "none"), "sni": v.get("sni") or v.get("host"),
        "fp": v.get("fp"), "alpn": v.get("alpn")})


def from_uri(link):
    scheme, sep, body = link.partition("://")
    check(sep)
    link = scheme.lower() + sep + body
    if link.startswith("ss://") and "@" not in link.split("#")[0]:
        value = decode(link[5:].split("#")[0])
        credentials, address = value.rsplit("@", 1)
        url = urlsplit("ss://" + address)
    else:
        url = urlsplit(link)
        check(url.username)
        credentials = unquote(url.username)
        if url.password is not None:
            check(url.scheme in ("ss", "hy2", "hysteria2", "vmess"))
            credentials += ":" + unquote(url.password)
    opts = {k: v[0] for k, v in parse_qs(url.query.replace("+", "%2B"), max_num_fields=80).items()}
    for short, alias in (("sni", "serverName"), ("pbk", "publicKey"), ("sid", "shortId"),
                         ("pqv", "mldsa65Verify"), ("fp", "fingerprint"), ("spx", "spiderX"),
                         ("serviceName", "service_name"), ("type", "network")):
        if alias in opts:
            opts.setdefault(short, opts[alias])
    if url.scheme == "ss":
        if ":" not in credentials:
            credentials = decode(credentials)
        opts["cipher"], credentials = credentials.split(":", 1)
    if url.scheme == "vmess" and ":" in credentials:
        opts["cipher"], credentials = credentials.split(":", 1)
    if url.scheme == "vmess":
        opts.setdefault("cipher", opts.get("scy", "auto"))
    check(url.scheme != "hysteria")
    return build(url.scheme, url.hostname, url.port, credentials, opts)


def structured(v):
    if "add" in v and "id" in v:
        return vmess(v)
    # Xray/V2Ray: accept legacy vnext/servers and newer flat settings.
    if "protocol" in v:
        proto = v["protocol"]
        cfg = v["settings"]
        server = (cfg.get("vnext") or cfg.get("servers") or [cfg])[0]
        user = (server.get("users") or [server])[0]
        stream = v.get("streamSettings", {})
        network = stream.get("network", "tcp")
        tx = stream.get(network + "Settings", {})
        tls = stream.get(stream.get("security", "tls") + "Settings") or {}
        check(not v.get("proxySettings") and not stream.get("sockopt", {}).get("dialerProxy"))
        check(proto != "hysteria" or tx.get("version") == 2)
        return build(proto, server["address"], server["port"], user.get("id") or user.get("password") or tx.get("auth"), {
            "security": stream.get("security"), "type": network, "flow": user.get("flow"),
            "extra": tx.get("extra", tx), "authority": tx.get("authority"), "pqv": tls.get("mldsa65Verify"),
            "encryption": user.get("encryption") or "none", "aid": user.get("alterId"),
            "cipher": user.get("method") or user.get("security"), "host": tx.get("host") or tx.get("headers", {}).get("Host"),
            "path": tx.get("path"), "serviceName": tx.get("serviceName"), "mode": "multi" if tx.get("multiMode") else tx.get("mode"),
            "sni": tls.get("serverName"), "fp": tls.get("fingerprint"), "alpn": tls.get("alpn"),
            "pbk": tls.get("publicKey") or tls.get("password"), "sid": tls.get("shortId"), "spx": tls.get("spiderX")})
    # Clash/Mihomo and sing-box.
    proto = v["type"]
    tx = v.get("transport", {})
    net = tx.get("type") or v.get("network", "tcp")
    tx = tx or v.get(net + "-opts", {})
    tls = v.get("tls")
    secure = tls.get("enabled") if isinstance(tls, dict) else tls
    tls = tls if isinstance(tls, dict) else {}
    reality = v.get("reality-opts") or tls.get("reality") or {}
    check(not v.get("detour") and not v.get("dialer-proxy"))
    check(proto != "hysteria")
    return build(proto, v["server"], v.get("port") or v.get("server_port"), v.get("uuid") or v.get("password"), {
        "type": net, "security": "reality" if reality.get("enabled", bool(reality)) else "tls" if secure else None,
        "cipher": v.get("method") or v.get("cipher"), "aid": v.get("alterId") or v.get("alter_id"),
        "flow": v.get("flow"), "plugin": v.get("plugin"), "obfs": v.get("obfs"),
        "encryption": v.get("encryption"), "extra": tx.get("extra"), "mode": tx.get("mode"),
        "pqv": reality.get("mldsa65-verify") or reality.get("mldsa65_verify"),
        "path": tx.get("path"), "host": tx.get("host") or tx.get("headers", {}).get("Host"),
        "serviceName": tx.get("grpc-service-name") or tx.get("service_name"),
        "sni": v.get("servername") or v.get("sni") or tls.get("server_name"),
        "alpn": v.get("alpn") or tls.get("alpn"), "fp": v.get("client-fingerprint") or tls.get("utls", {}).get("fingerprint"),
        "pbk": reality.get("public-key") or reality.get("public_key"),
        "sid": reality.get("short-id") or reality.get("short_id")})


class LimitedLoader(yaml.SafeLoader):
    def compose_node(self, parent, index):
        # Reject aliases (including recursive ones) and excessively nested documents.
        if self.check_event(yaml.AliasEvent) or len(self.states) > 48:
            raise ValueError
        return super().compose_node(parent, index)


def entries(text):
    text = text.lstrip("\ufeff").strip()
    if "://" not in text and "%3a%2f%2f" in text.lower():
        text = unquote(text)
    if not any(k in text for k in (":", "{", "[")):
        text = decode("".join(text.split())).strip()
    if text.startswith(("{", "[")):
        data = json.loads(text)
    elif re.search(r"(?m)^\s*(?:(?:proxies|payload|outbounds)\s*:|-\s+(?:name|type|server)\s*:)", text):
        try:
            data = yaml.load(text, Loader=LimitedLoader)
        except yaml.YAMLError:
            raise ValueError from None
    else:
        return [s for line in text.splitlines() if (s := line.strip()) and not s.startswith(("#", "//", ";"))]
    return list(expand(data))


def expand(item, title="", depth=0):
    """Unpack provider containers and multi-user Xray servers, never their routing."""
    check(depth < 12)
    if isinstance(item, list):
        for part in item:
            yield from expand(part, title, depth + 1)
    elif isinstance(item, dict):
        title = item.get("remarks") or item.get("name") or title
        if not (item.get("type") or item.get("protocol")):
            for name in ("proxies", "outbounds", "payload", "links", "nodes", "data", "link"):
                if name in item:
                    yield from expand(item[name], title, depth + 1)
                    return
        if title:
            item = dict(item, remarks=title)
        cfg = item.get("settings")
        if isinstance(cfg, dict) and item.get("protocol"):
            for name in ("vnext", "servers"):
                if isinstance(cfg.get(name), list):
                    for server in cfg[name]:
                        if isinstance(server, dict) and isinstance(server.get("users"), list):
                            for user in server["users"]:
                                yield dict(item, settings={name: [dict(server, users=[user])]})
                        else:
                            yield dict(item, settings={name: [server]})
                    return
        yield item
    elif isinstance(item, str):
        yield item

"""Rebuild individual outbounds from known fields. Never run an imported config."""
import base64
import ipaddress
import json
import re
from urllib.parse import parse_qs, unquote, urlsplit

import yaml


def decode(value):
    return base64.b64decode(value + "=" * (-len(value) % 4), altchars=b"-_", validate=True).decode()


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


def build(proto, host, port, secret, opts):
    proto = {"ss": "shadowsocks", "hy2": "hysteria", "hysteria2": "hysteria"}.get(proto, proto)
    check(proto in ("vless", "trojan", "vmess", "shadowsocks", "hysteria"))
    check(text(secret))
    server = endpoint(host, port)
    security = opts.get("security") or ("tls" if proto in ("trojan", "hysteria") else "none")
    network = opts.get("type") or "tcp"
    if proto == "hysteria":
        network = "hysteria"
    else:
        check(network in ("tcp", "raw", "ws", "grpc", "xhttp", "httpupgrade"))
    check(security in ("tls", "reality", "none"))
    check(proto not in ("trojan", "hysteria") or security == "tls" or (proto == "trojan" and security == "reality"))
    check(opts.get("headerType", "none") in ("", "none") and not opts.get("plugin") and not opts.get("obfs"))
    check(opts.get("encryption", "none") in ("", "none"))
    stream = {"network": network, "security": security}
    if security != "none":
        tls = {"serverName": text(opts.get("sni") or server["address"])}
        if opts.get("fp"):
            tls["fingerprint"] = text(opts["fp"])
        if security == "reality":
            check(opts.get("pbk"))
            tls.update(publicKey=text(opts["pbk"]), shortId=text(opts.get("sid") or ""),
                       spiderX=text(opts.get("spx") or ""))
            tls.setdefault("fingerprint", "chrome")
        elif opts.get("alpn"):
            value = opts["alpn"]
            tls["alpn"] = [text(s) for s in value] if isinstance(value, list) else text(value).split(",")
        stream[security + "Settings"] = tls
    if network in ("ws", "httpupgrade", "xhttp"):
        settings = {"path": text(opts.get("path") or "/"), "host": text(opts.get("host") or "")}
        if network == "xhttp":
            settings["mode"] = text(opts.get("mode") or "auto")
        stream[network + "Settings"] = settings
    elif network == "grpc":
        stream["grpcSettings"] = {"serviceName": text(opts.get("serviceName") or ""),
                                  "multiMode": opts.get("mode") == "multi"}
    if proto in ("vless", "vmess"):
        user = {"id": secret}
        if proto == "vless":
            user["encryption"] = "none"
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


def parse_node(link):
    if isinstance(link, dict):
        return structured(link)
    if link.startswith("vmess://"):
        v = json.loads(decode(link[8:].split("#")[0]))
        return build("vmess", v["add"], v["port"], v["id"], {
            "type": v.get("net"), "security": v.get("tls"), "cipher": v.get("scy"), "aid": v.get("aid"),
            "host": v.get("host"), "path": v.get("path"), "serviceName": v.get("path"),
            "headerType": v.get("type", "none"), "sni": v.get("sni") or v.get("host"),
            "fp": v.get("fp"), "alpn": v.get("alpn")})
    if link.startswith("ss://") and "@" not in link.split("#")[0]:
        value = decode(link[5:].split("#")[0])
        credentials, address = value.rsplit("@", 1)
        url = urlsplit("ss://" + address)
    else:
        url = urlsplit(link)
        check(url.username)
        credentials = unquote(url.username)
        if url.password is not None:
            check(url.scheme in ("ss", "hy2", "hysteria2"))
            credentials += ":" + unquote(url.password)
    opts = {k: v[0] for k, v in parse_qs(url.query, max_num_fields=80).items()}
    if url.scheme == "ss":
        if ":" not in credentials:
            credentials = decode(credentials)
        opts["cipher"], credentials = credentials.split(":", 1)
    check(url.scheme != "hysteria")
    return build(url.scheme, url.hostname, url.port, credentials, opts)


def structured(v):
    # Xray/V2Ray: accept legacy vnext/servers and newer flat settings.
    if "protocol" in v:
        proto = v["protocol"]
        cfg = v["settings"]
        server = (cfg.get("vnext") or cfg.get("servers") or [cfg])[0]
        user = (server.get("users") or [server])[0]
        stream = v.get("streamSettings", {})
        network = stream.get("network", "tcp")
        tx = stream.get(network + "Settings", {})
        tls = stream.get("tlsSettings") or stream.get("realitySettings") or {}
        check(not v.get("proxySettings") and not stream.get("sockopt", {}).get("dialerProxy"))
        check(proto != "hysteria" or tx.get("version") == 2)
        return build(proto, server["address"], server["port"], user.get("id") or user.get("password") or tx.get("auth"), {
            "security": stream.get("security"), "type": network, "flow": user.get("flow"),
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
    if not any(k in text for k in (":", "{", "[")):
        text = decode("".join(text.split())).strip()
    if text.startswith(("{", "[")):
        data = json.loads(text)
    elif re.search(r"(?m)^\s*(?:proxies|payload|outbounds)\s*:", text):
        try:
            data = yaml.load(text, Loader=LimitedLoader)
        except yaml.YAMLError:
            raise ValueError from None
    else:
        return [s.strip() for s in text.splitlines() if s.strip() and not s.startswith("#")]
    result = []
    for item in data if isinstance(data, list) else [data]:
        if isinstance(item, dict):
            for name in ("proxies", "outbounds", "payload"):
                if name in item and isinstance(item[name], list):
                    result.extend(item[name])
                    break
            else:
                result.append(item)
        elif isinstance(item, str):
            result.append(item)
    return result

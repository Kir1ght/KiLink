"""Use check-proxy.sh. All Xray inbounds and both fake upstreams are loopback-only."""
import json
import os
import socket
import struct
import subprocess
import time
from pathlib import Path

import kilink
import routing

LOCAL = "127.0.0.1"


def exact(client, count):
    data = b""
    while len(data) < count:
        part = client.recv(count - len(data))
        assert part, (len(data), count)
        data += part
    return data


def query(domain, kind):
    question = b"".join(bytes([len(label)]) + label.encode() for label in domain.split("."))
    packet = struct.pack("!6H", 123, 256, 1, 0, 0, 0) + question + b"\0" + struct.pack("!HH", kind, 1)
    with socket.create_connection((LOCAL, 10899), timeout=2) as client:
        client.sendall(b"\x05\x01\x00")
        assert exact(client, 2) == b"\x05\x00"
        client.sendall(b"\x05\x01\x00\x01\xc0\x00\x02\x01\x00\x35")
        assert exact(client, 10)[:2] == b"\x05\x00"
        client.sendall(struct.pack("!H", len(packet)) + packet)
        if kind == 28:
            length = int.from_bytes(exact(client, 2), "big")
            ident, flags, _, answers = struct.unpack("!4H", exact(client, length)[:8])
            assert ident == 123 and (flags & 15) == 0 and answers == 0
        else:
            return client.dup()
    return None


def named_request(domain):
    with socket.create_connection((LOCAL, 10899), timeout=2) as client:
        client.sendall(b"\x05\x01\x00")
        assert exact(client, 2) == b"\x05\x00"
        host = domain.encode()
        client.sendall(b"\x05\x01\x00\x03" + bytes([len(host)]) + host + b"\x00\x50")
        assert exact(client, 10)[:2] == b"\x05\x00"
        client.sendall(b"GET / HTTP/1.1\r\nHost: " + host + b"\r\n\r\n")
        return client.dup()


def transport_check(secure):
    with socket.socket(type=socket.SOCK_DGRAM) as receiver:
        port = secure.getsockname()[1]
        receiver.bind((LOCAL, port))
        # Xray chooses a route once per SOCKS UDP association. Use a fresh
        # one per flow so the second probe does not reuse the first route.
        for target in (444, 443):
            with (socket.create_connection((LOCAL, 10899), timeout=2) as control,
                  socket.socket(type=socket.SOCK_DGRAM) as udp):
                control.sendall(b"\x05\x01\x00")
                assert exact(control, 2) == b"\x05\x00"
                control.sendall(b"\x05\x03\x00\x01" + bytes(6))
                ack = exact(control, 10)
                assert ack[:2] == b"\x05\x00"
                dest = (LOCAL, int.from_bytes(ack[8:], "big"))
                header = b"\x00\x00\x00\x01\xc0\x00\x02\x01"
                receiver.settimeout(2 if target == 444 else .5)
                udp.sendto(header + struct.pack("!H", target) + b"probe", dest)
                try:
                    assert receiver.recv(128) == b"probe"
                except TimeoutError:
                    assert target == 443
                else:
                    assert target == 444
    with socket.create_connection((LOCAL, 10899), timeout=2) as control:
        control.sendall(b"\x05\x01\x00")
        assert exact(control, 2) == b"\x05\x00"
        control.sendall(b"\x05\x01\x00\x01\xc0\x00\x02\x01\x01\xbb")
        assert exact(control, 10)[:2] == b"\x05\x00"
        control.sendall(b"probe")
        secure.settimeout(2)
        with secure.accept()[0] as upstream:
            upstream.settimeout(2)
            assert exact(upstream, 5) == b"probe"
    print("UDP 444 and TCP 443 forwarded, UDP 443 blocked PASS")


def run(config, domain, expected, named=False):
    with socket.create_server((LOCAL, 0)) as plain, socket.create_server((LOCAL, 0)) as secure:
        # Replace transport targets only. Keep the actual routing and DNS policy.
        config["inbounds"] = [{"listen": LOCAL, "port": 10899, "tag": config["inbounds"][0]["tag"],
                               "protocol": "socks", "settings": {"auth": "noauth", "udp": True}}]
        config["outbounds"][0] = {"protocol": "freedom", "tag": "proxy", "settings": {
            "redirect": f"{LOCAL}:{secure.getsockname()[1]}"}}
        dns = next(o for o in config["outbounds"] if o["tag"] == "resolver")
        dns["settings"].update(rewriteAddress=LOCAL, rewritePort=plain.getsockname()[1])
        for server in config["dns"]["servers"]:
            if isinstance(server, dict) and server["address"] == "tcp+local://77.88.8.8:53":
                server["address"] = f"tcp+local://{LOCAL}:{plain.getsockname()[1]}"
        assert all(i["protocol"] == "socks" and i["listen"] == LOCAL for i in config["inbounds"])
        with subprocess.Popen(["xray", "run", "-format", "json", "-c", "stdin:"],
                              stdin=subprocess.PIPE, stdout=subprocess.DEVNULL) as proc:
            try:
                proc.stdin.write(json.dumps(config).encode())
                proc.stdin.close()
                for _ in range(100):
                    assert proc.poll() is None
                    try:
                        socket.create_connection((LOCAL, 10899), timeout=.1).close()
                        break
                    except OSError:
                        time.sleep(.02)
                if domain == "i.ytimg.com":
                    transport_check(secure)
                query(domain, 28)
                with named_request(domain) if named else query(domain, 1):
                    target, other = (plain, secure) if expected == "direct" else (secure, plain)
                    target.settimeout(2)
                    with target.accept()[0] as upstream:
                        upstream.settimeout(2)
                        prefix = exact(upstream, 4)
                        if named:
                            assert exact(upstream, 10)[0] & 128 == 0
                        elif expected == "direct":
                            assert prefix[2:] == b"\x00\x7b"
                        else:
                            assert prefix[:2] == b"\x16\x03"  # TLS ClientHello via proxy
                        other.setblocking(False)
                        try:
                            other.accept()[0].close()
                        except BlockingIOError:
                            pass
                        else:
                            raise AssertionError("query reached both upstreams")
            finally:
                proc.kill()
                proc.wait()
        print(domain, "hostname" if named else "DNS", expected, "PASS")


if __name__ == "__main__":
    if os.path.exists("/dev/net/tun") or socket.if_nameindex() != [(1, "lo")]:
        raise SystemExit("use check-proxy.sh")
    rules = routing.policy({"mode": "simple", "simpleRu": True,
                            "ruRules": {"format": "kilink-ru-1", "ip": True, "lan": True,
                                        "proxy": "login.aliexpress.com"}})
    for source in ("Linux", "Android"):
        print(source)
        for name, result in (("m.aliexpress.com", "direct"), ("foo.alicdn.com", "direct"),
                             ("login.aliexpress.com", "proxy"), ("i.ytimg.com", "proxy"),
                             ("maps.google.ru", "proxy"), ("ozon.ru", "hostname")):
            cfg = (kilink.xray_config({"protocol": "freedom"}, 12000, "fixture", routing.xray_rules(rules),
                                     {"capture": "proxy"}) if source == "Linux"
                   else json.loads(Path("/shops.json").read_text()))
            # The Android shops fixture deliberately overrides google.ru to direct.
            override = source == "Android" and name == "maps.google.ru"
            run(cfg, name, "direct" if result == "hostname" or override else result, named=result == "hostname")
    run(json.loads(Path("/strict.json").read_text()), "m.aliexpress.com", "proxy")

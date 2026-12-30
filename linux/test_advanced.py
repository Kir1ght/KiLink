import base64
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import desktop
import kilink
import meter
import panel
import profiles

LINK = "vless://00000000-0000-4000-8000-000000000002@edge.example.org:443?security=tls"


class FormatTests(unittest.TestCase):
    def test_clash_and_skipped_protocol(self):
        body = """proxies:
          - type: vless
            server: edge.example.org
            port: 443
            uuid: 00000000-0000-4000-8000-000000000002
            tls: true
            network: ws
            ws-opts: {path: /test, headers: {Host: example.org}}
          - type: unsupported
        """
        nodes, skipped = profiles.import_nodes(body)
        self.assertEqual(skipped, 1)
        self.assertEqual(nodes[0]["streamSettings"]["wsSettings"], {"host": "example.org", "path": "/test"})

    def test_sing_box_and_native_config_are_normalized(self):
        node = profiles.parse_node(LINK)
        raw = {"outbounds": [{"type": "vless", "server": "edge.example.org", "server_port": 443,
                              "uuid": LINK.split("@")[0][8:], "tls": {"enabled": True}},
                             dict(node, tag="private", sendThrough="127.0.0.1"),
                             {"protocol": "freedom"}], "inbounds": [{"listen": "0.0.0.0"}]}
        nodes, skipped = profiles.import_nodes(json.dumps(raw))
        self.assertEqual(nodes, [node])
        self.assertEqual(skipped, 1)

    def test_vmess_ss_hy2(self):
        vm = {"id": "fixture", "add": "edge.example.org", "port": "443", "tls": "tls", "net": "ws"}
        body = "\n".join(["vmess://" + base64.b64encode(json.dumps(vm).encode()).decode(),
                          "ss://YWVzLTI1Ni1nY206Zml4dHVyZQ@example.org:443",
                          "hy2://fixture@example.org:443"])
        nodes, skipped = profiles.import_nodes(body)
        self.assertEqual(skipped, 0)
        self.assertEqual([n["protocol"] for n in nodes], ["vmess", "shadowsocks", "hysteria"])
        self.assertEqual(nodes[2]["streamSettings"]["hysteriaSettings"]["version"], 2)

    def test_wrappers_and_rejected_documents(self):
        for prefix in ("happ://add/", "hiddify://import/", "clash://install-config?url="):
            self.assertEqual(profiles.unwrap(prefix + "https%3A%2F%2Fexample.org"), "https://example.org")
        for value in ("proxies: &a [*a]", "proxies: !!python/object:unknown {}", "proxies: [",
                      "ss://fixture@server:443?plugin=unknown", "hy2://test@server:443?obfs=unknown"):
            self.assertRaises(profiles.Notice, profiles.import_nodes, value)

    def test_duplicate_server_stays_in_selected_profile(self):
        p = panel.Panel()
        p.config = {"nodes": [], "selected": 0}
        for name in ("A", "B", "C"):
            p.edit("import", {"name": name, "text": LINK})
        p.edit("deleteSource", {"group": 0})
        self.assertEqual(p.config["selected"], 1)
        self.assertEqual(p.config["sources"][p.config["groups"][1]]["name"], "C")

    def test_refresh_is_atomic_and_url_is_private(self):
        p = panel.Panel()
        p.config = {"nodes": [], "selected": 0}
        with patch("profiles.HTTPSConnection") as https:
            response = https.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = LINK.encode()
            p.edit("import", {"name": "A", "text": "https://example.org/private-source"})
            p.edit("import", {"name": "B", "text": LINK.replace("edge", "other")})
            saved = json.dumps(p.config)
            self.assertNotIn("private-source", json.dumps(p.view()))
            response.read.return_value = b"invalid"
            self.assertRaises(profiles.Notice, p.edit, "refreshSource", {"group": 0})
            self.assertEqual(json.dumps(p.config), saved)
            response.read.return_value = LINK.replace("edge", "fresh").encode()
            p.edit("refreshSource", {"group": 0})
            self.assertEqual(p.config["groups"], [1, 0])
            self.assertEqual(kilink.candidates(dict(p.config, selected=0), [0]), [0])
            p.edit("deleteSource", {"group": 0})
            self.assertEqual(p.config["groups"], [0])
            self.assertNotIn("private-source", json.dumps(p.config))


class ServiceOptionsTests(unittest.TestCase):
    def test_capture_is_opt_in(self):
        node = profiles.parse_node(LINK)
        tun = kilink.xray_config(node, 9999, "test")
        self.assertEqual(tun["inbounds"][0]["protocol"], "tun")
        self.assertNotIn("metrics", tun)
        proxy = kilink.xray_config(node, 9999, "test", net={"capture": "proxy", "port": 10809})
        self.assertTrue(all(i["listen"] == "127.0.0.1" for i in proxy["inbounds"]))
        self.assertEqual(proxy["routing"]["rules"][0]["inboundTag"], ["health"])
        self.assertNotIn("listen", proxy["metrics"])
        for net in ({"capture": "all"}, {"port": 22}, {"dns": "127.0.0.1"}, {"mtu": 9001}):
            self.assertRaises(ValueError, kilink.check_network, net)

    def test_dns_redirect_goes_through_node(self):
        cfg = kilink.xray_config(profiles.parse_node(LINK), 1212, "test", net={"dns": "1.1.1.1"})
        dns = next(rule for rule in cfg["routing"]["rules"] if rule.get("port") == "53")
        self.assertEqual(dns["outboundTag"], "resolver")
        self.assertEqual(cfg["outbounds"][1]["protocol"], "dns")
        self.assertEqual(cfg["dns"]["queryStrategy"], "UseIPv4")
        self.assertIn("https://1.1.1.1/dns-query", cfg["dns"]["servers"])
        self.assertTrue(any(r["inboundTag"] == ["secure-dns"] and r["outboundTag"] == "proxy"
                            for r in cfg["routing"]["rules"]))
        self.assertTrue(any(r.get("network") == "udp" and r["port"] == "443" and r["outboundTag"] == "block"
                            for r in cfg["routing"]["rules"]))
        self.assertFalse(cfg["inbounds"][0]["sniffing"]["routeOnly"])
        self.assertEqual(cfg["inbounds"][0]["settings"]["mtu"], 1280)
        old = kilink.xray_config(profiles.parse_node(LINK), 1212, "test", net={"mtu": 1500})
        self.assertEqual(old["inbounds"][0]["settings"]["mtu"], 1360)

    def test_counters_across_core_restart(self):
        with tempfile.TemporaryDirectory() as folder, patch("meter.PROXY", Path(folder, "proxy")), \
                patch("meter.TOTAL", Path(folder, "total")), patch("meter.os.geteuid", return_value=0):
            with meter.account(True):
                meter.add_proxy((5, 6), (0, 0))
                meter.add_proxy((9, 8), (5, 6))
                meter.add_proxy((1, 2), (0, 0))
                self.assertEqual(meter.proxy_counters()[1:], (10, 10))
            self.assertEqual(meter.completed(), [10, 10])
            self.assertFalse(meter.PROXY.exists())

    def test_fixed_commands_and_uid(self):
        with patch("kilink.read_config", return_value={"uid": 1001}), patch("kilink.subprocess.run") as run:
            self.assertRaises(ValueError, kilink.control_request, 1000, {"action": "stop"})
            self.assertRaises(ValueError, kilink.control_request, 1001, {"action": "restart"})
            run.assert_not_called()
            kilink.control_request(1001, {"action": "stop", "unit": "other.service"})
            self.assertEqual(run.call_args.args[0], ["/usr/bin/systemctl", "stop", "kilink.service"])

    def test_system_proxy_respects_other_settings(self):
        values = {"mode": "'none'", "socks.host": "''", "socks.port": "1080"}

        def fake(key, value=None):
            if value is not None:
                values[key] = value
            return values.get(key, "''")

        with tempfile.TemporaryDirectory() as folder, patch("desktop.BACKUP", Path(folder, "config")), \
                patch("desktop.setting", fake):
            desktop.activate(10809)
            self.assertEqual(values["mode"], "'manual'")
            self.assertRaises(ValueError, desktop.activate, 10810)
            desktop.restore()
            self.assertEqual(values, {"mode": "'none'", "socks.host": "''", "socks.port": "1080"})
            desktop.activate(10809)
            values["socks.port"] = "9000"
            desktop.restore()
            self.assertEqual(values, {"mode": "'manual'", "socks.host": "'127.0.0.1'", "socks.port": "9000"})
            values["mode"] = "'auto'"
            self.assertRaises(ValueError, desktop.activate, 10809)

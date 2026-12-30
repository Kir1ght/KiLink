import base64
import gzip
import json
import ssl
import unittest
from unittest.mock import patch
from urllib.parse import quote

import kilink
import panel
import profiles
import routing

FEED = "https://example.org:8443/list"
NODE = "vless://00000000-0000-4000-8000-000000000002@edge.example.org:443?"
REALITY = "security=reality&pbk=" + "A" * 43 + "&sni=example.org&pqv=" + "A" * 2603


class Subscriptions(unittest.TestCase):
    def test_android_titles_and_distinct_same_host_endpoints(self):
        body = "\n".join([NODE + "security=tls#%D0%A2%D0%B5%D1%81%D1%82%20A",
                          NODE + "security=tls&type=ws#%E2%80%AEParis",
                          NODE + "security=tls#Duplicate"])
        p = panel.Panel()
        p.config = {"nodes": [], "selected": 0}
        p.edit("import", {"text": body})
        view = p.view()
        self.assertEqual(view["titles"], ["Тест A", "Paris"])
        self.assertEqual(len(set(view["nodes"])), 2)
        self.assertNotIn("00000000-", json.dumps(view))
        outbound = kilink.xray_config(p.config["nodes"][0], 10555, "test")["outbounds"][0]
        self.assertNotIn("kiTitle", outbound)

    def test_vmess_clash_and_nested_xray_titles(self):
        payload = {"ps": "Kyoto", "add": "edge.example.org", "port": "443",
                   "id": "00000000-0000-4000-8000-000000000002", "tls": "tls"}
        link = "vmess://" + base64.b64encode(json.dumps(payload).encode()).decode()
        self.assertEqual(profiles.parse_node(link)["kiTitle"], "Kyoto")
        node = profiles.parse_node(NODE + "security=tls")
        node["settings"]["vnext"][0]["users"].append(
            {"id": "00000000-0000-4000-8000-000000000003"})
        data = {"data": [{"remarks": "West", "outbounds": [node]}]}
        nodes, skipped = profiles.import_nodes(json.dumps(data))
        self.assertEqual(skipped, 0)
        self.assertEqual([n["kiTitle"] for n in nodes], ["West", "West"])
        yaml = "proxies:\n- {name: Test, type: trojan, server: edge.example.org, port: 443, password: fixture}"
        self.assertEqual(profiles.import_nodes(yaml)[0][0]["kiTitle"], "Test")

    @patch("panel.profile")
    def test_legacy_config_without_groups_and_identical_nodes(self, read):
        node = profiles.parse_node(NODE + "security=tls")
        read.return_value = {"profile": {"nodes": [node, node], "selected": 1}, "revision": "old"}
        p = panel.Panel()
        p.load()
        self.assertEqual(p.view()["groups"], [-1, -1])
        self.assertEqual(p.view()["sources"], [])
        self.assertEqual(p.view()["selected"], 1)
        p.edit("import", {"name": "New", "text": NODE + "security=tls#Name"})
        p.edit("remove", {"index": 0})
        self.assertEqual(p.view()["selected"], 1)
        self.assertEqual(p.view()["groups"], [-1, 0])

    @patch("profiles.HTTPSConnection")
    def test_restore_subscription_and_keep_choice_when_renamed(self, https):
        response = https.return_value.getresponse.return_value
        response.status = 200
        response.getheader.side_effect = lambda name, *args: (
            "download=20; upload=3; total=100; expire=1920000000; secret=x"
            if name == "Subscription-Userinfo" else "")
        body = NODE + "security=tls#A\n" + NODE + "security=tls&type=ws#B"
        response.read.return_value = body.encode()
        p = panel.Panel()
        p.config = {"nodes": [], "selected": 0}
        p.edit("import", {"text": FEED})
        p.edit("select", {"index": 1})
        p.edit("configureSource", {"option": "auto", "group": 0, "value": True})
        response.read.return_value = body.replace("#B", "#New").encode()
        p.edit("refreshSource", {"group": 0})
        self.assertEqual(p.view()["selected"], 1)
        self.assertTrue(p.view()["sources"][0]["rollback"])
        self.assertEqual(p.view()["sources"][0]["usage"]["download"], 20)
        self.assertNotIn("secret", json.dumps(p.view()))
        p.edit("restoreSource", {"group": 0})
        self.assertEqual(p.view()["titles"], ["A", "B"])
        self.assertFalse(p.view()["sources"][0]["auto"])
        self.assertNotIn(FEED, json.dumps(p.view()))

    @patch("panel.latency", return_value=33)
    def test_latency_deduplicates_and_skips_udp_and_disabled(self, ping):
        p = panel.Panel()
        p.config = {"nodes": [], "selected": 0}
        p.edit("import", {"text": NODE + "security=tls\n" + NODE + "security=tls&type=ws"})
        p.edit("import", {"text": "hy2://fixture@edge.example.org:443"})
        with patch("panel.status", return_value={"active": False}):
            p.measure([0, 1, 2])
        ping.assert_called_once_with(("edge.example.org", 443))
        self.assertEqual(p.view()["scores"], [33, 33, None])
        p.edit("configureSource", {"option": "enabled", "group": 1, "value": False})
        self.assertEqual(p.view()["selected"], 0)
        self.assertRaises(profiles.Notice, p.edit, "select", {"index": 2})
        self.assertRaises(ValueError, p.measure, [-1])
        self.assertRaises(ValueError, p.measure, list(range(9)))

    def test_six_variants_in_wrapped_base64(self):
        extra = quote(json.dumps({"xPaddingBytes": "100-1000", "noGRPCHeader": True}))
        links = [
            REALITY + "&type=tcp&encryption=mlkem768x25519plus.native.0rtt." + "A" * 43,
            "type=tcp&security=tls&flow=xtls-rprx-vision",
            "type=ws&security=tls&path=%2Fa&host=&alpn=http%2F1.1",
            REALITY + "&type=xhttp&mode=auto&path=%2Fb&extra=" + extra,
            REALITY + "&type=tcp&encryption=none&flow=xtls-rprx-vision",
            REALITY + "&type=splithttp&path=%2Fc&extra=" + extra,
        ]
        raw = "\r\n".join(NODE + line for line in links)
        body = base64.encodebytes(raw.encode()).decode()
        nodes, skipped = profiles.import_nodes(body)
        self.assertEqual((len(nodes), skipped), (6, 0))
        self.assertNotEqual(nodes[0]["settings"]["vnext"][0]["users"][0]["encryption"], "none")
        for index in (3, 5):
            stream = nodes[index]["streamSettings"]
            self.assertEqual(len(stream["realitySettings"]["mldsa65Verify"]), 2603)
            self.assertTrue(stream["xhttpSettings"]["extra"]["noGRPCHeader"])
        self.assertEqual(profiles.import_nodes(json.dumps({"outbounds": nodes})), (nodes, 0))

    def test_formats_and_wrappers(self):
        for prefix in ("v2raytun://import/", "sing-box://import-remote-profile?url=",
                       "clash://install-config?name=test&url=", "nekobox://import?url="):
            self.assertEqual(profiles.unwrap(prefix + quote(FEED, safe="")), FEED)
        for body in (quote(NODE + "security=tls", safe=""), "\ufeff" + NODE + "security=tls",
                     json.dumps({"links": [NODE + "security=tls"]}),
                     "- name: test\n  type: trojan\n  server: edge.example.org\n  port: 443\n  password: test"):
            self.assertEqual(len(profiles.import_nodes(body)[0]), 1)

    @patch("profiles.HTTPSConnection")
    def test_feed_format_persists_on_refresh(self, https):
        response = https.return_value.getresponse.return_value
        response.status = 200
        response.getheader.return_value = "gzip"
        response.read.return_value = gzip.compress((NODE + "security=tls").encode())
        p = panel.Panel()
        p.config = {"nodes": [], "selected": 0}
        p.edit("import", {"text": FEED, "format": "clash"})
        p.edit("refreshSource", {"group": 0})
        https.assert_called_with("example.org", 8443, timeout=12)
        for request in https.return_value.request.call_args_list:
            self.assertIn("Clash", request.kwargs["headers"]["User-Agent"])
        self.assertNotIn(FEED, json.dumps(p.view()))
        response.read.return_value = gzip.compress(b"x" * (profiles.LIMIT + 1))
        self.assertRaises(profiles.Notice, p.edit, "refreshSource", {"group": 0})
        self.assertEqual(len(p.config["nodes"]), 1)

    @patch("profiles.HTTPSConnection")
    def test_redirects_stay_on_origin(self, https):
        response = https.return_value.getresponse.return_value
        response.status = 302
        for location in ("http://example.org:8443/other", "//example.org/home",
                         "https://other.example.org:8443/list", "//user@example.org:8443/home", "/loop"):
            response.getheader.return_value = location
            self.assertRaises(profiles.Notice, profiles.import_nodes, FEED)
        response.getheader.return_value = "/next"
        response.status = 307
        final = unittest.mock.Mock(status=200)
        final.read.return_value = (NODE + "security=tls").encode()
        https.return_value.getresponse.side_effect = [response, final]
        self.assertEqual(len(profiles.import_nodes(FEED)[0]), 1)
        self.assertEqual(https.return_value.request.call_args.args[1], "/next")

    @patch("profiles.HTTPSConnection")
    def test_errors_do_not_echo_secret_urls(self, https):
        https.return_value.request.side_effect = ssl.SSLCertVerificationError(FEED)
        with self.assertRaises(profiles.Notice) as caught:
            profiles.import_nodes(FEED)
        self.assertNotIn(FEED, str(caught.exception))
        self.assertIn("сертификат", str(caught.exception))


class SelectiveRules(unittest.TestCase):
    def test_default_and_selective_fallback(self):
        cfg = {"mode": "normal", "fallback": "direct", "proxy": "private.example.org"}
        policy = routing.policy(cfg)
        self.assertTrue(json.loads(routing.vk_policy(policy))["global"])
        proxy, = routing.xray_rules(policy)
        self.assertEqual(proxy["outboundTag"], "proxy")
        self.assertTrue(routing.policy(dict(cfg, mode="simple"))["global"])
        self.assertEqual([], routing.xray_rules(routing.policy(dict(cfg, proxy=""))))
        self.assertRaises(routing.InvalidRules, routing.policy, dict(cfg, fallback="unknown"))

    def test_tun_and_proxy_share_user_rules_only(self):
        cfg = kilink.xray_config({"protocol": "vless"}, 12568, "fixture",
                                 routing.xray_rules(routing.policy({"mode": "normal", "block": "test.example.org"})),
                                 {"capture": "both", "dns": "1.1.1.1"})
        self.assertEqual([x["protocol"] for x in cfg["inbounds"]], ["tun", "socks", "mixed"])
        self.assertEqual(cfg["inbounds"][2]["listen"], "127.0.0.1")
        for rule in cfg["routing"]["rules"]:
            self.assertEqual(rule["inboundTag"], ["secure-dns"] if rule["inboundTag"] == ["secure-dns"]
                             else ["desktop", "local"])

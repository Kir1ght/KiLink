import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import kilink
import meter
import profiles
import routing

ASSETS = Path(__file__).resolve().parents[1] / "mobile/app/src/main/assets/geosite"


class RoutingTests(unittest.TestCase):
    def test_dns_respects_block_but_precedes_manual_direct(self):
        routes = routing.xray_rules(routing.policy({
            "mode": "normal", "block": "192.0.2.1", "direct": "192.0.2.0/24", "ru": True
        }))
        for net in ({}, {"dns": "1.1.1.1"}):
            rules = kilink.xray_config({"protocol": "vless"}, 18080, "fixture", routes, net)["routing"]["rules"]
            self.assertEqual(rules[0]["ip"], ["192.0.2.1/32"])
            self.assertEqual(rules[0]["outboundTag"], "block")
            dns = next(i for i, rule in enumerate(rules) if rule.get("port") == "53")
            self.assertEqual(rules[dns]["outboundTag"], "resolver")
            self.assertTrue(all(rule["outboundTag"] == "block" for rule in rules[:dns]))
            self.assertTrue(any("192.0.2.0/24" in r.get("ip", []) for r in rules[dns+1:]))

    def test_ru_bundle_is_isolated_and_routed_in_order(self):
        extra = {"format": "kilink-ru-1", "ip": True, "lan": True, "proxy": "private.ru\n2.56.24.2",
                 "direct": "пример.рф\nextra.example\n2001:db8::/32"}
        settings = {"mode": "simple", "simpleRu": True, "ruRules": extra, "direct": "ordinary.example"}
        rules = routing.policy(settings)
        vk = json.loads(routing.vk_policy(rules))
        self.assertIn("geoip:ru", vk["direct"])
        self.assertNotIn("ip:2001:db8::/32", vk["direct"])
        self.assertTrue(vk["lan"] and vk["global"])
        self.assertTrue(vk["proxy_dns"])
        with patch.object(routing, "ASSETS", ASSETS):
            rows = routing.xray_rules(rules)
        self.assertEqual([r["outboundTag"] for r in rows], ["proxy", "proxy", "direct", "direct", "proxy", "direct", "direct"])
        self.assertIn("2.56.24.2/32", rows[1]["ip"])
        self.assertIn("domain:xn--e1afmkfd.xn--p1ai", rows[2]["domain"])
        self.assertNotIn("domain:ordinary.example", rows[2]["domain"])
        self.assertEqual(rows[4]["domain"], routing.FORCE_VPN)
        self.assertIn("geoip:ru", rows[-1]["ip"])
        self.assertEqual(routing.policy(dict(settings, mode="normal"))["direct"], ["domain:ordinary.example"])
        self.assertEqual(routing.policy(dict(settings, simpleRu=False))["direct"], [])
        self.assertNotIn("geoip:ru", routing.policy(dict(settings, ruRules=dict(extra, ip=False)))["direct"])

    def test_inactive_ru_draft_cannot_change_normal_policy(self):
        extra = {"format": "kilink-ru-1", "ip": True, "lan": True, "proxy": "bad url", "direct": ""}
        settings = {"mode": "normal", "simpleRu": True, "ruRules": extra, "proxy": "only.example"}
        self.assertEqual(routing.policy(settings), routing.policy({"mode": "normal", "proxy": "only.example"}))
        with self.assertRaises(routing.InvalidRules):
            routing.policy(dict(settings, mode="simple"))

    def test_invalid_ru_documents(self):
        data = {"format": "kilink-ru-1", "ip": False, "lan": False, "proxy": "", "direct": ""}
        for invalid in (None, {}, dict(data, ip=1), dict(data, format="foreign"),
                        dict(data, direct="192.0.2.1/24"), dict(data, block=1), dict(data, proxy="x.ru\n"*4500)):
            with self.assertRaises(routing.InvalidRules):
                routing.portable_rules(invalid)
        self.assertNotIn("extra", routing.portable_rules(dict(data, extra=4)))
        self.assertEqual(["domain:example.ru"], routing.entries(" EXAMPLE.ru \nexample.ru", "direct"))

    def test_existing_profile_has_no_bypass(self):
        config = json.loads(Path(kilink.__file__).with_name("config.example.json").read_text())
        kilink.check_config(config)
        default = routing.policy({})
        self.assertTrue(default["global"])
        self.assertEqual(routing.xray_rules(default), [])
        self.assertFalse(default["lan"])

    def test_simple_preserves_custom_lists_but_does_not_use_them(self):
        settings = {"mode": "simple", "ru": True, "direct": "other.example"}
        rules = routing.policy(settings)
        self.assertEqual(rules["direct"], ["geosite:category-ru"])
        with patch.object(routing, "ASSETS", ASSETS):
            self.assertEqual(routing.xray_rules(rules)[1]["domain"], ["geosite:category-ru"])
            domains = (ASSETS / "category-ru.txt").read_text().splitlines()
        for value in ("ru", "su", "xn--p1ai", "vk.com", "yandex.com"):
            self.assertIn("domain:" + value, domains)
        self.assertIn("domain:other.example", routing.policy(dict(settings, mode="normal"))["direct"])

    def test_names_and_networks(self):
        settings = {"mode": "normal", "direct": "*.Пример.РФ.\nПРИМЕР.рф\n192.0.2.1\n2001:db8::/32"}
        rules = routing.policy(settings)
        self.assertEqual(rules["direct"], ["domain:xn--e1afmkfd.xn--p1ai", "ip:192.0.2.1/32", "ip:2001:db8::/32"])
        self.assertEqual(json.loads(routing.vk_policy(rules))["direct"], rules["direct"][:2])
        self.assertEqual(routing.xray_rules(rules)[1]["ip"], ["192.0.2.1/32", "2001:db8::/32"])

    def test_priority_and_health_probe_isolation(self):
        settings = {"mode": "normal", "lan": True, "ru": True, "ads": True,
                    "block": "blocked.example.ru", "proxy": "example.ru\n192.168.0.1"}
        with patch.object(routing, "ASSETS", ASSETS):
            routes = routing.xray_rules(routing.policy(settings))
        config = kilink.xray_config({"protocol": "vless"}, 18080, "fixture", routes)
        self.assertEqual(config["outbounds"][0]["tag"], "proxy")
        self.assertEqual([r["outboundTag"] for r in routes], ["block", "proxy", "proxy", "proxy", "block", "direct", "direct"])
        self.assertIn("10.0.0.0/8", routes[-1]["ip"])
        tun, probe = config["inbounds"]
        self.assertTrue(tun["sniffing"]["routeOnly"])
        self.assertNotIn("tag", probe)
        for rule in routes:
            self.assertEqual(rule["inboundTag"], [tun["tag"]])
            self.assertNotEqual("ip" in rule, "domain" in rule)

    def test_manual_rules_precede_both_ad_and_ru_sets(self):
        manual = {"mode": "normal", "ads": True, "ru": True, "block": "deny.ru",
                  "proxy": "adfox.ru\ndeny.ru", "direct": "a.mts.ru\nadfox.ru\n192.0.2.1"}
        simple = {"mode": "simple", "simpleRu": True, "ads": True,
                  "ruRules": {"format": "kilink-ru-1", "lan": True, "ip": True,
                              "proxy": manual["proxy"], "direct": manual["direct"]}}
        for config in (manual, simple):
            with patch.object(routing, "ASSETS", ASSETS):
                rows = routing.xray_rules(routing.policy(config))
            def expand(entries):
                for entry in entries:
                    if entry.startswith("geosite:category-"):
                        yield from (ASSETS / (entry.split(":")[1] + ".txt")).read_text().splitlines()
                    elif entry.startswith("geosite:"):
                        yield from (ASSETS / "force-vpn-domains.txt").read_text().splitlines()
                    else:
                        yield entry

            def resolve(name, rules=rows):
                return next(r["outboundTag"] for r in rules if any(
                    ("." + name).endswith("." + v.removeprefix("domain:")) for v in expand(r.get("domain", []))))
            self.assertEqual(resolve("deny.ru"), "block" if config is manual else "proxy")
            self.assertEqual(resolve("adfox.ru"), "proxy")
            self.assertEqual(resolve("a.mts.ru"), "direct")
            self.assertEqual(resolve("mc.yandex.ru"), "block")
            self.assertEqual(resolve("example.ru"), "direct")
            for name in ("google.ru", "www.google.ru", "maps.google.ru", "youtube.ru", "instagram.ru",
                         "openai.ru", "rutracker.ru", "youtube.su", "google.xn--p1ai"):
                self.assertEqual(resolve(name), "proxy")
            for name in ("gosuslugi.ru", "ozon.ru", "ya.ru"):
                self.assertEqual(resolve(name), "direct")
            override = routing.xray_rules(routing.policy(dict(manual, direct="google.ru")))
            self.assertEqual(resolve("maps.google.ru", override), "direct")

    def test_invalid_or_overbroad_input_is_not_silently_fixed(self):
        for item in ("https://vk.com", "192.0.2.2/24", "256.0.0.1", "test.*", "a..ru",
                     "my host.ru", "geosite:private", "fe80::1%lo", "a/b", "*.ru"):
            with self.subTest(item=item), self.assertRaisesRegex(routing.InvalidRules, "строка 2"):
                routing.policy({"mode": "normal", "direct": "first.example\n" + item})
        for invalid in (None, {"ru": 1}, {"mode": "unknown"}, {"unknown": True},
                        {"mode": "normal", "block": "\n".join(f"{i}.example" for i in range(1025))}):
            self.assertRaises(routing.InvalidRules, routing.policy, invalid)


class StatsTests(unittest.TestCase):
    def test_interface_reset_and_graceful_stop(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(meter, "DEVICE", Path(folder)), \
                patch.object(meter, "TOTAL", Path(folder) / "bytes"), patch("meter.os.geteuid", return_value=0):
            self.assertEqual(meter.sample(True)["index"], 0)
            (meter.DEVICE / "ifindex").write_text("12")
            counters = meter.DEVICE / "statistics"
            counters.mkdir()
            (counters / "rx_bytes").write_text("1024")
            (counters / "tx_bytes").write_text("11")
            meter.TOTAL.write_text("[3,4]")
            with self.assertRaises(InterruptedError), meter.account():
                active = meter.sample(True)
                self.assertEqual((active["down"], active["up"], active["total"]), (1024, 11, 1042))
                raise InterruptedError
            self.assertEqual(meter.sample(False)["total"], 1042)
            self.assertEqual(meter.sample(False)["up"], 0)
            self.assertEqual(meter.completed(), [1027, 15])
            meter.TOTAL.write_text("invalid")
            self.assertEqual(meter.completed(), [0, 0])

    def test_desktop_uses_sudo_askpass_without_a_terminal(self):
        with (
            patch.dict(os.environ, {"DISPLAY": ":1"}, clear=True),
            patch("profiles.os.path.exists", return_value=False),
            patch("profiles.control", side_effect=AssertionError("real control socket")),
            patch("profiles.subprocess.run") as run,
        ):
            run.return_value.returncode = 0
            profiles.privileged(["/test/kilink", "--dry-test"])
            self.assertEqual(run.call_args.args[0], ["/usr/bin/sudo", "-A", "--", "/test/kilink", "--dry-test"])
            self.assertEqual(run.call_args.kwargs["env"]["SUDO_ASKPASS"], "/usr/lib/kilink/askpass")
            self.assertEqual(run.call_args.kwargs["input"], b"")

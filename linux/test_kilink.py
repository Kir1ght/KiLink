import contextlib
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import kilink


class ServiceTests(unittest.TestCase):
    def setUp(self):
        self.config = json.loads(Path(__file__).with_name("config.example.json").read_text())

    def test_validate_modes(self):
        for mode in ("vk", "direct", "auto"):
            self.config["mode"] = mode
            self.assertEqual(kilink.check_config(self.config)["mode"], mode)
        for uid in (0, 999, 65534, "1000"):
            self.config["uid"] = uid
            self.assertRaises(ValueError, kilink.check_config, self.config)

    def test_no_direct_fallback(self):
        self.config["nodes"][0]["protocol"] = "freedom"
        self.assertRaises(ValueError, kilink.check_config, self.config)

    def test_automatic_selection_and_manual_stop(self):
        first = self.config["nodes"][0]
        second = dict(first, tag="second")
        self.config["nodes"].append(second)
        for mode, expected in (("auto", [first, second]), ("direct", [first, first])):
            self.config["mode"] = mode
            with (
                patch("kilink.pwd.getpwnam") as user,
                patch("kilink.os.access", return_value=True),
                patch("kilink.tunnel") as tun,
                patch("kilink.run_xray", side_effect=[None, SystemExit]) as start,
                patch("kilink.time.sleep"),
            ):
                user.return_value.pw_uid = 943
                self.assertRaises(SystemExit, kilink.serve, self.config)
                self.assertEqual([x.args[0] for x in start.call_args_list], expected)
                tun.return_value.__exit__.assert_called_once()

    def test_only_selected_uid(self):
        for family in ("-4", "-6"):
            for rule in kilink.rules(1234, family):
                self.assertIn("1234-1234", rule)
                self.assertEqual(rule[0], family)

    def test_partial_setup_rolls_back_only_owned_rules(self):
        with patch("kilink.ip", side_effect=[b"", OSError(), b""]) as ip:
            with self.assertRaises(OSError), contextlib.ExitStack() as stack:
                for rule in kilink.rules(1000, "-4"):
                    kilink.add_rule(stack, rule)
            self.assertEqual(ip.call_count, 3)
            ip.assert_called_with("-4", "rule", "del", "priority", "12491", "uidrange",
                                  "1000-1000", "unreachable", check=False)

    def test_missing_core_does_not_change_routes(self):
        with patch("kilink.pwd.getpwnam") as user, patch("kilink.os.access", return_value=False), \
                patch("kilink.tunnel") as tun:
            user.return_value.pw_uid = 943
            self.assertRaises(SystemExit, kilink.serve, self.config)
            tun.assert_not_called()

    def test_vk_interface(self):
        prefix = b'__CSQTT_EVENT__|CONFIG|{"config":"TUNCONF:'
        self.assertEqual(kilink.vk_address(prefix + b'10.66.67.2:1.1.1.1"}'), "10.66.67.2")
        self.assertIsNone(kilink.vk_address(b'__CSQTT_EVENT__|STATS|{}'))
        self.assertRaises(ValueError, kilink.vk_address, prefix + b'127.0.0.1"}')

    def test_probe_is_private(self):
        probe = kilink.xray_config(self.config["nodes"][0], 12000, "fixture")["inbounds"][1]
        self.assertEqual(probe["listen"], "127.0.0.1")
        self.assertEqual(probe["settings"]["auth"], "password")


if __name__ == "__main__":
    unittest.main()

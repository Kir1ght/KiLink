import contextlib
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import kilink


class ServiceTests(unittest.TestCase):
    def setUp(self):
        self.config = json.loads(Path(__file__).with_name("config.example.json").read_text())

    def test_help_before_config_or_privilege_check(self):
        with patch.dict("os.environ", {}, clear=True), patch("kilink.read_config") as read, \
                patch("kilink.os.geteuid") as uid, \
                patch("kilink.serve") as serve, patch("builtins.print") as output:
            for args in ([], ["-h"], ["--help"]):
                kilink.main(args)
                self.assertIn("sudo kilink --init", output.call_args.args[0])
            self.assertRaises(SystemExit, kilink.main, ["--unknown"])
            uid.assert_not_called()
            read.assert_not_called()
            serve.assert_not_called()

    def test_graphical_session_launches_gui_without_config(self):
        with patch.dict("os.environ", {"DISPLAY": ":1"}), patch("kilink.os.geteuid", return_value=1000), \
                patch("kilink.os.execv", side_effect=SystemExit) as execute, patch("kilink.read_config") as read:
            self.assertRaises(SystemExit, kilink.main, [])
            execute.assert_called_once_with("/usr/bin/python", ["python", "-I", "/usr/lib/kilink/panel.py"])
            read.assert_not_called()

    def test_terminal_controls_are_explicit(self):
        with patch("kilink.os.geteuid", return_value=1000), \
                patch("kilink.os.execv", side_effect=SystemExit) as execute:
            for command in ("start", "stop", "status"):
                self.assertRaises(SystemExit, kilink.main, [command])
                argv = execute.call_args.args[1]
                expected = ["/usr/bin/kilink", "--start"] if command == "start" else [command, "kilink.service"]
                self.assertEqual(argv[-2:], expected)
                self.assertEqual(argv[0] == "/usr/bin/sudo", command != "status")

    def test_missing_profile_and_invalid_json(self):
        with patch("kilink.os.geteuid", return_value=0), patch("kilink.read_config") as read:
            read.side_effect = FileNotFoundError()
            self.assertRaisesRegex(SystemExit, "--init", kilink.main, ["--check"])
            read.side_effect = json.JSONDecodeError("secret", "secret", 0)
            self.assertRaisesRegex(SystemExit, "строка 1, столбец 1", kilink.main, ["--check"])

    def test_example_does_not_take_over_routes(self):
        with patch("kilink.os.geteuid", return_value=0), \
                patch("kilink.read_config", return_value=self.config), patch("kilink.serve") as serve:
            for mode in ("auto", "direct", "vk"):
                self.config["mode"] = mode
                with self.assertRaises(SystemExit) as error, patch("builtins.print"):
                    kilink.main(["--serve"])
                self.assertEqual(error.exception.code, 78)
            serve.assert_not_called()

    def test_check_does_not_start_vpn(self):
        self.config["vk"].update(peer="192.0.2.15:8080", hashes="fixture", password="fixture")
        self.config["mode"] = "vk"
        with patch("kilink.os.geteuid", return_value=0), \
                patch("kilink.read_config", return_value=self.config), patch("kilink.serve") as serve, \
                patch("builtins.print"):
            kilink.main(["--check"])
            serve.assert_not_called()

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
                patch("kilink.child"),
                patch("kilink.ip"),
                patch("kilink.fastest", side_effect=lambda nodes, pool, account: (pool[0], None, None)),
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

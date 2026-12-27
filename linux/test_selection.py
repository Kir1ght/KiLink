import contextlib
import subprocess
import unittest
from unittest.mock import MagicMock, patch

import kilink
import panel
import speed
from profiles import Notice


class SelectionTests(unittest.TestCase):
    def test_limit_within_selected_profile(self):
        config = {"nodes": [{}] * 40, "groups": [0, 1] * 20, "selected": 39}
        pool = kilink.candidates(config, [1, 3])
        self.assertEqual(39, pool[0])
        self.assertEqual(12, len(set(pool)))
        self.assertTrue(set(pool) <= set(range(5, 40, 2)))

    def test_rotate_after_exhaustion(self):
        cfg = {"nodes": [{}] * 3, "groups": [1, 0, 1], "selected": 0}
        failed = [2, 0]
        self.assertEqual([2], kilink.candidates(cfg, failed))
        self.assertFalse(failed)
        self.assertEqual([0], kilink.candidates(cfg, [2]))

    def test_no_probes_for_single_candidate(self):
        with patch("kilink.child") as spawn:
            self.assertEqual((1, None), kilink.fastest([{}, {}], [1], None))
            spawn.assert_not_called()

    def test_probe_routes_use_one_distinct_exit_per_port(self):
        nodes = [{"protocol": p, "kiTitle": "unused"} for p in ("trojan", "vless", "vmess")]
        cfg = kilink.comparison_config(nodes, {2: 20102, 0: 20100}, "fixture")
        exits = {out["tag"]: out for out in cfg["outbounds"]}
        routes = {r["inboundTag"][0]: r["outboundTag"] for r in cfg["routing"]["rules"]}
        self.assertEqual(len(routes), 2)
        for inbound in cfg["inbounds"]:
            self.assertEqual("127.0.0.1", inbound["listen"])
            self.assertEqual("password", inbound["settings"]["auth"])
            outbound = exits[routes[inbound["tag"]]]
            self.assertNotIn("kiTitle", outbound)
            self.assertEqual(nodes[inbound["port"] - 20100]["protocol"], outbound["protocol"])

    def test_no_successful_probes_falls_back_to_first_candidate(self):
        proc = MagicMock()
        proc.poll.return_value = None
        with (
            patch("kilink.child", return_value=contextlib.nullcontext(proc)),
            patch("kilink.socket.create_connection"),
            patch("kilink.verify", side_effect=TimeoutError) as probe,
        ):
            self.assertEqual((1, None), kilink.fastest([{}, {}], [1, 0], None))
            self.assertEqual(2, probe.call_count)

    def test_choose_once_until_connection_ends_and_skip_failed_winner(self):
        config = {"mode": "auto", "uid": 1000, "nodes": [{"id": n} for n in range(3)]}
        with (
            patch("kilink.pwd.getpwnam") as account,
            patch("kilink.os.access", return_value=True),
            patch("kilink.meter.account"),
            patch("kilink.report") as report,
            patch("kilink.tunnel") as tun,
            patch("kilink.fastest", side_effect=[(2, 30), (1, 52)]) as compare,
            patch("kilink.run_xray", side_effect=[None, SystemExit]) as start,
            patch("kilink.time.sleep"),
            patch("builtins.print"),
        ):
            account.return_value.pw_uid = 943
            with self.assertRaises(SystemExit):
                kilink.serve(config)
            self.assertEqual([[0, 1, 2], [0, 1]], [c.args[1] for c in compare.call_args_list])
            self.assertEqual([2, 1], [c.args[0]["id"] for c in start.call_args_list])
            report.assert_any_call("starting", 2, 30)
            report.assert_any_call("starting", 1, 52)
            tun.assert_called_once()

    def test_status_compatible_with_older_service(self):
        with patch("panel.Path.read_text", side_effect=["online", "online 2 34", "", "retry"]):
            self.assertIsNone(panel.session()["node"])
            self.assertEqual(panel.session(), {"phase": "online", "node": 2, "latency": 34})
            self.assertEqual("starting", panel.session()["phase"])
            self.assertIsNone(panel.session()["latency"])


class SpeedTests(unittest.TestCase):
    def test_no_download_while_active(self):
        ui = panel.Panel()
        ui.config = {"nodes": [{}], "groups": [-1]}
        with patch("panel.status", return_value={"active": True}), patch("panel.speed.benchmark") as bench:
            with self.assertRaises(Notice):
                ui.edit("speed", {"index": 0})
            bench.assert_not_called()

    def test_download_is_capped_and_uses_only_local_socks(self):
        with patch("speed.subprocess.run") as run:
            run.return_value.stdout = b"200 5000000 1.0 3.0"
            self.assertEqual(20, speed.download(10101, "fixture"))
            args = run.call_args.args[0]
            self.assertIn("socks5h://127.0.0.1:10101", args)
            self.assertNotIn("fixture", " ".join(args))
            self.assertIn("--disable", args)
            self.assertNotIn("--location", args)
            self.assertEqual(str(speed.SIZE), args[args.index("--max-filesize") + 1])
            for result in (b"302 5000000 1 4", b"200 45 1 4", b"200 5000000 1 1"):
                run.return_value.stdout = result
                self.assertRaises(ValueError, speed.download, 10101, "fixture")

    def test_timeout_cleans_up_ephemeral_process(self):
        with (
            patch("speed.subprocess.Popen") as popen,
            patch("speed.socket.create_connection"),
            patch("speed.download", side_effect=subprocess.TimeoutExpired("curl", 17)),
        ):
            proc = popen.return_value.__enter__.return_value
            proc.poll.return_value = None
            self.assertRaises(Notice, speed.benchmark, {"protocol": "vless", "settings": {}})
            proc.kill.assert_called_once()
            self.assertEqual({}, popen.call_args.kwargs["env"])

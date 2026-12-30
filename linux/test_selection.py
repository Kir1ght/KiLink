import contextlib
import ipaddress
import json
import os
import socket
import subprocess
import sys
import unittest
from unittest.mock import MagicMock, patch

import kilink
import netdelay
import panel
import speed
from profiles import Notice


class SelectionTests(unittest.TestCase):
    def test_measurement_peer_and_batch_over_private_socket(self):
        # Never connect to the system worker, even if a test is run outside the sandbox.
        name = f"kilink-test-{os.getpid()}-{os.urandom(8).hex()}"
        code = """
import netdelay, os, socket, sys
netdelay.SOCKET = chr(0) + sys.argv[1]
netdelay.latency = lambda address: address[1] - 400
original = socket.socket.listen
def ready(sock, *args):
    original(sock, *args)
    print("ready", flush=True)
socket.socket.listen = ready
netdelay.serve(os.getuid())
"""
        with patch("netdelay.SOCKET", "\0" + name), subprocess.Popen(
            [sys.executable, "-B", "-c", code, name], stdout=subprocess.PIPE,
            cwd=os.path.dirname(netdelay.__file__),
        ) as worker:
            try:
                self.assertEqual(worker.stdout.readline(), b"ready\n")
                targets = [("one.invalid", 443), ("two.invalid", 444)]
                with self.assertRaises(OSError):
                    netdelay.remote(targets, os.getuid() + 1)
                self.assertEqual([43, 44], netdelay.remote(targets, os.getuid()))
            finally:
                worker.terminate()

    def test_worker_sees_only_unique_endpoints_and_recovers_partial_output(self):
        account = object()
        server = {"address": "Edge.example.org", "port": 443, "password": "unshared"}
        nodes = [
            {"protocol": "trojan", "settings": {"servers": [server]}},
            {"protocol": "vless", "settings": {"vnext": [dict(server, address="edge.example.org")]}},
            {"protocol": "hysteria", "settings": server},
            {"protocol": "vmess", "settings": dict(server, port=444)},
        ]
        proc = MagicMock()
        proc.communicate.side_effect = subprocess.TimeoutExpired(
            "worker", 1.3, output=b"0 19\n-1 2\n4 3\n1 -1\n1 2")
        with patch("kilink.child", return_value=contextlib.nullcontext(proc)) as spawn:
            self.assertEqual({0: 19, 1: 19}, kilink.direct_scores(nodes, [0, 1, 2, 3], account))
        self.assertIs(account, spawn.call_args.args[2])
        self.assertEqual([["edge.example.org", 443], ["edge.example.org", 444]],
                         json.loads(proc.communicate.call_args.args[0]))

    def test_udp_has_no_fabricated_tcp_result(self):
        with patch("kilink.child") as spawn:
            self.assertEqual({}, kilink.direct_scores([{"protocol": "hysteria"}], [0], None))
            spawn.assert_not_called()

    def test_no_private_targets_or_payload_and_dns_not_timed(self):
        addresses = [ipaddress.ip_address(ip) for ip in ("127.0.0.1", "10.0.0.3", "1.1.1.1", "8.8.8.8")]
        with (
            patch("netdelay.uplink", return_value=b"wlan0\0"),
            patch("netdelay.addresses", return_value=addresses),
            patch("netdelay.socket.socket") as make_socket,
            patch("netdelay.time.monotonic", side_effect=[2, 3, 3.023]),
        ):
            sock = make_socket.return_value.__enter__.return_value
            sock.connect.side_effect = [OSError, None]
            self.assertEqual(23, netdelay.latency(("edge.example.org", 443)))
            self.assertEqual(sock.setsockopt.call_count, 2)
            sock.setsockopt.assert_called_with(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"wlan0\0")
            self.assertEqual([("1.1.1.1", 443), ("8.8.8.8", 443)], [c.args[0] for c in sock.connect.call_args_list])
            sock.send.assert_not_called()
            sock.sendall.assert_not_called()

    def test_nearest_endpoint_gets_normal_health_check_if_comparison_unavailable(self):
        with (
            patch("kilink.direct_scores", return_value={0: 30, 1: 10}),
            patch("kilink.compare_https", side_effect=OSError),
        ):
            self.assertEqual((1, None, 10), kilink.fastest([{}, {}], [0, 1], None))

    def test_nearer_node_must_pass_https(self):
        proc = MagicMock()
        proc.poll.return_value = None
        ports = {}

        def verify(port, *args, **kwargs):
            if port == ports[0]:
                raise TimeoutError

        with (
            patch("kilink.direct_scores", return_value={0: 8, 1: 30}),
            patch("kilink.comparison_config", side_effect=lambda nodes, mapping, password: ports.update(mapping)),
            patch("kilink.child", return_value=contextlib.nullcontext(proc)),
            patch("kilink.socket.create_connection"),
            patch("kilink.verify", side_effect=verify),
        ):
            index, https, tcp = kilink.fastest([{}, {}], [0, 1], None)
            self.assertEqual((1, 30), (index, tcp))
            self.assertGreater(https, 0)

    def test_missing_physical_uplink_never_falls_back_to_default_route(self):
        with patch("netdelay.uplink", side_effect=OSError), patch("netdelay.socket.socket") as sock:
            self.assertEqual(netdelay.latency(("1.1.1.1",443)), -1)
            sock.assert_not_called()

    def test_manual_measurement_uses_worker_and_leaves_session_alone(self):
        ui = panel.Panel()
        ui.config = {"groups": [-1], "nodes": [{"protocol": "trojan", "settings": {"address": "edge.example.org", "port": 443}}]}
        with (
            patch("panel.status", return_value={"active": True, "phase": "online"}),
            patch("panel.pwd.getpwnam") as account,
            patch("panel.remote", return_value=[21]) as worker,
            patch("panel.latency") as local,
            patch("panel.privileged") as control,
        ):
            account.return_value.pw_uid = 943
            ui.edit("measure", {"indices": [0]})
            worker.assert_called_once_with([("edge.example.org",443)],943)
            self.assertEqual(ui.scores[("edge.example.org",443)],21)
            worker.side_effect = OSError
            self.assertRaises(Notice, ui.edit, "measure", {"indices": [0]})
            local.assert_not_called()
            control.assert_not_called()

    def test_status_distinguishes_direct_and_https(self):
        with patch("panel.Path.read_text", side_effect=["online 3 82 12", "starting 3 0 12"]):
            self.assertEqual(panel.session(), {"phase": "online", "node": 3, "latency": 82, "tcp": 12})
            self.assertEqual(panel.session(), {"phase": "starting", "node": 3, "latency": None, "tcp": 12})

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
            self.assertEqual((1, None, None), kilink.fastest([{}, {}], [1], None))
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
            self.assertEqual((1, None, None), kilink.fastest([{}, {}], [1, 0], None))
            self.assertEqual(2, probe.call_count)

    def test_choose_once_until_connection_ends_and_skip_failed_winner(self):
        config = {"mode": "auto", "uid": 1000, "nodes": [{"id": n} for n in range(3)]}
        with (
            patch("kilink.pwd.getpwnam") as account,
            patch("kilink.os.access", return_value=True),
            patch("kilink.meter.account"),
            patch("kilink.report") as report,
            patch("kilink.tunnel") as tun,
            patch("kilink.child"),
            patch("kilink.ip"),
            patch("kilink.fastest", side_effect=[(2, 30, 12), (1, 52, 23)]) as compare,
            patch("kilink.run_xray", side_effect=[None, SystemExit]) as start,
            patch("kilink.time.sleep"),
            patch("builtins.print"),
        ):
            account.return_value.pw_uid = 943
            with self.assertRaises(SystemExit):
                kilink.serve(config)
            self.assertEqual([[0, 1, 2], [0, 1]], [c.args[1] for c in compare.call_args_list])
            self.assertEqual([2, 1], [c.args[0]["id"] for c in start.call_args_list])
            report.assert_any_call("starting", 2, 30, 12)
            report.assert_any_call("starting", 1, 52, 23)
            tun.assert_called_once()

    def test_status_compatible_with_older_service(self):
        with patch("panel.Path.read_text", side_effect=["online", "online 2 34", "", "retry"]):
            self.assertIsNone(panel.session()["node"])
            self.assertEqual(panel.session(), {"phase": "online", "node": 2, "latency": 34, "tcp": None})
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

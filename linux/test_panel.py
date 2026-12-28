import base64
import json
import os
import socket
import threading
import unittest
from http.client import HTTPConnection
from pathlib import Path
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

import kilink
import panel
from participant import Login, Notice, participant

LINK = "csqtt://connect?v=2&host=edge.example.org&peer=443&password=fixture"


class ParticipantTests(unittest.TestCase):
    def test_android_encrypted_fixture(self):
        link = ("csqtt://GNANVH0fhD6MisDFiWP_P0Bm_FHr-frawgfwur3Zx4ipjJx8gk-M6ZZbnDr_"
                "2clwPmzO-QS8AkiHLaMXyYO1RHyPeehXPqTc6jJi_iw72fRQJ9AR918ne5XsBRg")
        self.assertEqual(participant(link)["peer"], "1.2.3.4:46000")
        self.assertRaises(Notice, participant, link[:-4] + "AAAA")

    def test_legacy_and_ipv6(self):
        vk = participant("csqtt://fixture%2Btest@[2001:db8::1]:8000")
        self.assertEqual(vk["password"], "fixture+test")
        self.assertEqual(vk["peer"], "[2001:db8::1]:8000")
        self.assertFalse(vk["hashes"] or vk["token"])

    def test_hashes_and_encoded_plus(self):
        vk = participant(LINK + "&hashes=https://vk.ru/call/join/abcdefghijklmnop+1234567890%2B123456&power=16")
        self.assertEqual(vk["hashes"], "abcdefghijklmnop,1234567890+123456")
        argv, env, bootstrap = kilink.vk_command(vk, "test")
        self.assertIsNone(bootstrap)
        self.assertNotIn("fixture", argv)
        self.assertIn("16", argv)
        self.assertEqual(env["KILINK_VK"], vk["hashes"])

    def test_invalid_links(self):
        for link in ("", "csqtt://garbage", LINK + "&peer=80", LINK + "&hashes=short",
                     LINK + "&hashes=abcdefghijklmnop&token=fixture", LINK.replace("443", "0"),
                     LINK.replace("edge.example.org", "localhost"), LINK.replace("fixture", "")):
            self.assertRaises(Notice, participant, link)

    def test_token_only_in_stdin(self):
        vk = participant(LINK + "&token=vkfixture")
        argv, env, bootstrap = kilink.vk_command(vk, "test")
        self.assertNotIn("vkfixture", str((argv, env)))
        self.assertIn("--vk-hash-mode", argv)
        payload = base64.b64decode(bootstrap.removeprefix(b"VK_JS_BOOTSTRAP:"))
        self.assertEqual(json.loads(payload), {"token": "vkfixture"})

    @patch("participant.HTTPSConnection")
    def test_vk_callback_checks_state_and_replay(self, connection):
        login = Login("1234")
        query = parse_qs(urlsplit(login.url()).query)
        self.assertEqual(query["code_challenge_method"], ["S256"])
        self.assertNotIn(login.verifier, login.url())
        self.assertRaises(Notice, login.complete, {"state": "wrong"})
        connection.assert_not_called()
        response = connection.return_value.getresponse.return_value
        response.status = 200
        response.read.return_value = b'{"user_id":42,"access_token":"fixture","expires_in":300}'
        callback = {"state": login.state, "device_id": "test", "code": "temporary"}
        self.assertEqual(login.complete(callback)["uid"], "42")
        self.assertRaises(Notice, login.complete, callback)
        connection.assert_called_once()

    def test_expired_login_stops_before_tun_and_can_be_replaced(self):
        cfg = {"mode": "vk", "uid": 1000, "vk": participant(LINK),
               "vk_account": {"token": "fixture", "expires": 1}}
        with patch("kilink.read_config", return_value=cfg), patch("kilink.os.geteuid", return_value=0), \
                patch("kilink.serve") as serve, patch("builtins.print"):
            with self.assertRaises(SystemExit) as exc:
                kilink.main(["--serve"])
            self.assertEqual(exc.exception.code, 78)
            serve.assert_not_called()
            cfg["vk"]["hashes"] = "abcdefghijklmnop"
            kilink.main(["--serve"])
            serve.assert_called_once()

    def test_boot_is_independent_from_manual_start(self):
        cfg = {"mode": "direct", "uid": 1000, "boot_mode": "vk", "nodes": [],
               "vk": participant(LINK + "&hashes=abcdefghijklmnop")}
        with patch("kilink.read_config", return_value=cfg), patch("kilink.os.path.exists") as marker:
            marker.return_value = False
            self.assertEqual(kilink.load_settings(["--serve"])["mode"], "vk")
            self.assertEqual(kilink.load_settings(["--start"])["mode"], "direct")
            marker.return_value = True
            self.assertEqual(kilink.load_settings(["--serve"])["mode"], "direct")


class PanelTests(unittest.TestCase):
    def test_idle_panel_waits_for_tabs_and_reopen_without_timeout(self):
        server = unittest.mock.Mock()
        listener = object()
        events = [([], [], []), ([listener], [], []), ([server], [], []), KeyboardInterrupt()]
        with patch("panel.select.select", side_effect=events) as wait, patch("panel.open_again") as reopen:
            with self.assertRaises(KeyboardInterrupt):
                panel.serve(server, listener, "launch")
            for call in wait.call_args_list:
                self.assertEqual(call.args, ([server, listener], [], []))
            reopen.assert_called_once_with(listener, "launch")
            server.handle_request.assert_called_once_with()

    @patch("panel.profile", side_effect=AssertionError("real profile"))
    @patch("panel.control_path", return_value="/nonexistent/kilink-test")
    def test_panel_excludes_secrets_and_requires_token_origin_host(self, control, profile):
        with panel.LocalServer(0) as server:
            server.panel.revision = "test"
            server.panel.config = {"mode": "vk", "vk": participant(LINK + "&token=vkfixture")}
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            headers = {"Host": server.host, "Origin": "http://" + server.host,
                       "Content-Type": "application/json", "X-KiLink": server.key.decode()}
            try:
                for bad in ("Host", "Origin", "X-KiLink", None):
                    conn = HTTPConnection(server.host, timeout=3)
                    fields = headers | ({bad: "wrong"} if bad else {})
                    conn.request("POST", "/api", b'{"action":"view"}', fields)
                    response = conn.getresponse()
                    body = response.read()
                    conn.close()
                    self.assertEqual(response.status, 403 if bad else 200)
                    self.assertNotIn(b"fixture", body)
                    if not bad:
                        self.assertTrue(json.loads(body)["profile"]["linked"])
            finally:
                server.shutdown()
                thread.join(3)

    def test_bookmark_access_requires_local_owner_origin_and_header(self):
        with panel.LocalServer(0) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            headers = {"Host": server.host, "Origin": "http://" + server.host,
                       "Content-Type": "application/json", "X-KiLink": "open"}

            def request(**changes):
                conn = HTTPConnection(server.host, timeout=3)
                try:
                    conn.request("POST", "/session", b"", headers | changes)
                    result = conn.getresponse()
                    return result.status, result.read()
                finally:
                    conn.close()
            try:
                self.assertEqual(request(), (200, server.key))
                for field in headers:
                    self.assertEqual(request(**{field: "wrong"}), (403, b""))
                with patch("panel.os.getuid", return_value=os.getuid()+1):
                    self.assertEqual(request(), (403, b""))
                with patch("builtins.open", side_effect=PermissionError):
                    self.assertEqual(request(), (403, b""))
            finally:
                server.shutdown()
                thread.join(3)

    @patch("panel.webbrowser.open")
    def test_graphical_launcher_opens_bookmark_for_background_service(self, launch):
        with socket.socket(socket.AF_UNIX) as listener:
            address = f"\0kilink-background-test-{os.getpid()}"
            listener.bind(address)
            listener.listen(1)
            thread = threading.Thread(target=panel.open_again, args=(listener, None), daemon=True)
            thread.start()
            self.assertTrue(panel.reopen(address))
            thread.join(3)
            launch.assert_called_once_with("http://127.0.0.1:24980/")

    @patch("panel.webbrowser.open")
    def test_reopen_only_launches_local_file(self, launch):
        with socket.socket(socket.AF_UNIX) as listener:
            address = f"\0kilink-test-{os.getpid()}"
            listener.bind(address)
            listener.listen(1)
            path = Path(__file__).absolute().with_name("open.html")
            launched = threading.Event()
            launch.side_effect = lambda _: launched.set()
            thread = threading.Thread(target=panel.open_again, args=(listener, path), daemon=True)
            thread.start()
            self.assertTrue(panel.reopen(address))
            thread.join(3)
            self.assertTrue(launched.wait(2))
            launch.assert_called_once_with(path.as_uri())

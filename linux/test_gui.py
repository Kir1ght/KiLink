"""Run with QT_QPA_PLATFORM=offscreen. No sudo, system service or external network."""
import base64
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import gui
import kilink
from PyQt6.QtWidgets import QApplication

LINK = "vless://00000000-0000-4000-8000-000000000002@edge.example.org:443?security=tls&type=ws"


class ImportTests(unittest.TestCase):
    def test_base64_import_filters_duplicates_and_unsupported_lines(self):
        body = base64.b64encode(f"{LINK}\n{LINK}\nunsupported://test".encode()).decode().rstrip("=")
        nodes, skipped = gui.import_nodes(body)
        self.assertEqual((len(nodes), skipped), (1, 1))
        self.assertEqual(gui.describe(nodes[0]), "VLESS  ·  edge.example.org")
        self.assertEqual(nodes[0]["streamSettings"]["network"], "ws")

    def test_rejects_redirects_and_oversized_feeds(self):
        with patch("gui.HTTPSConnection") as conn:
            response = conn.return_value.getresponse.return_value
            response.status = 302
            self.assertRaises(gui.Notice, gui.import_nodes, "https://example.org/list")
            response.read.assert_not_called()
            response.status = 200
            response.read.return_value = b"x" * (gui.LIMIT + 1)
            self.assertRaises(gui.Notice, gui.import_nodes, "https://example.org/list")
            response.read.assert_called_once_with(gui.LIMIT + 1)

    def test_trojan_uses_tls_and_decodes_secret(self):
        node = gui.parse_node("trojan://a%40b@edge.example.org:443")
        self.assertEqual(node["settings"]["servers"][0]["password"], "a@b")
        self.assertEqual(node["streamSettings"]["security"], "tls")
        self.assertRaises(ValueError, gui.parse_node, "trojan://a@edge.example.org:443?security=none")


class WindowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])

    def setUp(self):
        self.commands = patch("gui.privileged").start()
        self.addCleanup(patch.stopall)
        self.state = {"ActiveState": "inactive", "UnitFileState": "disabled"}
        patch("gui.service_status", return_value=self.state).start()
        self.window = gui.Window()
        self.addCleanup(self.window.close)
        self.finish()
        self.commands.assert_not_called()

    def finish(self):
        for _ in range(10):
            task = self.window.worker or self.window.poll
            if not task:
                return
            self.assertTrue(task.wait(3000))
            self.app.processEvents()
        self.fail("GUI did not finish")

    def test_template_import_save_and_start(self):
        config = json.loads(Path(__file__).with_name("config.example.json").read_text())
        self.commands.return_value = {"profile": config, "revision": "1"}
        w = self.window
        w.load.click()
        self.finish()
        self.assertEqual(w.nodes, [])
        self.assertEqual(w.password.text(), "")
        w.link.setText(LINK)
        w.add_nodes()
        self.finish()
        w.mode.setCurrentIndex(1)
        self.assertFalse(w.power.isEnabled())
        self.commands.return_value = {"revision": "2"}
        w.save.click()
        self.finish()
        request = self.commands.call_args.args[1]
        self.assertEqual(request["revision"], "1")
        self.assertEqual(request["profile"]["mode"], "direct")
        kilink.check_profile(kilink.check_config(request["profile"]))
        self.assertTrue(w.power.isEnabled())
        w.power.click()
        self.finish()
        self.assertEqual(self.commands.call_args.args[0], [gui.SYSTEMCTL, "start", gui.UNIT])

    def test_stop_available_even_with_edits_and_close_never_stops(self):
        w = self.window
        self.state["ActiveState"] = "active"
        w.refresh()
        self.finish()
        w.populate({"profile": None, "revision": ""})
        w.mode.setCurrentIndex(2)
        self.assertFalse(w.save.isEnabled())
        w.power.click()
        self.finish()
        w.close()
        self.commands.assert_called_once_with([gui.SYSTEMCTL, "stop", gui.UNIT])

    def test_autostart_is_independent_of_start(self):
        self.window.autostart.click()
        self.finish()
        self.assertEqual(self.commands.call_args.args[0], [gui.SYSTEMCTL, "enable", gui.UNIT])


if __name__ == "__main__":
    unittest.main()

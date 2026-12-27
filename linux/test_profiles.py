import base64
import unittest
from unittest.mock import patch

import profiles as gui

LINK = "vless://00000000-0000-4000-8000-000000000002@edge.example.org:443?security=tls&type=ws"


class ImportTests(unittest.TestCase):
    def test_base64_import_filters_duplicates_and_unsupported_lines(self):
        body = base64.b64encode(f"{LINK}\n{LINK}\nunsupported://test".encode()).decode().rstrip("=")
        nodes, skipped = gui.import_nodes(body)
        self.assertEqual((len(nodes), skipped), (1, 1))
        self.assertEqual(gui.describe(nodes[0]), "VLESS · WS · TLS · edge.example.org:443")
        self.assertEqual(nodes[0]["streamSettings"]["network"], "ws")

    def test_rejects_redirects_and_oversized_feeds(self):
        with patch("profiles.HTTPSConnection") as conn:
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

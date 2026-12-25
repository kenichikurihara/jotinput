#!/usr/bin/env python3
"""Unit tests for scripts/mcp_jotinput_server.py (stdlib unittest)."""

from __future__ import annotations

import json
import pathlib
import subprocess
import sys
import unittest

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
sys.path.insert(0, str(SCRIPT_DIR))

import mcp_jotinput_server as server  # noqa: E402


class TestMcpJotinputServer(unittest.TestCase):
    def test_initialize_and_tools_list(self) -> None:
        init_resp = server.handle_request({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
        assert init_resp is not None
        self.assertEqual(init_resp["result"]["serverInfo"]["name"], "jotinput-mcp")

        notif_resp = server.handle_request({"jsonrpc": "2.0", "method": "notifications/initialized"})
        self.assertIsNone(notif_resp)

        list_resp = server.handle_request({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
        assert list_resp is not None
        names = {t["name"] for t in list_resp["result"]["tools"]}
        self.assertEqual(
            names,
            {"jotinput_context_lookup", "jotinput_eval_baselines", "jotinput_file_size_audit"},
        )

    def test_context_lookup_tool(self) -> None:
        resp = server.handle_request(
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {"name": "jotinput_context_lookup", "arguments": {"context": "shared"}},
            }
        )
        assert resp is not None
        payload = json.loads(resp["result"]["content"][0]["text"])
        self.assertEqual(payload["context"], "shared")
        self.assertIn("core-shared/src/main/kotlin/com/example/myasr/shared/", payload["code"])

    def test_eval_baselines_tool(self) -> None:
        resp = server.handle_request(
            {
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {"name": "jotinput_eval_baselines", "arguments": {}},
            }
        )
        assert resp is not None
        payload = json.loads(resp["result"]["content"][0]["text"])
        self.assertGreater(payload["count"], 0)

    def test_file_size_audit_tool_via_stdio(self) -> None:
        requests = [
            json.dumps({"jsonrpc": "2.0", "id": 10, "method": "initialize", "params": {}}),
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": 11,
                    "method": "tools/call",
                    "params": {"name": "jotinput_file_size_audit", "arguments": {"limit": 800}},
                }
            ),
        ]
        proc = subprocess.run(
            [sys.executable, str(SCRIPT_DIR / "mcp_jotinput_server.py")],
            input="\n".join(requests) + "\n",
            text=True,
            capture_output=True,
            cwd=str(REPO_ROOT),
            check=True,
        )
        lines = [json.loads(line) for line in proc.stdout.strip().splitlines()]
        self.assertEqual(len(lines), 2)
        payload = json.loads(lines[1]["result"]["content"][0]["text"])
        self.assertEqual(payload["limit"], 800)
        self.assertGreater(payload["count"], 0)
        self.assertTrue(any(f["path"].endswith("VoiceInputMethodService.kt") for f in payload["files"]))


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Minimal stdlib-only MCP (Model Context Protocol) JSON-RPC 2.0 server for JotInput.

Exposes three deterministic read-only tools over stdio:
  - jotinput_context_lookup(context)
  - jotinput_eval_baselines()
  - jotinput_file_size_audit(limit=800)
"""

from __future__ import annotations

import json
import pathlib
import sys
from typing import Any

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
PROTOCOL_VERSION = "2024-11-05"
SOURCE_SCAN_DIRS = (
    ("app/src/main/java", ".kt"),
    ("core-shared/src/main/kotlin", ".kt"),
    ("app/src/main/cpp", ".cc"),
    ("app/src/main/cpp", ".cpp"),
)


def parse_manifest_sections(manifest_path: pathlib.Path) -> dict[str, dict[str, list[str]]]:
    """Parse JotInput's structured docs/manifest.yaml without third-party dependencies."""
    sections: dict[str, dict[str, list[str]]] = {}
    in_group = False
    current_name: str | None = None
    current_field: str | None = None

    for raw_line in manifest_path.read_text(encoding="utf-8").splitlines():
        if not raw_line.strip() or raw_line.lstrip().startswith("#"):
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        stripped = raw_line.strip()

        if indent == 0:
            in_group = stripped in ("contexts:", "areas:")
            current_name = None
            current_field = None
            continue

        if not in_group:
            continue

        if indent == 2 and stripped.endswith(":"):
            current_name = stripped[:-1].strip()
            sections[current_name] = {}
            current_field = None
        elif indent == 4 and stripped.endswith(":") and current_name is not None:
            current_field = stripped[:-1].strip()
            sections[current_name].setdefault(current_field, [])
        elif indent == 6 and stripped.startswith("- ") and current_name and current_field:
            sections[current_name][current_field].append(stripped[2:].strip())

    return sections


def tool_context_lookup(context: str, repo_root: pathlib.Path = REPO_ROOT) -> dict[str, Any]:
    manifest = parse_manifest_sections(repo_root / "docs" / "manifest.yaml")
    key = context.strip().lower()
    if not key:
        return {"available_contexts": sorted(manifest.keys())}
    if key not in manifest:
        return {"error": f"Unknown context '{context}'", "available_contexts": sorted(manifest.keys())}
    return {"context": key, **manifest[key]}


def tool_eval_baselines(repo_root: pathlib.Path = REPO_ROOT) -> dict[str, Any]:
    candidates: list[pathlib.Path] = []
    for rel_dir in ("eval", "tools/eval"):
        base = repo_root / rel_dir
        if base.is_dir():
            candidates.extend(sorted(base.rglob("*.json")))

    baselines: list[dict[str, Any]] = []
    for path in candidates:
        rel = path.relative_to(repo_root).as_posix()
        entry: dict[str, Any] = {"path": rel, "size_bytes": path.stat().st_size}
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                entry["top_level_keys"] = sorted(data.keys())[:12]
            elif isinstance(data, list):
                entry["item_count"] = len(data)
        except Exception as exc:  # pragma: no cover - defensive read-only summary
            entry["parse_error"] = str(exc)
        baselines.append(entry)

    return {"count": len(baselines), "files": baselines}


def tool_file_size_audit(limit: int = 800, repo_root: pathlib.Path = REPO_ROOT) -> dict[str, Any]:
    if limit < 1:
        limit = 1
    oversized: list[dict[str, Any]] = []
    seen: set[pathlib.Path] = set()
    for rel_dir, suffix in SOURCE_SCAN_DIRS:
        base = repo_root / rel_dir
        if not base.is_dir():
            continue
        for path in base.rglob(f"*{suffix}"):
            if path in seen or not path.is_file():
                continue
            seen.add(path)
            text = path.read_text(encoding="utf-8", errors="replace")
            line_count = text.count("\n") + (1 if text and not text.endswith("\n") else 0)
            if line_count > limit:
                oversized.append(
                    {
                        "path": path.relative_to(repo_root).as_posix(),
                        "lines": line_count,
                    }
                )
    oversized.sort(key=lambda item: (-item["lines"], item["path"]))
    return {"limit": limit, "count": len(oversized), "files": oversized}


TOOLS: list[dict[str, Any]] = [
    {
        "name": "jotinput_context_lookup",
        "description": "Look up code paths, ADRs, specs, Alloy models, and verify commands for a Bounded Context or area from docs/manifest.yaml.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "context": {
                    "type": "string",
                    "description": "Bounded Context or area name (e.g., kanakanji, ime, speech, shared, cpp). Empty lists all keys.",
                }
            },
            "required": [],
        },
    },
    {
        "name": "jotinput_eval_baselines",
        "description": "List offline evaluation datasets and baseline JSON files under eval/ and tools/eval/.",
        "inputSchema": {"type": "object", "properties": {}, "required": []},
    },
    {
        "name": "jotinput_file_size_audit",
        "description": "List Kotlin and C++ production source files exceeding the given line-count limit.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "limit": {
                    "type": "integer",
                    "description": "Line-count threshold (default: 800).",
                    "default": 800,
                }
            },
            "required": [],
        },
    },
]


def handle_request(msg: dict[str, Any], repo_root: pathlib.Path = REPO_ROOT) -> dict[str, Any] | None:
    method = msg.get("method")
    msg_id = msg.get("id")
    params = msg.get("params") or {}

    if method == "notifications/initialized":
        return None

    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "jotinput-mcp", "version": "0.1.0"},
            },
        }

    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}}

    if method == "tools/call":
        name = params.get("name")
        args = params.get("arguments") or {}
        if name == "jotinput_context_lookup":
            payload = tool_context_lookup(str(args.get("context", "")), repo_root)
        elif name == "jotinput_eval_baselines":
            payload = tool_eval_baselines(repo_root)
        elif name == "jotinput_file_size_audit":
            raw_limit = args.get("limit", 800)
            limit = int(raw_limit) if isinstance(raw_limit, (int, float, str)) and str(raw_limit).isdigit() else 800
            payload = tool_file_size_audit(limit, repo_root)
        else:
            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "error": {"code": -32601, "message": f"Unknown tool: {name}"},
            }
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False, indent=2)}],
            },
        }

    if msg_id is None:
        return None

    return {
        "jsonrpc": "2.0",
        "id": msg_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def main() -> int:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as exc:
            sys.stdout.write(
                json.dumps({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": str(exc)}}) + "\n"
            )
            sys.stdout.flush()
            continue

        resp = handle_request(msg)
        if resp is not None:
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

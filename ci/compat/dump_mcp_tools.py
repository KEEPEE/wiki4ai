#!/usr/bin/env python3
"""Dump the MCP tool surface of mcp-server into a comparable JSON document.

The point of this file is D-87/1: the MCP surface is a contract. A tool that
disappears, is renamed, or loses/renames a parameter breaks every agent that is
already wired to it, and nothing in the current test suite notices — the tests
import the module and call the tool function directly, so a renamed decorator
still passes.

Output is deliberately narrow: tool name + its JSON parameter schema. Tool
*descriptions* are excluded on purpose. They are prose that gets reworded in
ordinary documentation MRs, and a snapshot that changes on every rewording is a
snapshot people stop reading.
"""
import asyncio
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "mcp-server"))

import mcp_server  # noqa: E402

# Tools are NOT registered by a decorator at import time. `create_mcp_server()`
# calls `mcp.add_tool(...)` for every tool explicitly (mcp_server.py:4816), so
# listing tools without calling it returns an empty list — a snapshot of "no
# tools at all" would then pass every compat check forever.
mcp_server.create_mcp_server()


def surface() -> dict:
    tools = asyncio.run(mcp_server.mcp.list_tools())
    out = []
    for tool in tools:
        schema = tool.parameters or {}
        props = schema.get("properties") or {}
        out.append(
            {
                "name": tool.name,
                "params": {
                    name: {
                        "type": spec.get("type"),
                        "required": name in (schema.get("required") or []),
                    }
                    for name, spec in sorted(props.items())
                },
            }
        )
    return {"tools": sorted(out, key=lambda t: t["name"])}


if __name__ == "__main__":
    dest = Path(sys.argv[1]) if len(sys.argv) > 1 else REPO / "ci/compat/mcp-tools.json"
    dest.parent.mkdir(parents=True, exist_ok=True)
    doc = surface()
    dest.write_text(json.dumps(doc, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"mcp-tools: {len(doc['tools'])} nástrojov -> {dest}")

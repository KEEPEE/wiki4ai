"""WIKI4AI-265: MCP list tools must return an {"items": [...]} object.

FastMCP (installed 4.2.6) rejects a tool result whose structured content is a
JSON array: the call dies with "structured_content must be a dict or None. Got
list: [...]". Confirmed in the wild: workitem_change_list — an agent could not
read an item's merge requests over MCP and worked around it with raw REST.

This file is the protocol guard for the fix. Three layers, cheapest first:

1. STATIC — no registered tool may carry a `list`/`List[...]` return
   annotation, and no registered tool may `return` a bare list literal or
   list comprehension at its top level. A future tool that returns a plain
   list fails here without needing a live call.
2. SCHEMA — no tool may advertise an output schema that FastMCP built by
   auto-wrapping a list (`x-fastmcp-wrap-result`). That wrapper is a FastMCP
   implementation detail (key `result`), not our contract; our contract is
   the explicit `items` envelope.
3. LIVE — every fixed tool is called through the real MCP protocol
   (fastmcp Client, in-process transport) with a mocked backend, and must
   answer with structuredContent == {"items": [...]}. The dict-envelope
   tools that already worked (workitem_list, inbox_poll, queue_view, ...)
   are called in the same sweep as a regression that the fix did not break
   them.
"""

import ast
import asyncio
import sys
import os
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import create_mcp_server, set_base_url, set_jwt_token


# ─── The fixed surface (WIKI4AI-265) ─────────────────────────────────────────
# Every tool that used to hand FastMCP a plain list. Each now returns
# {"items": [...]} — the key is the contract, identical across tools.
FIXED_LIST_TOOLS = {
    # dict-annotated pass-throughs of a backend JSON array — these CRASHED:
    "workitem_change_list": {"work_item_id": 1},
    "actor_events": {"actor_id": 1},
    "actor_alerts": {"actor_id": 1},
    "resource_action_results": {"key": "runner-gpu"},
    "wake_log": {"handle": "dsh207-manager"},
    # bare `list`-annotated pass-throughs — no structuredContent at all:
    "resource_list": {},
    "reservation_list": {"key": "runner-gpu"},
    # list[dict]-annotated — FastMCP auto-wrapped them under `result`; now
    # the explicit `items` envelope is ours, not the library's:
    "list_documents": {"project_slug": "proj"},
    "batch_create_documents": {"project_slug": "proj", "documents": [{"title": "T"}]},
    "get_links": {"project_slug": "proj", "doc_slug": "doc"},
    "get_backlinks": {"project_slug": "proj", "doc_slug": "doc"},
    "search_documents": {"project_slug": "proj", "keyword": "xy"},
    "search_documents_global": {"keyword": "xy"},
    "calendar_list_events": {},
    "calendar_list_event_types": {},
    "vault_list_entries": {},
    "vault_search_entries": {"query": "q"},
}

# Dict-returning tools that already worked and must keep working untouched.
REGRESSION_DICT_TOOLS = {
    "workitem_list": {},
    "inbox_poll": {"actor_id": 1},
    "queue_view": {},
    "workitem_decisions": {"work_item_id": 1},
    "workitem_queue_get": {"project_id": 1, "actor_id": 1},
    "resource_actions_get": {"key": "runner-gpu"},
}


@pytest.fixture(autouse=True)
def reset_env():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield
    set_jwt_token(None)


# ─── Layer 1: static guard over the registered surface ───────────────────────

def _module_source() -> ast.Module:
    path = mcp_server.__file__
    if path.endswith(".pyc"):
        path = path[:-1]
    with open(path, encoding="utf-8") as fh:
        return ast.parse(fh.read())


def _registered_tool_names() -> list:
    """Names bound by every mcp.add_tool(...) call inside create_mcp_server.

    Parsed from the source, not from the live server: the guard must see the
    annotation even for a tool whose import-time registration could change.
    """
    source = _module_source()
    names = []
    for node in ast.walk(source):
        if isinstance(node, ast.FunctionDef) and node.name == "create_mcp_server":
            for stmt in ast.walk(node):
                if (isinstance(stmt, ast.Call)
                        and isinstance(stmt.func, ast.Attribute)
                        and stmt.func.attr == "add_tool"
                        and stmt.args and isinstance(stmt.args[0], ast.Name)):
                    names.append(stmt.args[0].id)
    return names


def _module_functions() -> dict:
    source = _module_source()
    return {n.name: n for n in source.body
            if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))}


def _annotation_base(ann) -> str:
    if ann is None:
        return ""
    if isinstance(ann, ast.Name):
        return ann.id
    if isinstance(ann, ast.Subscript):
        return ann.value.id if isinstance(ann.value, ast.Name) else "subscript"
    return "other"


def test_every_tool_is_registered_and_found():
    funcs = _module_functions()
    registered = _registered_tool_names()
    assert registered, "create_mcp_server registers no tools — parser broken"
    missing = [n for n in registered if n not in funcs]
    assert not missing, f"registered tools without a module-level def: {missing}"


def test_no_registered_tool_annotates_a_list_return():
    """A `-> list` / `-> list[dict]` annotation is the shape FastMCP chokes on
    (or silently auto-wraps under a library-owned key). WIKI4AI-265: the
    envelope is ours: annotate dict, return {"items": [...]}."""
    funcs = _module_functions()
    offenders = []
    for name in _registered_tool_names():
        base = _annotation_base(funcs[name].returns)
        if base in ("list", "List"):
            offenders.append(name)
    assert not offenders, (
        "WIKI4AI-265 regression: these MCP tools return a plain list — wrap "
        f"them in {{'items': [...]}}: {sorted(offenders)}"
    )


def test_no_registered_tool_returns_a_bare_list_at_its_top_level():
    """Annotation-independent half of the guard: even an unannotated tool must
    not `return [...]` or `return [x for ...]` — that is the value FastMCP
    rejects with 'structured_content must be a dict or None'."""
    funcs = _module_functions()

    def top_level_returns(fn):
        outs = []

        def walk(stmts):
            for s in stmts:
                if isinstance(s, ast.Return):
                    outs.append(s.value)
                elif isinstance(s, ast.If):
                    walk(s.body)
                    if s.orelse:
                        walk(s.orelse)
                elif isinstance(s, ast.Try):
                    walk(s.body)
                    for h in s.handlers:
                        walk(h.body)
                    walk(s.orelse)
                    walk(s.finalbody)
                # For/While/With bodies are NOT top level: a loop-local return
                # is a different shape of bug; the sweep tools never do it.
        walk(fn.body)
        return outs

    offenders = []
    for name in _registered_tool_names():
        for value in top_level_returns(funcs[name]):
            if isinstance(value, (ast.List, ast.ListComp)):
                offenders.append(name)
                break
    assert not offenders, (
        "WIKI4AI-265 regression: these MCP tools return a bare list literal/"
        f"comprehension — wrap them in {{'items': [...]}}: {sorted(offenders)}"
    )


def test_fixed_tools_return_the_items_envelope_in_source():
    """Each fixed tool's top-level return is a dict literal carrying 'items'."""
    funcs = _module_functions()
    for name in FIXED_LIST_TOOLS:
        fn = funcs[name]
        returns = [s.value for s in ast.walk(fn) if isinstance(s, ast.Return)]
        assert returns, f"{name} has no return"
        for value in returns:
            if isinstance(value, ast.Call) and isinstance(value.func, ast.Name) \
                    and value.func.id == "_api_request":
                pytest.fail(f"{name} still returns a bare _api_request pass-through")
        dict_returns = [v for v in returns if isinstance(v, ast.Dict)]
        assert dict_returns, f"{name} returns no dict literal"
        keys = []
        for d in dict_returns:
            keys.extend(k.value for k in d.keys if isinstance(k, ast.Constant))
        assert "items" in keys, f"{name} dict return lacks the 'items' key"


# ─── Layer 2: advertised output schemas are objects, never library-wrapped ───

def _list_shaped_backend(path: str, method: str):
    """Realistic backend answers per endpoint family (shapes verified against
    the Java controllers: List<...> vs Page<...> vs DTO)."""
    p = path.split("?")[0]
    row = {"id": 1, "title": "row"}
    if "documents?page=" in path:
        return {"content": [row], "totalElements": 1, "totalPages": 1,
                "number": 0, "size": 50}
    if p == "/v1/work-items":
        # unpaged endpoint: a plain JSON array; the MCP layer builds the
        # {"items", page, size, total} envelope itself.
        return [row]
    if p.endswith("/inbox"):
        return {"items": [row], "nextCursor": "cursor"}
    if p == "/v1/queue" or p.endswith("/queue"):
        return {"items": [row], "generatedAt": "2026-11-25T00:00:00Z"}
    if p.endswith("/decisions"):
        return {"content": [row], "totalElements": 1}
    if p.endswith("/actions"):
        return {"onStart": None, "onStop": None}
    if method == "POST" and p.endswith("/documents"):
        return dict(row, slug="t")
    if p.endswith("/vault/entries") or p.endswith("/vault/search"):
        return [dict(row, uuid="u-1", cryptoVersion=1,
                     usernameEncrypted=None, passwordEncrypted=None,
                     notesEncrypted=None, groupPath=None,
                     createdAt="2026-01-01T00:00:00",
                     updatedAt="2026-01-01T00:00:00")]
    # every remaining endpoint in this sweep answers a JSON array
    return [row]


def test_no_advertised_output_schema_relies_on_fastmcp_wrap():
    """x-fastmcp-wrap-result with an ARRAY inside means FastMCP built the
    schema by wrapping a list return under its own `result` key. Our contract
    is the explicit `items` envelope; no LIST tool may fall back on the
    library wrapper. (Scalar wraps — e.g. a tool returning a plain string —
    are harmless dicts and out of scope for WIKI4AI-265.)"""
    tools = asyncio.run(create_mcp_server().list_tools())
    wrapped = []
    for t in tools:
        schema = getattr(t, "output_schema", None)
        if not isinstance(schema, dict) or not schema.get("x-fastmcp-wrap-result"):
            continue
        inner = (schema.get("properties") or {}).get("result") or {}
        if inner.get("type") == "array":
            wrapped.append(t.name)
    assert not wrapped, (
        "WIKI4AI-265 regression: tools auto-wrapped by FastMCP instead of an "
        f"explicit items envelope: {sorted(wrapped)}"
    )


# ─── Layer 3: live calls through the real MCP protocol ───────────────────────

def test_fixed_tools_answer_items_envelope_over_the_protocol():
    """Every fixed tool, called via fastmcp Client (in-process transport) with
    a realistic backend, must answer structuredContent = {"items": [...]} —
    and none may die with the structured_content error."""
    from fastmcp import Client

    def fake_api(method, path, body=None, *args, **kwargs):
        return _list_shaped_backend(path, method)

    async def run():
        with patch.object(mcp_server, "_api_request", side_effect=fake_api):
            async with Client(create_mcp_server()) as client:
                failures = []
                for tool, arguments in sorted(FIXED_LIST_TOOLS.items()):
                    try:
                        result = await client.call_tool(tool, arguments)
                    except Exception as exc:  # the exact class of bug WIKI4AI-265
                        failures.append(f"{tool}: raised {exc!r}")
                        continue
                    sc = result.structured_content
                    if not isinstance(sc, dict):
                        failures.append(f"{tool}: structuredContent is "
                                        f"{type(sc).__name__}, expected dict")
                        continue
                    if "items" not in sc:
                        failures.append(f"{tool}: no 'items' key in "
                                        f"{sorted(sc.keys())}")
                        continue
                    if not isinstance(sc["items"], list):
                        failures.append(f"{tool}: 'items' is "
                                        f"{type(sc['items']).__name__}")
                return failures

    failures = asyncio.run(run())
    assert not failures, "MCP protocol sweep failed:\n" + "\n".join(failures)


def test_dict_envelope_tools_keep_working_over_the_protocol():
    """Regression: the fix must not touch tools that already returned dicts.
    They answer structuredContent as an object with no structured_content
    error."""
    from fastmcp import Client

    def fake_api(method, path, body=None, *args, **kwargs):
        return _list_shaped_backend(path, method)

    async def run():
        with patch.object(mcp_server, "_api_request", side_effect=fake_api):
            async with Client(create_mcp_server()) as client:
                failures = []
                for tool, arguments in sorted(REGRESSION_DICT_TOOLS.items()):
                    try:
                        result = await client.call_tool(tool, arguments)
                    except Exception as exc:
                        failures.append(f"{tool}: raised {exc!r}")
                        continue
                    if not isinstance(result.structured_content, dict):
                        failures.append(f"{tool}: structuredContent is "
                                        f"{type(result.structured_content).__name__}")
                return failures

    failures = asyncio.run(run())
    assert not failures, "regression sweep failed:\n" + "\n".join(failures)


def test_fixed_set_is_still_registered():
    """The fixed tools exist by name in the live surface — a rename would
    silently drop a tool from this test's coverage."""
    names = {t.name for t in asyncio.run(create_mcp_server().list_tools())}
    missing = set(FIXED_LIST_TOOLS) - names
    assert not missing, f"fixed tools missing from the live MCP surface: {missing}"

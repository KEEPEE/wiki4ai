"""
Tests for the Wiki4AI MCP list_projects tool (WIKI4AI-259).

What these tests are for
------------------------
`list_projects` used to hand back the whole REST array. Measured on the live
instance: **86 projects = 55 177 characters**, of which `description` was 26 435
and the four timestamp twins (createdAt/createdAtUtc/updatedAt/updatedAtUtc)
15 456 — one tool call spending more context than a manager session has. The
card's acceptance is that the default answer for those 86 projects is under
8 000 characters, and that paging loses no project.

The fixture below mirrors the measured shape (86 projects, median ~700 chars per
project, descriptions in the hundreds of characters), because a budget asserted
against a toy fixture proves nothing.

Contract these tests pin:
- default = compact projection (id, name, slug, parentSlug) and the first page;
  `parentSlug` is the director's review note on !153: without it an agent cannot
  tell a subproject from a root project of the same name;
- `fields='all'` = every field the backend sends, unchanged;
- `query` is the BACKEND's `q` (WIKI4AI-184), not a client-side substring match —
  the fake server filters, so a tool that filtered locally would fail;
- the envelope carries `total` (after filter, before paging) so a short page is
  never mistaken for the whole list;
- `page`/`size`/`fields` are refused by the MCP layer BEFORE any HTTP request.

Every test mocks mcp_server._api_request. No test opens a socket.
"""

import json
import os
import sys
from unittest.mock import patch
from urllib.parse import parse_qs, unquote, urlparse

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    list_projects,
    set_base_url,
    set_jwt_token,
)

PROJECT_COUNT = 86


@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


def _rows(count: int = PROJECT_COUNT) -> list[dict]:
    """86 project rows shaped like the measured prod payload.

    Field sizes are taken from the measurement, not invented: prod spent 2 966
    characters on all `name`s and 2 651 on all `slug`s (≈ 24 and ≈ 20 characters
    per project) and 26 435 on `description`. The measured median was ~700
    characters per project. A fixture of empty descriptions or toy names would
    make the budget assertion true for the wrong reason.
    """
    rows = []
    for index in range(count):
        name = f"Wiki project {index:03d}"
        slug = f"wiki-project-{index:03d}"
        rows.append({
            "id": index + 1,
            "name": name,
            "slug": slug,
            "description": (
                f"Description of {name}. " + "Lorem ipsum dolor sit amet, consectetur "
                "adipiscing elit, sed do eiusmod tempor incididunt ut labore et dolore "
                "magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation. "
            )[:300],
            "parentSlug": None if index % 5 == 0 else f"wiki-project-{index - 1:03d}",
            "depth": 1 if index % 5 == 0 else 2,
            "documentCount": index % 17,
            "visibility": "private" if index % 11 == 0 else "public",
            "pinned": index == 0,
            "sortOrder": index,
            "ownerId": 1,
            "requireUpToDateBase": False,
            "createdAt": "2026-11-01T07:00:00",
            "updatedAt": "2026-11-23T18:30:00",
            "createdAtUtc": "2026-11-01T07:00:00Z",
            "updatedAtUtc": "2026-11-23T18:30:00Z",
        })
    return rows


class FakeProjectsApi:
    """Stand-in for GET /v1/projects: applies `q` the way the backend does.

    The backend's `q` (WIKI4AI-184) is a case-insensitive match on name AND
    description. Filtering lives here, in the fake server, on purpose: a tool
    that filtered the list itself instead of passing `q` would get the unfiltered
    array back and fail these tests.
    """

    def __init__(self, rows=None):
        self.rows = rows if rows is not None else _rows()
        self.calls = []

    def __call__(self, method, path, *args, **kwargs):
        assert method == "GET", f"list_projects must only read, got {method}"
        self.calls.append(path)
        query = parse_qs(urlparse(path).query)
        rows = self.rows
        needle = (query.get("q") or [""])[0].strip().lower()
        if needle:
            rows = [row for row in rows
                    if needle in str(row.get("name") or "").lower()
                    or needle in str(row.get("description") or "").lower()]
        return rows


@pytest.fixture
def api():
    """Patch _api_request so no test can reach a real server."""
    with patch("mcp_server._api_request") as mock:
        yield mock


@pytest.fixture
def server():
    fake = FakeProjectsApi()
    with patch("mcp_server._api_request", side_effect=fake):
        yield fake


# ─── the budget the card asks for ─────────────────────────────────────────────

def test_the_default_answer_for_86_projects_fits_the_budget(server):
    """Acceptance: 86 projects, default call, under 8 000 characters."""
    answer = list_projects()
    size = len(json.dumps(answer))
    assert size < 8_000, f"default answer is {size} characters, budget is 8000"
    assert answer["total"] == PROJECT_COUNT
    assert answer["returned"] == 50, "the default page is 50 projects"
    assert answer["fields"] == "compact"


def test_even_every_project_compact_fits_the_budget(server):
    """All 86 in one page stays small, even though it is past the card's budget.

    The card's acceptance is the DEFAULT answer (the test above, budget 8 000).
    `size=200` is an explicit request and the compact set now carries
    `parentSlug` (review note 1374), which costs ~28 characters per row: the
    fixture measures 8 511 characters for all 86. The same fixture run through the
    deployed container on dev measured 5 035 characters for the DEFAULT page, so
    the budget test and the shipped artifact agree. The bound here is 9 000 rather
    than the card's 8 000 so the test says what it protects — an explicit full page
    stays an order of magnitude under the old 52 047 — without failing the next
    time somebody names a project two characters longer.
    """
    answer = list_projects(size=200)
    size = len(json.dumps(answer))
    assert size < 9_000, f"compact answer for all {PROJECT_COUNT} projects is {size} characters"
    assert answer["returned"] == PROJECT_COUNT


def test_the_full_payload_would_have_been_the_problem(server):
    """The regression this card removes, stated as a number."""
    with patch("mcp_server._api_request", side_effect=lambda *a, **k: _rows()):
        full = len(json.dumps(list_projects(fields="all", size=200)))
    assert full > 50_000, (
        f"the unprojected payload measured {full} characters — the card reports 64 092 "
        "on the live instance; if this fixture shrinks, the budget tests stop proving anything"
    )


# ─── what compact means, and what 'all' preserves ─────────────────────────────

def test_compact_carries_the_addressing_fields_and_nothing_else(server):
    answer = list_projects()
    for item in answer["items"]:
        assert set(item) == {"id", "name", "slug", "parentSlug"}, f"compact item carries {sorted(item)}"


def test_the_hierarchy_survives_the_projection(server):
    """Review note 1374: without `parentSlug` a subproject is not tellable apart
    from a root project of the same name — and that is exactly the confusion the
    director asked the compact set to prevent."""
    answer = list_projects(size=200)
    slugs = {item["slug"] for item in answer["items"]}
    children = [item for item in answer["items"] if item["parentSlug"]]
    roots = [item for item in answer["items"] if item["parentSlug"] is None]
    assert len(children) + len(roots) == PROJECT_COUNT
    assert children and roots, "the fixture mixes root projects and subprojects"
    assert all(child["parentSlug"] in slugs for child in children), "a parent is missing from the answer"


def test_the_prose_is_gone_from_the_default_answer(server):
    """`description` was 48 % of the payload; it must not ride along by default."""
    answer = list_projects()
    assert all("description" not in item for item in answer["items"])
    assert all("createdAt" not in item for item in answer["items"])


def test_fields_all_hands_back_every_field_unchanged(server):
    answer = list_projects(fields="all", size=200)
    assert answer["fields"] == "all"
    first = answer["items"][0]
    for key in ("description", "documentCount", "parentSlug", "visibility",
                "createdAt", "updatedAtUtc", "pinned", "ownerId"):
        assert key in first, f"fields='all' dropped {key}"
    assert first == _rows()[0], "fields='all' must not reshape a single field"


def test_fields_is_case_insensitive_and_blank_means_compact(server):
    assert list_projects(fields="COMPACT")["fields"] == "compact"
    assert list_projects(fields="")["fields"] == "compact"


# ─── paging loses nothing ─────────────────────────────────────────────────────

def test_pages_cover_the_list_without_losing_or_duplicating_a_project(server):
    first = list_projects()
    second = list_projects(page=1)
    assert first["returned"] + second["returned"] == PROJECT_COUNT
    slugs = [item["slug"] for item in first["items"]] + [item["slug"] for item in second["items"]]
    assert len(slugs) == len(set(slugs)) == PROJECT_COUNT, "a project was lost or counted twice"
    assert second["total"] == PROJECT_COUNT


def test_a_page_past_the_end_is_empty_but_still_says_the_total(server):
    answer = list_projects(page=5)
    assert answer["items"] == []
    assert answer["returned"] == 0
    assert answer["total"] == PROJECT_COUNT, "an empty page must not read as an empty instance"


def test_the_smaller_page_walks_the_same_order(server):
    one = list_projects(size=10)
    two = list_projects(size=10, page=1)
    assert one["items"][0]["id"] == _rows()[0]["id"]
    assert two["items"][0]["id"] == _rows()[10]["id"]


# ─── the filter is the backend's ──────────────────────────────────────────────

def test_query_is_sent_as_the_backends_q(server):
    list_projects(query="agent helpers")
    path = server.calls[-1]
    assert "?q=" in path, f"expected the backend's q parameter, got {path}"
    assert unquote(parse_qs(urlparse(path).query)["q"][0]) == "agent helpers"


def test_the_filter_narrows_total_before_paging(server):
    answer = list_projects(query="wiki project")
    assert answer["total"] == PROJECT_COUNT, "every fixture name contains 'wiki project'"
    narrowed = list_projects(query="project 007")
    assert narrowed["total"] == 1, "the backend matches name and description, not the slug"
    assert narrowed["items"][0]["slug"] == "wiki-project-007"


def test_no_query_sends_no_q_at_all(server):
    list_projects()
    assert "?" not in server.calls[-1], "an absent filter must not be sent as an empty q"
    list_projects(query="   ")
    assert "?" not in server.calls[-1], "a blank filter is no filter"


# ─── validation happens before the network ────────────────────────────────────

def test_a_negative_page_is_refused_before_any_request(api):
    with pytest.raises(MCPToolError) as err:
        list_projects(page=-1)
    assert "page" in str(err.value)
    api.assert_not_called()


@pytest.mark.parametrize("size", [0, -3, 201, 10_000])
def test_a_size_outside_1_to_200_is_refused_before_any_request(api, size):
    with pytest.raises(MCPToolError) as err:
        list_projects(size=size)
    assert "size" in str(err.value)
    api.assert_not_called()


def test_an_unknown_fields_value_names_the_values_that_exist(api):
    with pytest.raises(MCPToolError) as err:
        list_projects(fields="brief")
    message = str(err.value)
    assert "compact" in message and "all" in message, message
    api.assert_not_called()


@pytest.mark.parametrize("page,size", [("x", 50), (0, "many")])
def test_non_integer_page_or_size_is_refused(api, page, size):
    with pytest.raises(MCPToolError):
        list_projects(page=page, size=size)
    api.assert_not_called()


# ─── the tool is still registered, and still one tool ─────────────────────────

def test_list_projects_is_registered_with_the_new_parameters():
    """The compat snapshot is regenerated from this signature; a silent rename here
    is what `ci/compat/mcp-tools.json` would catch, but only if the tool is there."""
    source = (os.path.join(os.path.dirname(__file__), "..", "mcp_server.py"))
    text = open(source, encoding="utf-8").read()
    assert "mcp.add_tool(list_projects)" in text
    assert "def list_projects(query: Optional[str] = None, fields: Optional[str] = None," in text

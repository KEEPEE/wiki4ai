"""Tests for the MCP tools of WIKI4AI-230 (registering and mirroring external changes).

What is being protected here
----------------------------
The adapter is not a Java class — the backend is provider-agnostic and the adapter is
the client. That makes the MCP surface the whole adapter, and an agent reads the tool
surface rather than the Java, so these tests protect three things:

1. **Re-registering is not a conflict.** The natural key names one change in an
   external system; a poller reporting it twice is normal. The docstring the agent
   reads has to say that, or the agent will code a defensive "check first" round.
2. **The adapter translates, it does not judge.** There is no parameter through which
   a mirror call could claim a review verdict or set a state at registration time.
   Asserted on the signature, so adding one is a deliberate edit to a test that
   explains why it is wrong.
3. **Vocabulary is not copied.** provider / state / ci_status are validated by the
   backend, whose 400 names the allowed set. A second copy in Python is a rule that
   drifts, so the tests assert that an unknown value REACHES the API.

Every test mocks mcp_server._api_request. No test opens a socket.
"""

import asyncio
import inspect
import os
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
    workitem_change_list,
    workitem_change_mirror,
    workitem_change_register,
)


@pytest.fixture(autouse=True)
def _offline():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


def _ok(payload=None):
    return patch.object(mcp_server, "_api_request", return_value=payload or {"ok": True})


class TestRegister:

    def test_posts_to_the_nested_path_with_camel_case_keys(self):
        with _ok() as api:
            workitem_change_register(7, "gitlab", "services/wiki4ai", 4,
                                     branch="wiki4ai-230-mcp-changes",
                                     target_branch="main")
        method, path, body = api.call_args.args
        assert (method, path) == ("POST", "/v1/work-items/7/changes")
        assert body["projectRef"] == "services/wiki4ai"
        assert body["targetBranch"] == "main"
        assert body["iid"] == 4

    def test_github_is_accepted_without_a_local_copy_of_the_vocabulary(self):
        with _ok() as api:
            workitem_change_register(7, "github", "owner/repo", 12)
        assert api.call_args.args[2]["provider"] == "github"
        assert api.call_count == 1

    def test_unknown_provider_reaches_the_backend_which_names_the_allowed_set(self):
        # Deliberate: the MCP layer must not keep its own provider list.
        with _ok() as api:
            workitem_change_register(7, "bitbucket", "owner/repo", 12)
        assert api.call_args.args[2]["provider"] == "bitbucket"

    def test_missing_work_item_id_is_refused_before_any_http(self):
        with _ok() as api:
            with pytest.raises(MCPToolError) as err:
                workitem_change_register(None, "gitlab", "p", 1)
        assert "work_item_id" in str(err.value)
        assert api.call_count == 0

    def test_zero_id_is_refused_before_any_http(self):
        with _ok() as api:
            with pytest.raises(MCPToolError):
                workitem_change_register(0, "gitlab", "p", 1)
        assert api.call_count == 0

    def test_missing_iid_is_refused_before_any_http(self):
        # iid is the provider's own number; without it there is no natural key.
        with _ok() as api:
            with pytest.raises(MCPToolError) as err:
                workitem_change_register(7, "gitlab", "p", None)
        assert "iid" in str(err.value)
        assert api.call_count == 0

    def test_bad_dependency_id_is_refused_before_any_http(self):
        with _ok() as api:
            with pytest.raises(MCPToolError) as err:
                workitem_change_register(7, "gitlab", "p", 1, depends_on_change_id=-3)
        assert "depends_on_change_id" in str(err.value)
        assert api.call_count == 0

    def test_registration_cannot_pre_set_state_or_ci(self):
        # The service opens a change at 'opened'/'unknown'; the adapter may not claim
        # a state for a change it has only just named.
        params = inspect.signature(workitem_change_register).parameters
        for forbidden in ("state", "ciStatus", "ci_status", "reviewCleared"):
            assert forbidden not in params

    def test_docstring_says_re_registering_is_not_a_conflict(self):
        doc = workitem_change_register.__doc__
        assert "natural key" in doc
        assert "NOT a conflict" in doc


class TestList:

    def test_gets_the_nested_collection(self):
        with _ok([]) as api:
            workitem_change_list(7)
        assert api.call_args.args[:2] == ("GET", "/v1/work-items/7/changes")

    def test_refuses_a_bad_id_before_any_http(self):
        with _ok([]) as api:
            with pytest.raises(MCPToolError):
                workitem_change_list("abc")
        assert api.call_count == 0

    def test_docstring_names_the_stack_edges(self):
        doc = workitem_change_list.__doc__
        assert "dependsOnChangeId" in doc and "blocksChangeIds" in doc


class TestMirror:

    def test_posts_to_the_nested_change_path_with_camel_case_keys(self):
        with _ok() as api:
            workitem_change_mirror(7, 42, state="merged", ci_status="success",
                                   has_conflicts=False, behind_main=0)
        method, path, body = api.call_args.args
        assert (method, path) == ("POST", "/v1/work-items/7/changes/42/mirror")
        assert body == {"state": "merged", "ciStatus": "success",
                        "hasConflicts": False, "behindMain": 0}

    def test_omitted_fields_are_sent_as_none_so_the_row_keeps_what_it_had(self):
        with _ok() as api:
            workitem_change_mirror(7, 42, ci_status="failed")
        body = api.call_args.args[2]
        assert body["ciStatus"] == "failed"
        assert body["state"] is None and body["behindMain"] is None

    def test_a_mirror_that_reports_nothing_is_refused_before_any_http(self):
        with _ok() as api:
            with pytest.raises(MCPToolError) as err:
                workitem_change_mirror(7, 42)
        assert "at least one" in str(err.value)
        assert api.call_count == 0

    def test_negative_behind_main_reaches_the_service_that_names_the_field(self):
        # The service turns this into a 400 that names behindMain; a local copy of the
        # rule would only risk saying something different.
        with _ok() as api:
            workitem_change_mirror(7, 42, behind_main=-1)
        assert api.call_args.args[2]["behindMain"] == -1

    def test_missing_ids_are_refused_before_any_http(self):
        with _ok() as api:
            with pytest.raises(MCPToolError):
                workitem_change_mirror(7, None, state="merged")
        assert api.call_count == 0

    def test_the_mirror_cannot_claim_a_review_verdict(self):
        params = inspect.signature(workitem_change_mirror).parameters
        for forbidden in ("reviewCleared", "verdict", "review", "merged"):
            assert forbidden not in params

    def test_docstring_carries_the_github_mapping(self):
        doc = workitem_change_mirror.__doc__
        assert "'open'" in doc and "'opened'" in doc
        assert "'unknown', not 'success'" in doc

    def test_docstring_says_a_foreign_change_id_is_404_not_403(self):
        assert "404 and not a 403" in workitem_change_mirror.__doc__


class TestRegistration:

    def test_all_three_tools_are_exposed(self):
        names = {tool.name for tool in asyncio.run(create_mcp_server().list_tools())}
        assert {"workitem_change_register", "workitem_change_list",
                "workitem_change_mirror"} <= names

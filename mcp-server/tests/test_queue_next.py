"""Tests for the cross-project pick-next tool queue_next (WIKI4AI-236 vrstva 2).

Same two layers of proof as test_queue_tools.py: local refusals before any HTTP
(_api_request called ZERO times), then the composed contract with _api_request
mocked — no socket is opened.

The two acceptance clauses of the card that belong to this layer:
- a kind:bug item of an ACTIVE campaign is returned before the queue task of
  another campaign (rule (a) outranks priority and position);
- an item with an unmet dependency is never returned — it lands in skipped[]
  with its reason (rule (d), the same veto the claim gate would apply).
"""

import os
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import MCPToolError, queue_next, set_base_url, set_jwt_token


@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


def make_api(campaigns, details, items, deps, nexts, claims=None):
    """_api_request mock routed by (method, path)."""

    def _call(method, path, body=None):
        if method == "GET" and path == "/v1/campaigns":
            return campaigns
        if method == "GET" and path.startswith("/v1/campaigns/"):
            return details[int(path.rsplit("/", 1)[1])]
        if method == "GET" and path.endswith("/dependencies"):
            return deps[int(path.split("/")[3])]
        if method == "GET" and path.startswith("/v1/work-items/"):
            return items[int(path.rsplit("/", 1)[1])]
        if method == "GET" and "/actors/me/next" in path:
            pid = int(path.split("/")[3])
            return nexts.get(pid, {})
        if method == "POST" and path.endswith("/claim"):
            if claims is not None:
                item_id = int(path.split("/")[3])
                if item_id in claims:
                    raise MCPToolError("409 — already claimed", status_code=409)
            return {"workItemId": int(path.split("/")[3]), "claimToken": "t", "assigneeActorId": 2}
        raise AssertionError(f"unexpected call {method} {path}")

    return _call


CAMPAIGNS = [
    {"id": 1, "name": "myhood", "itemCount": 1, "doneCount": 0, "done": False,
     "dependsOnCampaigns": []},
    {"id": 2, "name": "wiki", "itemCount": 1, "doneCount": 0, "done": False,
     "dependsOnCampaigns": []},
]
DETAIL_MYHOOD = {"id": 1, "name": "myhood", "items": [
    {"id": 10, "title": "Fix login crash", "status": "ready", "visible": True}],
    "dependsOnCampaigns": [], "blockedByCampaigns": [], "done": False}
DETAIL_WIKI = {"id": 2, "name": "wiki", "items": [
    {"id": 20, "title": "Docs pass", "status": "ready", "visible": True}],
    "dependsOnCampaigns": [], "blockedByCampaigns": [], "done": False}

BUG_ITEM = {"id": 10, "projectId": 7, "title": "Fix login crash", "status": "ready",
            "priority": "medium", "labels": ["kind:bug", "campaign:myhood"]}
TASK_ITEM = {"id": 20, "projectId": 8, "title": "Docs pass", "status": "ready",
             "priority": "urgent", "labels": ["campaign:wiki"]}
NO_DEPS = {"workItemId": 10, "dependsOn": [], "campaignIds": [1], "campaignBlockers": []}
NO_DEPS_20 = {"workItemId": 20, "dependsOn": [], "campaignIds": [2], "campaignBlockers": []}


def test_bug_of_active_campaign_beats_other_campaign_task(api=None):
    """Rule (a): the myhood bug wins even though the wiki task is 'urgent'."""
    with patch("mcp_server._api_request", side_effect=make_api(
            CAMPAIGNS, {1: DETAIL_MYHOOD, 2: DETAIL_WIKI},
            {10: BUG_ITEM, 20: TASK_ITEM}, {10: NO_DEPS, 20: NO_DEPS_20},
            {8: {"projectId": 8, "actorId": 2, "position": 1, "queueSize": 1,
                 "skipped": [], "item": TASK_ITEM}})):
        result = queue_next()
    assert result["picked"]["id"] == 10
    assert result["source"] == "campaign-bug"
    assert result["campaign"] == "myhood"
    assert result["projectId"] == 7


def test_unmet_dependency_never_returned_with_reason():
    """Rule (d): the bug with an unmet dependsOn is skipped, with its reason."""
    blocked = {"workItemId": 10,
               "dependsOn": [{"id": 99, "title": "Base", "status": "ready", "satisfied": False}],
               "campaignIds": [1], "campaignBlockers": []}
    with patch("mcp_server._api_request", side_effect=make_api(
            CAMPAIGNS, {1: DETAIL_MYHOOD, 2: DETAIL_WIKI},
            {10: BUG_ITEM, 20: TASK_ITEM, 99: {"id": 99, "projectId": 7, "title": "Base",
                                               "status": "ready", "priority": "high", "labels": []}},
            {10: blocked, 20: NO_DEPS_20},
            {8: {"projectId": 8, "actorId": 2, "position": 1, "queueSize": 1,
                 "skipped": [], "item": TASK_ITEM}})):
        result = queue_next()
    assert result["picked"]["id"] == 20, "the blocked bug must not be picked"
    skipped = [s for s in result["skipped"] if s["itemId"] == 10]
    assert skipped and "dependsOn 99 is ready" in skipped[0]["reason"]


def test_campaign_blocker_also_skips_with_reason():
    blocked = {"workItemId": 10, "dependsOn": [], "campaignIds": [1],
               "campaignBlockers": ["wiki-base"]}
    with patch("mcp_server._api_request", side_effect=make_api(
            CAMPAIGNS, {1: DETAIL_MYHOOD, 2: DETAIL_WIKI},
            {10: BUG_ITEM, 20: TASK_ITEM}, {10: blocked, 20: NO_DEPS_20},
            {8: {"projectId": 8, "actorId": 2, "position": 1, "queueSize": 1,
                 "skipped": [], "item": TASK_ITEM}})):
        result = queue_next()
    assert result["picked"]["id"] == 20
    assert any(s["itemId"] == 10 and "campaign blocked by wiki-base" in s["reason"]
               for s in result["skipped"])


def test_done_campaign_bug_is_not_active():
    """A done campaign contributes no bug candidates; the queue head wins."""
    campaigns = [dict(CAMPAIGNS[0], done=True), CAMPAIGNS[1]]
    with patch("mcp_server._api_request", side_effect=make_api(
            campaigns, {2: DETAIL_WIKI},
            {20: TASK_ITEM}, {20: NO_DEPS_20},
            {8: {"projectId": 8, "actorId": 2, "position": 1, "queueSize": 1,
                 "skipped": [], "item": TASK_ITEM}})):
        result = queue_next()
    assert result["picked"]["id"] == 20
    assert result["source"] == "queue"


def test_queue_heads_compose_skipped_reasons_from_me_next():
    """me/next skipped entries flow into skipped[] with the project context."""
    with patch("mcp_server._api_request", side_effect=make_api(
            CAMPAIGNS, {1: DETAIL_MYHOOD, 2: DETAIL_WIKI},
            {10: dict(BUG_ITEM, labels=["campaign:myhood"]), 20: TASK_ITEM},
            {10: NO_DEPS, 20: NO_DEPS_20},
            {7: {"projectId": 7, "actorId": 2, "position": 1, "queueSize": 2,
                 "skipped": [{"itemId": 10, "position": 1, "reason": "after:WIKI4AI-9 is ready"}],
                 "item": None},
             8: {"projectId": 8, "actorId": 2, "position": 1, "queueSize": 1,
                 "skipped": [], "item": TASK_ITEM}})):
        result = queue_next()
    assert result["picked"]["id"] == 20
    assert any(s["itemId"] == 10 and s.get("projectId") == 7
               and "after:WIKI4AI-9" in s["reason"] for s in result["skipped"])


def test_claim_true_chains_atomic_claim():
    with patch("mcp_server._api_request", side_effect=make_api(
            CAMPAIGNS, {1: DETAIL_MYHOOD, 2: DETAIL_WIKI},
            {10: BUG_ITEM, 20: TASK_ITEM}, {10: NO_DEPS, 20: NO_DEPS_20},
            {8: {"projectId": 8, "actorId": 2, "position": 1, "queueSize": 1,
                 "skipped": [], "item": TASK_ITEM}})) as api:
        result = queue_next(claim=True)
    assert result["claim"]["claimToken"] == "t"
    claim_calls = [c for c in api.call_args_list
                   if c.args[:2] == ("POST", "/v1/work-items/10/claim")]
    assert claim_calls, "claim must go through the atomic POST /work-items/{id}/claim"


def test_claim_race_keeps_409_and_says_call_again():
    with patch("mcp_server._api_request", side_effect=make_api(
            CAMPAIGNS, {1: DETAIL_MYHOOD, 2: DETAIL_WIKI},
            {10: BUG_ITEM, 20: TASK_ITEM}, {10: NO_DEPS, 20: NO_DEPS_20},
            {8: {}}, claims={10})):
        with pytest.raises(MCPToolError) as exc:
            queue_next(claim=True)
    assert exc.value.status_code == 409
    assert "queue_next again" in exc.value.message


def test_nothing_pickable_returns_empty_envelope():
    with patch("mcp_server._api_request", side_effect=make_api(
            [], {}, {}, {}, {7: {}})):
        result = queue_next(project_ids=[7])
    assert result["picked"] is None
    assert result["queueEmpty"] is True


def test_bad_project_ids_refused_before_any_http():
    with patch("mcp_server._api_request") as api:
        with pytest.raises(MCPToolError) as exc:
            queue_next(project_ids="7")
        assert exc.value.status_code == 400
        with pytest.raises(MCPToolError):
            queue_next(project_ids=[0])
        api.assert_not_called()

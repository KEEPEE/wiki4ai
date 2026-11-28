"""Testy referenčného adaptéra harnessu (WIKI4AI-223) — bez siete.

Žiadne skutočné HTTP nikam: `CoordinationClient` je vstrúknutá záznamová trieda a
`urllib.request.urlopen` je mocknutý navyše, aby test spadol, ak by sa niečo
omylom dostalo na sieť. Testy teda tvrdia to isté, čo tvrdí adaptér:

  * tvar tela je kontrakt — chýbajúce pole zastaví adaptér SKÔR, než volá,
  * `--dry-run` nemá žiadny vedľajší účinok,
  * `wait-answer` nájde rozhodnutie, ktoré menuje MOJU žiadosť, a cudzie ignoruje,
  * sessionRef sa nastavuje PUTom, nie telom heartbeatu,
  * rozhodnutie o žiadosti sa píše dverami pre human actora, nie rukou.
"""

from __future__ import annotations

import importlib.util
import io
import json
import urllib.error
import urllib.request
from pathlib import Path

import pytest

ADAPTER_DIR = Path(__file__).resolve().parents[1]

# Adaptér sa načítava zo súboru pod unikátnym menom, nie `import adapter`, a tento
# súbor sa volá `test_harness_adapter.py`, nie `test_adapter.py`. Dôvod nie je
# kozmetický: `adapters/resource-actions/tests/` má test s rovnakým basenameom,
# vkladá svoj adresár do `sys.path` a robí `import adapter`. Keby sa obe sady
# zhromaždili v jednom behu — čo je presne to, ako sa raz pridá do CI
# (`pytest adapters`) — pytest by sa zrútil pri zbieraní a `sys.modules["adapter"]`
# by patril tej druhej implementácii. Adaptér meniť nemôžem, takže si táto sada
# drží vlastné meno modulu a vlastnú cestu k súboru.
_spec = importlib.util.spec_from_file_location(
    "wiki4ai_harness_adapter", ADAPTER_DIR / "adapter.py")
adapter = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(adapter)


# ── doubles ──────────────────────────────────────────────────────────────────

class FakeClient:
    """Záznam volaní tenkého klienta. Žiadna sieť, žiadny token."""

    def __init__(self, base_url=None, token=None, **_kwargs):
        self.base_url = base_url
        self.token = token
        self.calls: list[tuple] = []
        self.comments_pages: list[dict] = []
        self.next_comment_id = 4242
        self.saved_event = {"id": 77, "eventType": "context_usage", "pct": 87}
        self.decision_view = {"approvalStatus": "approved", "decisionCommentId": 999}

    # actors
    def actor_heartbeat(self, actor_id, body=None):
        self.calls.append(("heartbeat", actor_id, body))
        return None

    def actor_update(self, actor_id, body):
        self.calls.append(("actor_update", actor_id, body))
        return {"id": actor_id, **(body or {})}

    def actor_event_report(self, actor_id, body=None):
        self.calls.append(("event", actor_id, body))
        return self.saved_event

    # work items
    def workitem_comment(self, item_id, body):
        self.calls.append(("comment", item_id, body))
        self.next_comment_id += 1
        return {"id": self.next_comment_id, "kind": body.get("kind"),
                "payload": body.get("payload")}

    def workitem_approval_decision(self, item_id, request_id, body):
        self.calls.append(("approval_decision", item_id, request_id, body))
        return self.decision_view

    def _call(self, method, path, body=None, accept=None):
        """Cesta, po ktorej adaptér číta stránky komentárov — tá istá, čo používa klient."""
        self.calls.append(("GET", path))
        query = path.split("?")[1] if "?" in path else ""
        page = 0
        for part in query.split("&"):
            if part.startswith("page="):
                page = int(part[len("page="):])
        if page >= len(self.comments_pages):
            return {"content": [], "last": True, "number": page}
        return self.comments_pages[page]


CREATED: list = []


@pytest.fixture
def client(monkeypatch):
    """Jeden záznamový klient na test + uzavreté dvere do sveta.

    `urlopen` je mocknutý na výnimku: test, ktorý sa omylem dostane na sieť,
    nepadá ticho — padá s vetou, ktorá hovorí, čo sa nemalo stať.
    """
    CREATED.clear()

    def forbidden_urlopen(*args, **kwargs):
        raise AssertionError("test touched the network")

    shared = FakeClient()

    def factory(base_url=None, token=None, **kwargs):
        CREATED.append(True)
        return shared

    monkeypatch.setattr(urllib.request, "urlopen", forbidden_urlopen)
    monkeypatch.setattr(adapter, "CoordinationClient", factory)
    monkeypatch.setattr(adapter, "_sleep", lambda seconds: None)
    return shared


def calls_of(client: FakeClient, name: str) -> list:
    return [c for c in client.calls if c[0] == name]


BASE = ["--base-url", "http://wiki.invalid/api", "--token", "w4a_test"]

APPROVAL_FLAGS = [
    ("--host", "gpu-box-01"),
    ("--command", "apt-get install -y cowsay"),
    ("--reason", "ukážka v README"),
    ("--risk", "nainštaluje balík navyše"),
    ("--rollback", "apt-get remove -y cowsay"),
    ("--verification", "cowsay hot"),
]


def approval_args(skip: str | None = None) -> list:
    args = ["ask-approval", "--item", "6"]
    for flag, value in APPROVAL_FLAGS:
        if flag == skip:
            continue
        args += [flag, value]
    return args


# ── heartbeat ────────────────────────────────────────────────────────────────

def test_heartbeat_sends_status_and_note(client):
    assert adapter.main(["heartbeat", "--actor", "2", "--status", "working",
                         "--note", "bežím", *BASE]) == adapter.EXIT_OK
    call = calls_of(client, "heartbeat")[0]
    assert call[1] == 2
    assert call[2] == {"status": "working", "note": "bežím"}


def test_heartbeat_running_is_stored_as_working(client):
    """Dva harnessy s rôznym slovom sa musia zhodnúť — alias je kanonizovaný."""
    adapter.main(["heartbeat", "--actor", "2", "--status", "running", *BASE])
    assert calls_of(client, "heartbeat")[0][2] == {"status": "working"}


def test_heartbeat_rejects_a_status_the_database_refuses(client):
    """'offline' nepustí CHECK z V17. Adaptér to povie skôr, než minie request."""
    assert adapter.main(["heartbeat", "--actor", "2", "--status", "offline",
                         *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


def test_session_ref_goes_through_put_not_the_heartbeat_body(client):
    """Heartbeat sessionRef validuje, ale neukladá — kto ju chce, musí volať PUT."""
    assert adapter.main(["heartbeat", "--actor", "2", "--status", "idle",
                         "--session-ref", "sess-2026-11-23", *BASE]) == adapter.EXIT_OK
    assert calls_of(client, "heartbeat")[0][2] == {"status": "idle"}
    assert calls_of(client, "actor_update")[0][2] == {"sessionRef": "sess-2026-11-23"}


def test_heartbeat_note_over_the_limit_is_refused_before_the_call(client):
    assert adapter.main(["heartbeat", "--actor", "2", "--note", "x" * 257,
                         *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


# ── hlásenie zdravia ─────────────────────────────────────────────────────────

def test_event_sends_event_type_and_pct(client):
    assert adapter.main(["event", "--actor", "2", "--type", "context_usage",
                         "--pct", "87", *BASE]) == adapter.EXIT_OK
    assert calls_of(client, "event")[0][2] == {"eventType": "context_usage", "pct": 87}


def test_context_usage_without_pct_fails_before_any_call(client):
    """Chýbajúce pct je 400 od servera. Adaptér to vie vopred a nevolá vôbec."""
    assert adapter.main(["event", "--actor", "2", "--type", "context_usage",
                         *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


def test_unknown_event_type_is_refused_before_any_call(client):
    assert adapter.main(["event", "--actor", "2", "--type", "context_overflow",
                         *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


def test_pct_out_of_range_is_refused_before_any_call(client):
    assert adapter.main(["event", "--actor", "2", "--type", "context_usage",
                         "--pct", "150", *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


def test_event_carries_detail_and_session_ref(client):
    adapter.main(["event", "--actor", "2", "--type", "compaction_failed",
                  "--detail", "compact 2/3 failed", "--session-ref", "sess-1", *BASE])
    assert calls_of(client, "event")[0][2] == {
        "eventType": "compaction_failed", "detail": "compact 2/3 failed",
        "sessionRef": "sess-1"}


# ── pending decisions: žiadosť ───────────────────────────────────────────────

def test_ask_approval_sends_all_six_fields(client):
    assert adapter.main(approval_args() + BASE) == adapter.EXIT_OK
    call = calls_of(client, "comment")[0]
    assert call[1] == 6
    body = call[2]
    assert body["kind"] == "approval_request"
    assert body["body"]
    assert set(body["payload"]) == {"host", "command", "reason", "risk", "rollback",
                                    "verification"}


def test_ask_approval_command_flag_is_not_the_subcommand_name(client):
    """`--command` a meno subpríkazu zdieľajú menovný priestor — nesmú sa zraziť.

    `ask-approval` má flag `--command`. Keby subparsers mali `dest="command"`,
    argparse by obidve hodnoty uložil pod jedno meno a dispatch by závisel od
    poradia, v akom sa menovný priestor plní. Adaptér preto dest subparsers volá
    `_subcommand` a táto testovia tvrdí, že sa k payload dostal command harnessu.
    """
    assert adapter.main(approval_args() + BASE) == adapter.EXIT_OK
    payload = calls_of(client, "comment")[0][2]["payload"]
    assert payload["command"] == "apt-get install -y cowsay"
    assert payload["command"] != "ask-approval"


@pytest.mark.parametrize("missing", ["--host", "--command", "--reason", "--risk",
                                     "--rollback", "--verification"])
def test_ask_approval_missing_field_never_reaches_the_network(client, missing):
    """Šesť polí je kontrakt kindu; piate chýbajúce nie je skrátená veta, je to 422."""
    assert adapter.main(approval_args(skip=missing) + BASE) == adapter.EXIT_INVALID
    assert CREATED == []


def test_ask_approval_optional_patch_and_deadline_are_kept(client):
    adapter.main(approval_args() + ["--patch", "diff -u", "--deadline", "2026-11-23",
                                    *BASE])
    payload = calls_of(client, "comment")[0][2]["payload"]
    assert payload["patch"] == "diff -u"
    assert payload["deadline"] == "2026-11-23"


def test_ask_approval_bad_deadline_is_refused_before_the_call(client):
    assert adapter.main(approval_args() + ["--deadline", "zajtra", *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


# ── pending decisions: otázka ────────────────────────────────────────────────

def test_ask_question_sends_the_three_contract_fields(client):
    assert adapter.main(["ask-question", "--item", "6", "--text", "Mám pustiť reboot?",
                         "--deadline", "2026-11-23T10:00:00Z", "--default", "nepusti",
                         "--blocking", *BASE]) == adapter.EXIT_OK
    body = calls_of(client, "comment")[0][2]
    assert body["kind"] == "question"
    assert body["payload"] == {"blocking": True, "deadline": "2026-11-23T10:00:00Z",
                               "default_if_no_answer": "nepusti"}


def test_question_without_deadline_or_default_is_not_a_question(client):
    """Bez termínu a fallbacku je to blocker s inými dôsledkami — adaptér to odmietne."""
    with pytest.raises(SystemExit) as raised:
        adapter.main(["ask-question", "--item", "6", "--text", "Reboot?", *BASE])
    assert raised.value.code == 2
    assert CREATED == []


def test_question_with_a_non_iso_deadline_is_refused_before_the_call(client):
    assert adapter.main(["ask-question", "--item", "6", "--text", "Reboot?",
                         "--deadline", "3 days", "--default", "nepusti",
                         *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


# ── pending decisions: odpoveď ───────────────────────────────────────────────

def _decision(comment_id, request_id, outcome="approved", **extra):
    return {"id": comment_id, "kind": "decision",
            "payload": {"approval_request_comment_id": request_id,
                        "approval_outcome": outcome, "what": "schválené",
                        "why": "nízke riziko", **extra}}


def test_wait_answer_finds_the_decision_that_names_my_request(client, capsys):
    client.comments_pages = [{"content": [
        {"id": 10, "kind": "approval_request", "payload": {"host": "gpu-box-01"}},
        _decision(11, 999),          # cudzia žiadosť — ignorovať
        _decision(12, 4243),         # MOJA žiadosť
    ], "last": True, "number": 0}]
    assert adapter.main(["wait-answer", "--item", "6", "--request-comment", "4243",
                         "--timeout", "0", *BASE]) == adapter.EXIT_OK
    found = json.loads(capsys.readouterr().out)
    assert found["id"] == 12
    assert found["payload"]["approval_outcome"] == "approved"


def test_wait_answer_ignores_someone_elses_decision(client):
    client.comments_pages = [{"content": [_decision(11, 999)], "last": True, "number": 0}]
    assert adapter.main(["wait-answer", "--item", "6", "--request-comment", "4243",
                         "--timeout", "0", *BASE]) == adapter.EXIT_INVALID


def test_wait_answer_pages_until_the_last_page(client):
    """Read je stránkovaný ASC — odpoveď je na poslednej stránke, nie na prvej."""
    client.comments_pages = [
        {"content": [{"id": 1, "kind": "status", "payload": {}}], "last": False, "number": 0},
        {"content": [_decision(12, 4243)], "last": True, "number": 1},
    ]
    assert adapter.main(["wait-answer", "--item", "6", "--request-comment", "4243",
                         "--timeout", "0", *BASE]) == adapter.EXIT_OK
    assert len(calls_of(client, "GET")) == 2


def test_wait_answer_takes_an_auto_resolved_decision_the_same_way(client, capsys):
    """Politika rozhodla sama (WIKI4AI-238) — je to tá istá odpoveď, len iný autor."""
    client.comments_pages = [{"content": [
        _decision(13, 4243, "denied", auto_resolved=True, policy_rule="deny: rm -rf *"),
    ], "last": True, "number": 0}]
    assert adapter.main(["wait-answer", "--item", "6", "--request-comment", "4243",
                         "--timeout", "0", *BASE]) == adapter.EXIT_OK
    payload = json.loads(capsys.readouterr().out)["payload"]
    assert payload["auto_resolved"] is True
    assert payload["policy_rule"].startswith("deny:")


def test_wait_answer_accepts_an_answer_to_a_question(client):
    """Druhý kľúč, druhé čakanie: answers_question_id (WIKI4AI-246)."""
    client.comments_pages = [{"content": [
        {"id": 20, "kind": "decision",
         "payload": {"answers_question_id": 4243, "what": "nepusti", "why": "riziko",
                     "applies_to": "item 6"}},
    ], "last": True, "number": 0}]
    assert adapter.main(["wait-answer", "--item", "6", "--request-comment", "4243",
                         "--timeout", "0", *BASE]) == adapter.EXIT_OK


def test_wait_answer_timeout_is_exit_2(client):
    client.comments_pages = [{"content": [], "last": True, "number": 0}]
    assert adapter.main(["wait-answer", "--item", "6", "--request-comment", "4243",
                         "--timeout", "0", "--interval", "0", *BASE]) == adapter.EXIT_INVALID


# ── rozhodnutie dverami pre human actora ─────────────────────────────────────

def test_decide_uses_the_approval_door_not_hand_written_payload(client):
    """Kľúče approval_request_comment_id/approval_outcome píše len tento door (422 inak)."""
    assert adapter.main(["decide", "--item", "6", "--request", "4243",
                         "--decision", "approve", "--reason", "nízke riziko",
                         *BASE]) == adapter.EXIT_OK
    call = calls_of(client, "approval_decision")[0]
    assert call[1] == 6 and call[2] == 4243
    assert call[3] == {"decision": "approve", "reason": "nízke riziko"}
    assert calls_of(client, "comment") == []


def test_decide_without_a_reason_is_refused_before_the_call(client):
    assert adapter.main(["decide", "--item", "6", "--request", "4243",
                         "--decision", "approve", "--reason", "   ",
                         *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []


# ── handoff ──────────────────────────────────────────────────────────────────

def test_handoff_payload_is_to_handle_and_context(client):
    assert adapter.main(["handoff", "--item", "6", "--to", "dsh219-3082-manager",
                         "--context", "predávam reláciu", *BASE]) == adapter.EXIT_OK
    body = calls_of(client, "comment")[0][2]
    assert body["kind"] == "handoff"
    assert body["payload"] == {"to_handle": "dsh219-3082-manager",
                               "context": "predávam reláciu"}
    assert body["body"] == "predávam reláciu"


def test_handoff_checkpoint_must_state_what_is_left(client, tmp_path):
    """`remaining` je povinné: handoff, v ktorom sa stratilo, je tá porucha, ktorú karta končí."""
    bad = tmp_path / "checkpoint.json"
    bad.write_text(json.dumps({"goal": "223", "done": ["heartbeat"]}), encoding="utf-8")
    assert adapter.main(["handoff", "--item", "6", "--to", "x", "--context", "c",
                         "--checkpoint", str(bad), *BASE]) == adapter.EXIT_INVALID
    assert CREATED == []

    good = tmp_path / "checkpoint.json"
    good.write_text(json.dumps({"goal": "223", "done": ["heartbeat"],
                                "remaining": ["README"], "next": "testy"}),
                    encoding="utf-8")
    assert adapter.main(["handoff", "--item", "6", "--to", "x", "--context", "c",
                         "--checkpoint", str(good), *BASE]) == adapter.EXIT_OK
    payload = calls_of(client, "comment")[-1][2]["payload"]
    assert payload["checkpoint"]["remaining"] == ["README"]


# ── dry-run ──────────────────────────────────────────────────────────────────

DRY_RUN_CASES = [
    ["heartbeat", "--actor", "2", "--status", "working", "--session-ref", "sess-1"],
    ["event", "--actor", "2", "--type", "context_usage", "--pct", "87"],
    approval_args(),
    ["ask-question", "--item", "6", "--text", "Reboot?", "--deadline", "2026-11-23",
     "--default", "nepusti"],
    ["wait-answer", "--item", "6", "--request-comment", "4243"],
    ["decide", "--item", "6", "--request", "4243", "--decision", "deny",
     "--reason", "príliš rizikové"],
    ["handoff", "--item", "6", "--to", "x", "--context", "c"],
]


@pytest.mark.parametrize("argv", DRY_RUN_CASES)
def test_dry_run_sends_nothing_and_exits_zero(argv, client, capsys):
    """`--dry-run` je to, čo umožňuje vyskúšať adaptér bez toho, aby niečo spôsobil."""
    assert adapter.main(argv + ["--dry-run"] + BASE) == adapter.EXIT_OK
    assert CREATED == [], "dry-run vytvoril klienta"
    assert client.calls == [], "dry-run niečo poslal"
    out = capsys.readouterr().out
    assert "[dry-run]" in out
    assert "nič neposlané" in out


def test_dry_run_prints_the_body_it_would_send(capsys):
    """Vypíše sa presne to telo, ktoré by odišlo — inak je suchý beh len dekorácia."""
    adapter.main(approval_args() + ["--dry-run"] + BASE)
    out = capsys.readouterr().out
    assert "POST /api/v1/work-items/6/comments" in out
    printed = json.loads(out.split("\n", 1)[1].rsplit("dry-run", 1)[0])
    assert printed["payload"]["rollback"] == "apt-get remove -y cowsay"


# ── chyby API ────────────────────────────────────────────────────────────────

def test_http_error_is_exit_1(monkeypatch):
    class Raising(FakeClient):
        def actor_heartbeat(self, actor_id, body=None):
            raise urllib.error.HTTPError("http://wiki.invalid/api", 403, "Forbidden",
                                         {}, io.BytesIO(b"Actor nevlastnis"))

    monkeypatch.setattr(urllib.request, "urlopen",
                        lambda *a, **k: (_ for _ in ()).throw(AssertionError("network")))
    monkeypatch.setattr(adapter, "CoordinationClient", Raising)
    monkeypatch.setattr(adapter, "_sleep", lambda seconds: None)
    assert adapter.main(["heartbeat", "--actor", "2", *BASE]) == adapter.EXIT_API_ERROR


def test_missing_token_is_exit_1(monkeypatch):
    """Konfigurácia, ktorá sa ukáže až pri transporte, je tiež chyba API — nie zlý vstup."""
    class NoToken(FakeClient):
        def actor_heartbeat(self, actor_id, body=None):
            raise RuntimeError("no token: set WIKI4AI_TOKEN or pass token= to the client")

    monkeypatch.setattr(urllib.request, "urlopen",
                        lambda *a, **k: (_ for _ in ()).throw(AssertionError("network")))
    monkeypatch.setattr(adapter, "CoordinationClient", NoToken)
    monkeypatch.setattr(adapter, "_sleep", lambda seconds: None)
    assert adapter.main(["heartbeat", "--actor", "2", "--base-url",
                         "http://wiki.invalid/api"]) == adapter.EXIT_API_ERROR


# ── help ─────────────────────────────────────────────────────────────────────

def test_help_names_the_subcommands_and_the_point(capsys):
    with pytest.raises(SystemExit) as raised:
        adapter.main(["--help"])
    assert raised.value.code == 0
    out = capsys.readouterr().out
    for name in ("heartbeat", "event", "ask-approval", "ask-question", "wait-answer",
                 "decide", "handoff"):
        assert name in out
    assert "WIKI4AI-223" in out

"""Testy referenčného adaptéra (WIKI4AI-251 časť E) — bez siete.

Žiadne skutočné spojenie nikam: `socket`, `subprocess` a `urllib.request.urlopen` sú
mocknuté a `CoordinationClient` je falošná trieda záznamu. Testy teda bežia v CI jobe,
ktorý nemá prístup na žiadny hostiteľ — a práve preto musia tvrdiť to isté, čo tvrdí
adaptér: že reťazec z DB neskončí v shelli, že `--dry-run` nemá žiadny vedľajší účinok
a že tá istá hranica sa nevykoná dvakrát.
"""

from __future__ import annotations

import json
import sys
import urllib.error
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

ADAPTER_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ADAPTER_DIR))

import adapter  # noqa: E402


# ── doubles ──────────────────────────────────────────────────────────────────

class FakeSocket:
    """Záznam UDP odoslaní. Žiadny paket neodíde zo stroja."""

    instances = []

    def __init__(self, family, type_):
        self.family = family
        self.type = type_
        self.options = []
        self.sent = []
        self.closed = False

    def setsockopt(self, level, option, value):
        self.options.append((level, option, value))

    def sendto(self, data, address):
        self.sent.append((data, address))
        return len(data)

    def close(self):
        self.closed = True

    def __enter__(self):
        FakeSocket.instances.append(self)
        return self

    def __exit__(self, *exc):
        self.closed = True
        return False


class FakeCompleted:
    def __init__(self, returncode=0, stdout="", stderr=""):
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


class FakeClient:
    """Záznam volaní tenkého klienta. Žiadna sieť, žiadny token.

    `since_calls` zbiera spodné medzníky, ktoré adaptér poslal — WIKI4AI-257 sa nedá
    overiť bez nich, lebo rozdiel medzi „nič nebolo na čas“ a „hranica sa nedostala
    do pásma“ je práve v tom, odkiaľ sa pýta.
    """

    def __init__(self, due=None, raise_on_due=None):
        self._due = due if due is not None else {"actions": []}
        self._raise_on_due = raise_on_due
        self.reports = []
        self.since_calls = []

    def resource_due_actions(self, now=None, since=None):
        self.since_calls.append(since)
        if self._raise_on_due is not None:
            raise self._raise_on_due
        return self._due

    def resource_action_result_post(self, key, body):
        self.reports.append((key, body))
        return {"id": len(self.reports)}


@pytest.fixture
def no_network(monkeypatch, tmp_path):
    """Uzavrie všetky tri dvere do sveta a presmeruje state aj allowlist do dočasného
    adresára. Test, ktorý tu niečo omylem urobí, padá — nie je mu to prepustené."""
    FakeSocket.instances = []
    calls = {"subprocess": [], "urlopen": []}

    def fake_socket(family, type_):
        return FakeSocket(family, type_)

    def fake_run(argv, **kwargs):
        calls["subprocess"].append((argv, kwargs))
        return FakeCompleted()

    def fake_urlopen(request, timeout=None):
        calls["urlopen"].append((request, timeout))

        class Response:
            status = 204

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

        return Response()

    monkeypatch.setattr(adapter.socket, "socket", fake_socket)
    monkeypatch.setattr(adapter.subprocess, "run", fake_run)
    monkeypatch.setattr(adapter.urllib.request, "urlopen", fake_urlopen)

    state_path = tmp_path / "state.json"
    allowlist_path = tmp_path / "allowlist.json"
    monkeypatch.setattr(adapter, "STATE_PATH", state_path)
    monkeypatch.setattr(adapter, "ALLOWLIST_PATH", allowlist_path)
    return calls


@pytest.fixture
def allowlist_file():
    def write(mapping):
        adapter.ALLOWLIST_PATH.write_text(json.dumps(mapping), encoding="utf-8")
    return write


def due(*rows):
    return {"now": "2026-11-23T06:00:00", "windowMinutes": 2, "actions": list(rows)}


def wol_row(resource="demo-pc-207", at="2026-11-23T06:00:00Z", mac="aa:bb:cc:dd:ee:ff"):
    return {"resourceKey": resource, "action": "on_start", "kind": "wol",
            "payload": {"mac": mac}, "at": at[:-1], "atUtc": at, "source": "schedule",
            "note": None}


def command_row(resource="demo-pc-207", at="2026-11-23T20:30:00Z", cmd="night-off",
                host="herne-207"):
    return {"resourceKey": resource, "action": "on_stop", "kind": "command",
            "payload": {"host": host, "cmd": cmd}, "at": at[:-1], "atUtc": at,
            "source": "schedule", "note": None}


def webhook_row(resource="demo-pc-207", at="2026-11-23T20:30:00Z",
                url="https://keeper.local/night-off"):
    return {"resourceKey": resource, "action": "on_stop", "kind": "webhook",
            "payload": {"url": url}, "at": at[:-1], "atUtc": at, "source": "schedule",
            "note": None}


def run(monkeypatch, client_factory, *argv):
    monkeypatch.setattr(adapter, "CoordinationClient", client_factory)
    return adapter.main(["run-once", *argv])


# ── magic packet ─────────────────────────────────────────────────────────────

def test_magic_packet_is_six_ff_then_the_mac_sixteen_times():
    packet = adapter.magic_packet("AA:BB:CC:DD:EE:FF")
    assert packet == b"\xff" * 6 + bytes.fromhex("AABBCCDDEEFF") * 16
    assert len(packet) == 102


def test_magic_packet_refuses_a_mac_that_is_not_a_mac():
    for bad in ("", "nope", "aa-bb-cc-dd-ee-ff", "AABBCCDDEEFF"):
        with pytest.raises(ValueError):
            adapter.magic_packet(bad)


def test_wol_broadcasts_on_ports_9_and_7(no_network, monkeypatch):
    """Dva porty, jedna broadcast adresa, SO_BROADCAST zapnutý.

    Porty 7 (echo) a 9 (discard) sú obe tradované pre WoL a NIC rôznych výrobcov
    reagujú rôzne — jeden port je mincovňa, preto adaptér posiela na oba.
    """
    client = FakeClient(due=due(wol_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_OK

    assert len(FakeSocket.instances) == 1
    sock = FakeSocket.instances[0]
    assert sock.family == adapter.socket.AF_INET
    assert sock.type == adapter.socket.SOCK_DGRAM
    assert (adapter.socket.SOL_SOCKET, adapter.socket.SO_BROADCAST, 1) in sock.options
    ports = sorted(port for _, (_, port) in sock.sent)
    assert ports == [7, 9]
    assert {addr for _, (addr, _) in sock.sent} == {"255.255.255.255"}
    assert all(data == adapter.magic_packet("aa:bb:cc:dd:ee:ff") for data, _ in sock.sent)
    assert sock.closed is True

    assert client.reports[0][1]["status"] == "ok"


def test_wol_with_a_broken_mac_reports_failed_and_opens_no_socket(no_network, monkeypatch):
    client = FakeClient(due=due(wol_row(mac="not-a-mac")))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_FAILED_SOMETHING
    assert FakeSocket.instances == []
    assert client.reports[0][1]["status"] == "failed"


# ── allowlist: reťazec z DB nie je príkaz ────────────────────────────────────

def test_allowlisted_command_runs_as_argv_without_a_shell(no_network, allowlist_file,
                                                          monkeypatch):
    """Jediný argv prvok, `shell=False`. Hodnota z DB je kľúč, nie príkaz."""
    allowlist_file({"night-off": "/usr/local/sbin/night-off.sh"})
    client = FakeClient(due=due(command_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_OK

    argv, kwargs = no_network["subprocess"][0]
    assert argv == ["/usr/local/sbin/night-off.sh"]
    assert kwargs["shell"] is False
    assert client.reports[0][1]["status"] == "ok"
    assert client.reports[0][1]["kind"] == "command"


def test_command_outside_the_allowlist_is_refused_and_never_spawned(no_network,
                                                                    allowlist_file,
                                                                    monkeypatch):
    """Meno nie je v allowliste → `skipped_allowlist`, a subprocess sa vôbec nevolá.

    Prázdny allowlist je bezpečný default: hostiteľ, ktorý nič nemenuje, nespustí nič.
    """
    allowlist_file({})
    client = FakeClient(due=due(command_row(cmd="night-off")))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    # odmietnutie nie je zlyhanie — je to bezpečnostné rozhodnutie hostiteľa
    assert code == adapter.EXIT_OK
    assert no_network["subprocess"] == []
    body = client.reports[0][1]
    assert body["status"] == "skipped_allowlist"
    assert "night-off" in body["detail"]


def test_a_command_string_from_the_db_never_reaches_a_shell(no_network, allowlist_file,
                                                            monkeypatch):
    """`night-off; rm -rf /` nie je meno — nedostane sa ani k subprocess, ani do shellu.

    Toto je ten útok, ktorý allowlist uzatvára: aj keby niekto zapísal do wiki čokoľvek,
    hostiteľ spustí iba to, čo sám nemenuje.
    """
    allowlist_file({"night-off": "/usr/local/sbin/night-off.sh"})
    client = FakeClient(due=due(command_row(cmd="night-off; rm -rf /")))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_OK
    assert no_network["subprocess"] == []
    assert client.reports[0][1]["status"] == "skipped_allowlist"


def test_a_failing_allowlisted_command_is_reported_failed(no_network, allowlist_file,
                                                          monkeypatch):
    allowlist_file({"night-off": "/usr/local/sbin/night-off.sh"})

    def failing(argv, **kwargs):
        return FakeCompleted(returncode=3, stderr="poweroff: not permitted")

    monkeypatch.setattr(adapter.subprocess, "run", failing)
    client = FakeClient(due=due(command_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_FAILED_SOMETHING
    body = client.reports[0][1]
    assert body["status"] == "failed"
    assert "exited 3" in body["detail"]


def test_a_broken_allowlist_is_a_loud_failure_not_a_silent_empty_one(no_network,
                                                                     monkeypatch):
    """Pokazený allowlist → hostiteľ odmieta všetko A beh sa hlási ako chybný (exit 1).

    Ticho prečítať pokazený súbor ako prázdny by znamenalo hostiteľa, ktorý odmieta
    všetky príkazy a tvári sa, že je v poriadku.
    """
    adapter.ALLOWLIST_PATH.write_text("{not json", encoding="utf-8")
    client = FakeClient(due=due(command_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_FAILED_SOMETHING
    assert no_network["subprocess"] == []
    assert client.reports[0][1]["status"] == "skipped_allowlist"


# ── webhook ──────────────────────────────────────────────────────────────────

def test_webhook_posts_json_with_the_status(no_network, monkeypatch):
    client = FakeClient(due=due(webhook_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_OK

    request, _timeout = no_network["urlopen"][0]
    assert request.get_method() == "POST"
    assert request.full_url == "https://keeper.local/night-off"
    assert request.get_header("Content-type") == "application/json"
    body = json.loads(request.data.decode("utf-8"))
    assert body["resourceKey"] == "demo-pc-207"
    assert body["action"] == "on_stop"
    assert body["kind"] == "webhook"
    assert body["at"] == "2026-11-23T20:30:00Z"
    assert client.reports[0][1]["status"] == "ok"


def test_webhook_url_that_is_not_http_is_refused_before_any_request(no_network,
                                                                    monkeypatch):
    """`file:///etc/passwd` nie je webhook — adaptér neposkytuje čitateľa súborov."""
    client = FakeClient(due=due(webhook_row(url="file:///etc/passwd")))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_FAILED_SOMETHING
    assert no_network["urlopen"] == []
    assert client.reports[0][1]["status"] == "failed"


def test_an_unreachable_webhook_fails_the_action_but_still_reports(no_network,
                                                                   monkeypatch):
    """Cudzí webhook nedostupný ≠ wiki nedostupné: report sa pošle a exit je 1."""

    def unreachable(request, timeout=None):
        raise urllib.error.URLError("connection refused")

    monkeypatch.setattr(adapter.urllib.request, "urlopen", unreachable)
    client = FakeClient(due=due(webhook_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    assert code == adapter.EXIT_FAILED_SOMETHING
    assert len(client.reports) == 1
    assert client.reports[0][1]["status"] == "failed"


# ── dry-run ──────────────────────────────────────────────────────────────────

def test_dry_run_touches_nothing(no_network, allowlist_file, monkeypatch, capsys):
    """Žiadny socket, žiadny proces, žiadny POST, žiadny state.json.

    `--dry-run` je príkaz, ktorý operátor spustí na produkčnom hostiteľovi, aby si
    overil, čo by sa stalo. Ak by pri tom niečo urobil, bol by to najdrahší bug
    v tomto súbore.
    """
    allowlist_file({"night-off": "/usr/local/sbin/night-off.sh"})
    client = FakeClient(due=due(wol_row(), command_row(), webhook_row()))
    code = run(monkeypatch, lambda: client, "--resource", "demo-pc-207", "--dry-run")
    assert code == adapter.EXIT_OK

    assert FakeSocket.instances == []
    assert no_network["subprocess"] == []
    assert no_network["urlopen"] == []
    assert client.reports == []
    assert not adapter.STATE_PATH.exists()

    printed = capsys.readouterr().out
    assert "dry-run" in printed
    assert "magic packet" in printed


# ── dedup ────────────────────────────────────────────────────────────────────

def test_the_same_boundary_is_not_performed_twice(no_network, monkeypatch):
    """Timer po 5 minútach, okno ±2 minúty → hranica sa vidí dvakrát.

    Prvý beh akciu vykoná a zapíše `at` do state.json. Druhý beh ju nájde, nevykoná
    ju a nahlási `skipped_duplicate` — a práve tento druhý riadok je v logu dôkaz,
    že dedup funguje.
    """
    client = FakeClient(due=due(wol_row()))
    assert run(monkeypatch, lambda: client, "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert len(FakeSocket.instances) == 1
    assert client.reports[0][1]["status"] == "ok"

    state = json.loads(adapter.STATE_PATH.read_text(encoding="utf-8"))
    assert state["demo-pc-207|on_start"] == "2026-11-23T06:00:00Z"

    second = FakeClient(due=due(wol_row()))
    assert run(monkeypatch, lambda: second,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert len(FakeSocket.instances) == 1, "druhý beh musel neposlať žiadny paket"
    assert second.reports[0][1]["status"] == "skipped_duplicate"


def test_a_different_boundary_is_performed_again(no_network, monkeypatch):
    """Dedup je po hraniciach, nie po zdroji: zajtra 07:00 je iná hranica."""
    client = FakeClient(due=due(wol_row()))
    run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    tomorrow = wol_row(at="2026-11-24T06:00:00Z")
    second = FakeClient(due=due(tomorrow))
    assert run(monkeypatch, lambda: second,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert len(FakeSocket.instances) == 2
    assert second.reports[0][1]["status"] == "ok"


def test_a_failed_boundary_is_not_retried_every_five_minutes(no_network, monkeypatch):
    """State zaznamenáva hranicu ako *videnú*, nie ako *úspešnú*.

    WoL bez odpovede a WoL, ktorý fungoval, vyzerajú z pohľadu adaptéra rovnako.
    Opakovať akciu každých 5 minút je vedľajší účinok, ktorý adaptér nerobí — zlyhanie
    sa nahlási a operátor koná.
    """
    def broken_socket(family, type_):
        raise OSError("network unreachable")

    monkeypatch.setattr(adapter.socket, "socket", broken_socket)
    client = FakeClient(due=due(wol_row()))
    assert run(monkeypatch, lambda: client,
               "--resource", "demo-pc-207") == adapter.EXIT_FAILED_SOMETHING
    assert client.reports[0][1]["status"] == "failed"

    second = FakeClient(due=due(wol_row()))
    assert run(monkeypatch, lambda: second,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert second.reports[0][1]["status"] == "skipped_duplicate"


def test_state_is_not_written_by_dry_run(no_network, monkeypatch):
    client = FakeClient(due=due(wol_row()))
    run(monkeypatch, lambda: client, "--resource", "demo-pc-207", "--dry-run")
    assert not adapter.STATE_PATH.exists()


# ── report shape, filtering, exit codes ──────────────────────────────────────

def test_report_body_is_the_cards_vocabulary(no_network, monkeypatch):
    """Telo reportu má action/kind/at/status (+ adapter), slovník due-actions.

    `at` sa posiela v tvare `atUtc` s explicitnou zónou — identita udalosti je hranica,
    nie lokálny čas adaptéra.
    """
    client = FakeClient(due=due(wol_row()))
    monkeypatch.setenv("WIKI4AI_ADAPTER_ID", "mac-mini")
    run(monkeypatch, lambda: client, "--resource", "demo-pc-207")

    key, body = client.reports[0]
    assert key == "demo-pc-207"
    assert set(body) == {"action", "kind", "at", "status", "detail", "adapter"}
    assert body["action"] == "on_start"
    assert body["kind"] == "wol"
    assert body["at"] == "2026-11-23T06:00:00Z"
    assert body["status"] == "ok"
    assert body["adapter"] == "mac-mini"


def test_detail_is_clipped_to_the_backends_limit(no_network, monkeypatch):
    """Backend stropuje detail na 500 znakov (VARCHAR(500)). Skracuje adaptér, nie 400."""
    monkeypatch.setattr(adapter, "MAX_DETAIL", 20)

    def failing(argv, **kwargs):
        return FakeCompleted(returncode=1, stderr="x" * 400)

    monkeypatch.setattr(adapter.subprocess, "run", failing)
    adapter.ALLOWLIST_PATH.write_text(json.dumps({"night-off": "/bin/true"}),
                                      encoding="utf-8")
    client = FakeClient(due=due(command_row()))
    run(monkeypatch, lambda: client, "--resource", "demo-pc-207")
    detail = client.reports[0][1]["detail"]
    assert len(detail) <= 20
    assert detail.endswith("…")


def test_only_the_requested_resource_is_handled(no_network, monkeypatch):
    """due-actions vracia všetky zdroje; adaptér patrí na jeden."""
    client = FakeClient(due=due(
        wol_row(resource="jiny-zdroj"),
        wol_row(resource="demo-pc-207"),
    ))
    assert run(monkeypatch, lambda: client,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert len(FakeSocket.instances) == 1
    assert [key for key, _ in client.reports] == ["demo-pc-207"]


def test_unreachable_wiki_exits_2(no_network, monkeypatch):
    """Chyba pripojenia je vlastná exitová cesta — cron to musí rozlíšiť od zlyhania."""
    client = FakeClient(raise_on_due=urllib.error.URLError("no route to host"))
    assert run(monkeypatch, lambda: client,
               "--resource", "demo-pc-207") == adapter.EXIT_CONNECTION
    assert FakeSocket.instances == []


def test_missing_token_exits_2(no_network, monkeypatch):
    client = FakeClient(raise_on_due=RuntimeError("no token: set WIKI4AI_TOKEN"))
    assert run(monkeypatch, lambda: client,
               "--resource", "demo-pc-207") == adapter.EXIT_CONNECTION


def test_empty_due_list_is_a_clean_zero(no_network, monkeypatch):
    """Prázdny zoznam je platná odpoveď — nie chyba, a nie dôvod písať do logu."""
    client = FakeClient(due=due())
    assert run(monkeypatch, lambda: client,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert client.reports == []


def test_run_once_requires_a_resource(monkeypatch):
    """Bez --resource adaptér nevie, komu patrí — a nehadá."""
    with pytest.raises(SystemExit) as raised:
        adapter.main(["run-once"])
    assert raised.value.code == 2


def test_help_names_the_security_rule(monkeypatch, capsys):
    """--help povie pravidlo, nie len usage: čitateľ terminalu ho musí vidieť."""
    with pytest.raises(SystemExit) as raised:
        adapter.main(["--help"])
    assert raised.value.code == 0
    out = capsys.readouterr().out
    assert "allowlist" in out


# ── WIKI4AI-257: pásmo ±2 minúty proti intervalu časovača ────────────────────

def _instant(value):
    """ISO reťazec → datetime v UTC. Naivný sa číta ako UTC, ako to robí backend."""
    text = value.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    moment = datetime.fromisoformat(text)
    return moment if moment.tzinfo else moment.replace(tzinfo=timezone.utc)


def _naive(moment):
    """Backend posiela naive UTC (konvencia TIMESTAMP bez offsetu)."""
    return moment.astimezone(timezone.utc).replace(tzinfo=None).isoformat()


def _zulu(moment):
    return _naive(moment) + "Z"


class BandServer:
    """Falošný server, ktorý pásmo *počíta* tak, ako ho počíta backend.

    To je ten rozdiel oproti nascripťovaným odpovediam: test tým dokazuje, že hranicu
    priniesol `since`, nie náhoda v dátach. Server má vlastné hodiny (postupne z
    `clocks`), pásmo je [now-2min, now+2min], `since` posúva spodnú hranicu a strop
    ho oreže. `now` od adaptéra sa neočakáva — adaptér neposiela vlastné hodiny,
    a práve preto je kurzor ten, ktorého odpovedal server.
    """

    def __init__(self, clocks, rows, window_minutes=2, cap_minutes=15):
        self._clocks = list(clocks)
        self._rows = list(rows)
        self.window = timedelta(minutes=window_minutes)
        self.cap = timedelta(minutes=cap_minutes)
        self.since_calls = []
        self.reports = []

    def resource_due_actions(self, now=None, since=None):
        assert now is None, "adaptér nemá posielať vlastné hodiny"
        self.since_calls.append(since)
        moment = _instant(self._clocks.pop(0))
        low, high = moment - self.window, moment + self.window
        capped = None
        if since:
            asked = _instant(since)
            floor = moment - self.cap
            capped = asked < floor
            low = min(low, max(asked, floor))
        visible = [row for row in self._rows
                   if low <= _instant(row["atUtc"]) <= high]
        return {"now": _naive(moment), "nowUtc": _zulu(moment),
                "windowMinutes": int(self.window.total_seconds() // 60),
                # oba tvary, čo vracia ResourceDueActionsDTO (WIKI4AI-221): naivný tvar je
                # konvencia TIMESTAMP tohto API, `…Utc` je to, čo má konzument čítať
                "windowStart": _naive(low), "windowEnd": _naive(high),
                "windowStartUtc": _zulu(low), "windowEndUtc": _zulu(high),
                "sinceCapped": capped, "actions": visible}

    def resource_action_result_post(self, key, body):
        self.reports.append((key, body))
        return {"id": len(self.reports)}


def test_a_boundary_between_two_five_minute_runs_is_performed_exactly_once(
        no_network, allowlist_file, monkeypatch):
    """Akceptácia WIKI4AI-257: timer po 5 minútach, hranica presne medzi behmi.

    Behy 21:25:00 a 21:30:00, poweroff deklárovaný na 21:27:30. Pásmo ±2 minúty je
    [21:23, 21:27] a [21:28, 21:32] — hranica je v medzire a bez `since` by sa
    nevykonala *nikdy*. Prázdny zoznam je pritom platná odpoveď, takže by to bolo
    ticho: žiadna chyba, žiadny log, len stroj, ktorý sa nevypol. Druhý beh sa pýta
    od okamihu, ktorý minule odpovedal server, hranicu teda dostane a vykoná ju
    práve raz. Tretí beh (21:35, kurzor už 21:30) ju nevidí — a to je tiež súčasť
    odpovede: hranica, ktorá bola na čas, sa replayovať nemá.
    """
    allowlist_file({"night-off": "/usr/local/sbin/night-off.sh"})
    boundary = command_row(at="2026-11-23T21:27:30Z")
    server = BandServer(["2026-11-23T21:25:00", "2026-11-23T21:30:00",
                         "2026-11-23T21:35:00"], [boundary])

    for _ in range(3):
        assert run(monkeypatch, lambda: server,
                   "--resource", "demo-pc-207") == adapter.EXIT_OK

    # prvý beh bez kurzora, druhý od serverom odpovedaného okamihu prvého behu
    assert server.since_calls == [None, "2026-11-23T21:25:00Z",
                                  "2026-11-23T21:30:00Z"]
    assert [argv for argv, _ in no_network["subprocess"]] == [
        ["/usr/local/sbin/night-off.sh"]], "príkaz musel vzniknúť práve raz"
    assert [body["status"] for _, body in server.reports] == ["ok"]


def test_a_boundary_seen_twice_is_performed_once_and_reported_twice(no_network,
                                                                   allowlist_file,
                                                                   monkeypatch):
    """Druhý pohľad na tú istú hranicu: `ok`, potom `skipped_duplicate`.

    Hranica 21:26:30 je vnútri pásma prvého behu aj vnútri pásma druhého behu
    (posunutého o `since`). Práve dedup drží akciu na jednom vykonaní — bez neho by
    `since` znamenal, že sa poweroff spustí dvakrát.
    """
    allowlist_file({"night-off": "/usr/local/sbin/night-off.sh"})
    boundary = command_row(at="2026-11-23T21:26:30Z")
    server = BandServer(["2026-11-23T21:25:00", "2026-11-23T21:30:00"], [boundary])

    for _ in range(2):
        assert run(monkeypatch, lambda: server,
                   "--resource", "demo-pc-207") == adapter.EXIT_OK

    assert [argv for argv, _ in no_network["subprocess"]] == [
        ["/usr/local/sbin/night-off.sh"]]
    assert [body["status"] for _, body in server.reports] == [
        "ok", "skipped_duplicate"]
    # obe hlásenia patria tej istej hranici — to je ten očakávaný tvar logu
    assert {body["at"] for _, body in server.reports} == {"2026-11-23T21:26:30Z"}


def test_the_saved_cursor_is_the_servers_instant_not_the_hosts_clock(no_network,
                                                                    monkeypatch):
    """Kurzor v state.json je nowUtc zo *serverovej* odpovede.

    Lokálne hodiny hostiteľa by fungovali len dovtedy, kedy neponáhľajú: o minútu
    nabudúce by `since` padlo do budúcnosti a server by odpovedal 400 — adaptér by
    zlyhával donekonečna a stroj by sa nevypol. Serverove hodiny tento rozdiel nemôžu
    vytvoriť.
    """
    server = BandServer(["2026-11-23T21:25:00"], [])
    assert run(monkeypatch, lambda: server,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    state = json.loads(adapter.STATE_PATH.read_text(encoding="utf-8"))
    assert state[adapter.LAST_RUN_KEY] == "2026-11-23T21:25:00Z"


def test_a_run_that_never_reached_the_server_does_not_advance_the_cursor(no_network,
                                                                        monkeypatch):
    """Beh, ktorý zlyhal na sieti, nesmie posunúť kurzor — inak sa hranica stratí aj preto, že sme sa nedovolali."""
    server = BandServer(["2026-11-23T21:25:00", "2026-11-23T21:30:00"], [])
    assert run(monkeypatch, lambda: server,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    broken = FakeClient(raise_on_due=urllib.error.URLError("wiki is down"))
    assert run(monkeypatch, lambda: broken,
               "--resource", "demo-pc-207") == adapter.EXIT_CONNECTION
    assert run(monkeypatch, lambda: server,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    # prvý beh ešte bez kurzora, tretí sa pýta od prvého sweepu — nie od behu,
    # ktorý sa nikdy neuskutočnil
    assert server.since_calls == [None, "2026-11-23T21:25:00Z"]


def test_a_cursor_older_than_the_lookup_cap_is_said_out_loud(no_network, monkeypatch,
                                                             capsys):
    """Strop lookupu je rozhodnutie servera — adaptér ho povie, nepremlčí.

    Bez tohto riadku by výnimka 8 hodín stará vyzerala ako „nič nebolo na čas“.
    """
    server = BandServer(["2026-11-23T20:00:00", "2026-11-24T06:00:00"], [],
                        cap_minutes=15)
    assert run(monkeypatch, lambda: server,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    assert run(monkeypatch, lambda: server,
               "--resource", "demo-pc-207") == adapter.EXIT_OK
    err = capsys.readouterr().err
    assert "POZOR" in err and "strop" in err
    # ozve sa `…Utc` tvar, nie naivný: veta „sahali sme od“ sa bez 'Z' dá prečítať ako
    # miestny čas hostiteľa, čo je presne ten omyl, ktorému táto veta má zabrániť
    assert "2026-11-24T05:45:00Z" in err


def test_no_since_keeps_the_band_of_before_257(no_network, monkeypatch):
    """--no-since je páka na porovnanie: pýta sa len ±window okolo „teraz“."""
    server = BandServer(["2026-11-23T21:25:00"], [])
    assert run(monkeypatch, lambda: server, "--resource", "demo-pc-207",
               "--no-since") == adapter.EXIT_OK
    assert server.since_calls == [None]


def test_operator_since_overrides_the_cursor(no_network, monkeypatch):
    """--since je otázka človeka: „prečo sa to nevykonal“ sa overí tým istým dverami."""
    boundary = wol_row(at="2026-11-23T21:27:30Z")
    server = BandServer(["2026-11-23T21:30:00"], [boundary])
    assert run(monkeypatch, lambda: server, "--resource", "demo-pc-207",
               "--since", "2026-11-23T21:20:00Z") == adapter.EXIT_OK
    assert server.since_calls == ["2026-11-23T21:20:00Z"]
    assert FakeSocket.instances, ("hranica bola mimo bežného pásma, ale vnútri "
                                  "operátorovho — magic packet musel odísť")


def test_the_parser_offers_the_lookback_knobs(monkeypatch, capsys):
    """Obe páky musia byť v --help, inak ich operátor nenájde v deň, keď ich potrebuje."""
    with pytest.raises(SystemExit) as raised:
        adapter.main(["run-once", "--help"])
    assert raised.value.code == 0
    out = capsys.readouterr().out
    assert "--since" in out and "--no-since" in out
    assert "run-once" in out

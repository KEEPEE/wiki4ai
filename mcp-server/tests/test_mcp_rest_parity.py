"""WIKI4AI-235 vrstva 2: zhoda MCP nastrojov s REST snapshotom + ratchet medzier.

Test nema MCP server — AST-uje jeho zdroj a z kazdeho registrovaneho nastroja
vytiahne (METODA, cesta) volania `_api_request` / `_api_request_text`. Tie sa
porovnavaju s `docs/openapi/coordination-api.json` (vrstva 1,
CoordinationContractSnapshotTest). Dva smery:

1. DOPRED: kazde volanie nastroja, ktore patri do koordinacnej oblasti, MUSI
   existovat v snapshotove. Toto chyta triedu chyb ako `workitem_change_*`,
   ktore volali `/work-items/...` bez `/v1` — rodina cesty je v scope, ale
   tuple v snapshotove nie je, tak je test cerveny.
2. SPAT (ratchet): kazda snapshotova operacia je bud pokryta nastrojom, alebo
   je v uzamknutom zozname KNOWN_GAPS. Nova medza = cervena. Zatvorenie medzry
   je povolene (pokrytie rastie, zoznam sa pri dalsej zmene zmensi). Ratchet
   NIE je xfail: sady sa porovnavaju ako mnoziny, nie preskakuju.

Scope cesty zrkadli COORDINATION_PATHS z Java testu vrstvy 1 — porovnavame
RODINU cesty (bez prefixu `/v1`), prave preto ze chybajuci `/v1` je presne to,
co ma test chytit, nie to, co ma vypadnut zo scope.
"""

import ast
import json
import re
from pathlib import Path

import pytest

MCP_SOURCE = Path(__file__).resolve().parents[1] / "mcp_server.py"
SNAPSHOT = Path(__file__).resolve().parents[2] / "docs" / "openapi" / "coordination-api.json"

HTTP_METHODS = ("GET", "POST", "PUT", "DELETE")

# Rodina cesty = cesta bez uvodnego `/v1`; scope je rovnaky ako COORDINATION_PATHS
# v CoordinationContractSnapshotTest (Java, vrstva 1).
SCOPE_FAMILIES = [
    re.compile(r"^/(actors|work-items|resources|reservations)(/.*)?$"),
    # WIKI4AI-263: flat read komentara globalnym id — rovnaka rodina ako
    # COORDINATION_PATHS v Java vrstve 1; parita REST = MCP (comment_get)
    # = CLI (comment-get-by-id) = klient (comment_get_by_id).
    re.compile(r"^/comments(/.*)?$"),
    # WIKI4AI-148: admin nahlad do auditu citania trezora (tabela V50). Cesta je
    # zamerne MIMO /vault/** — vault matcher (first-match-wins) pusta tokeny s
    # vault-grantom, a audit je dokaz prave o tom, co take tokeny citale.
    # Parita REST = MCP (vault_read_audit) = CLI (vault-read-audit) = klient
    # (vault_read_audit / vaultReadAudit) je zavazna (D-100), preto flat rodina
    # patri do koordinacnej sady (rovnaky vzor ako COORDINATION_PATHS v Java vrstve 1).
    re.compile(r"^/vault-read-audit$"),
    re.compile(r"^/projects/\{[^}]+}/(events|agent-brief|actors(/.*)?)$"),
]

# Nastroje koordinacnej vrstvy (add_tool blok v create_mcp_server). D-85:
# registrovane nastroje sa nemenia ani neodstranuju — zmazanie = cervena.
COORDINATION_TOOLS = [
    "actor_whoami", "workitem_list", "project_questions", "workitem_get",
    "workitem_create", "workitem_claim", "workitem_next", "workitem_queue_get",
    "workitem_queue_set", "workitem_update", "workitem_comment",
    "workitem_comment_get",
    "workitem_comment_supersede", "workitem_comment_retract", "workitem_decision",
    "workitem_decisions", "inbox_poll", "inbox_mark_seen", "project_events",
    "resource_list", "resource_get", "reservation_list", "reservation_create",
    "reservation_release", "workitem_change_register", "workitem_change_list",
    "workitem_change_mirror", "project_agent_brief", "actor_wake_set",
    "actor_wake_get", "wake_log", "project_actor_set_alias",
    "project_escalation_policy_get", "project_escalation_policy_update",
    # WIKI4AI-236 vrstva 2: aditivny nastroj nad existujucim me/next z 244.
    "queue_next",
    # WIKI4AI-237: zasobnik pre cloveka — aditivne nastroje nad REST z 237
    # (GET /queue, POST /queue/reorder, POST /work-items/{id}/cancel) a nad
    # existujucim create/update/dependencies/campaign.
    "queue_view", "queue_move", "queue_cancel", "queue_add", "queue_update",
    # WIKI4AI-237 gap A: create externej ulohy cez adaptér 231 — aditivny nastroj
    # nad POST /work-items/{id}/external/create. Parita REST = MCP = CLI = klient.
    "workitem_external_create",
    # WIKI4AI-226: checkpoint ako objekt — save pise handoff s typovanym blokom
    # (POST .../comments), resume je aditivny GET /actors/{id}/checkpoint-resume.
    "checkpoint_save", "checkpoint_resume",
    # WIKI4AI-232: hlásenie zdravia relácie — adaptér ho posiela sám o sebe.
    "actor_event_report",
    "actor_events", "actor_alerts",
    # WIKI4AI-251 MR1: dostupnost zdroja — styri aditivne nastroje nad styrmi REST
    # operaciami (GET/PUT availability, POST override, GET schedule). Parita
    # REST = MCP = CLI = klient je zavazna (riaditel nariadil, vzor !107/!108).
    "resource_availability_get", "resource_availability_set",
    "resource_override_add", "resource_schedule",
    # WIKI4AI-251 MR2: deklarovane akcie a poll adaptera.
    "resource_actions_get", "resource_actions_set", "resource_due_actions",
    # WIKI4AI-251 casť E: adaptér hlási výsledok (POST .../action-results) a log sa
    # cita (GET .../action-results). Parita REST = MCP = CLI = klient; bez nastroja
    # by agent nevedel povedat, ze WoL bol odoslany ale stroj je dolu.
    "resource_action_result", "resource_action_results",
    # WIKI4AI-263: flat read komentara globalnym id (GET /comments/{id}) — agent
    # drzi comment id z inboxu/supersededBy a nepozna work item. Parita
    # REST = MCP = CLI (comment-get-by-id) = klient (comment_get_by_id).
    "comment_get",
    # WIKI4AI-148: admin nahlad do auditu citania trezora (GET /vault-read-audit).
    # Nastroj je pre operatora s admin-scope tokenom — agentovi ho backend vzdy
    # zamietne (403), ale nastroj musi existovat, lebo parita REST = MCP = CLI =
    # python klient = TS klient je zavazna (D-100) a snapshotovu operaciu bez
    # nastroja by ratchet KNOWN_GAPS rozsiril.
    "vault_read_audit",
]

# Uzamknute parity medzery: snapshotove operacie bez MCP nastroja. Ratchet —
# nova polozka tu vyzaduje vedomu zmenu; zatvorenie medzry vyzaduje len jej
# vymazanie z tohto zoznamu (pokrytie nesmie byt mensie ako snapshot - gaps).
KNOWN_GAPS = [
    "DELETE /api/v1/actors/{id}",
    "DELETE /api/v1/actors/{id}/tokens",
    "DELETE /api/v1/projects/{projectId}/actors/{actorId}",
    "DELETE /api/v1/resources/{key}",
    "DELETE /api/v1/work-items/{id}",
    "GET /api/v1/actors",
    "GET /api/v1/actors/{id}",
    "GET /api/v1/actors/{id}/inbox/unseen",
    "GET /api/v1/projects/{projectId}/actors",
    "GET /api/v1/work-items/{id}/comments",
    "GET /api/v1/work-items/{id}/events",
    "POST /api/v1/actors",
    "POST /api/v1/actors/{id}/heartbeat",
    "POST /api/v1/projects/{projectId}/actors",
    "POST /api/v1/resources",
    "POST /api/v1/work-items/{id}/approvals/{requestId}/decision",
    # "POST /api/v1/work-items/{id}/lease" zatvorené WIKI4AI-241 vrstva 2:
    # offline_queue_replay ho volá pri obnove lease (pokrytie rastie).
    "PUT /api/v1/actors/{id}",
    "PUT /api/v1/projects/{projectId}/actors/{actorId}",
    "PUT /api/v1/resources/{key}",
]

# Volania, ktorych cestu AST nevie rozlozit (premenna zostavana conditionalne).
# Ratchet: nove dynamicke volanie vyzaduje zapis sem — zadrzi to, ze by nova
# koordinacna cesta mohla zmiznut nepovsimnuta.
KNOWN_UNRESOLVED_CALLS = [
    "calendar_list_events",  # path = "/v1/calendar/events" + _query_string(...)
    # WIKI4AI-241 vrstva 2: offline_queue_replay posiela (method, path) priamo
    # z entry JSONL fronty — riadené dátami zámerne ( replayuje zápis, ktorý
    # padol). Volanie je uzamknuté tu, nie xfail: ratchet stále stráži zvyšok
    # a lease volanie toho istého nástroja AST rozloží (uzavrelo medzeru
    # POST /api/v1/work-items/{id}/lease v KNOWN_GAPS).
    "offline_queue_replay",
]


def _normalize(path: str) -> str:
    path = re.sub(r"\?.*$", "", path)            # literal query
    path = re.sub(r"\{[^}]*\}", "{}", path)      # {any_param} -> {}
    return path.rstrip("/")


def _family(path: str) -> str:
    return re.sub(r"^/v1(?=/)", "", path)


def _in_scope(path: str) -> bool:
    fam = _family(path)
    return any(rx.match(fam) for rx in SCOPE_FAMILIES)


def _joined_template(node: ast.JoinedStr) -> str:
    out = []
    for value in node.values:
        if isinstance(value, ast.Constant):
            out.append(str(value.value))
        else:
            out.append("{}")
    joined = "".join(out)
    return re.sub(r"(?<!/)\{\}$", "", joined)  # prilepeny {query} sufix


def _load_server_ast() -> ast.Module:
    return ast.parse(MCP_SOURCE.read_text(encoding="utf-8"))


def _registered_tools(tree: ast.Module) -> list:
    tools = []
    for node in ast.walk(tree):
        if isinstance(node, ast.FunctionDef) and node.name == "create_mcp_server":
            for inner in ast.walk(node):
                if (isinstance(inner, ast.Call) and isinstance(inner.func, ast.Attribute)
                        and inner.func.attr == "add_tool"
                        and isinstance(inner.func.value, ast.Name)
                        and inner.func.value.id == "mcp" and inner.args
                        and isinstance(inner.args[0], ast.Name)):
                    tools.append(inner.args[0].id)
    return tools


def _extract_calls(func: ast.FunctionDef):
    """(method, normalized_path) volania; druhy prvok je None ak nerozlozene."""
    pathvars = {}
    for node in ast.walk(func):
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(
                node.targets[0], ast.Name):
            value = node.value
            template = None
            if isinstance(value, ast.JoinedStr):
                template = _joined_template(value)
            elif isinstance(value, ast.Constant) and isinstance(value.value, str):
                template = value.value
            elif isinstance(value, ast.BinOp) and isinstance(value.left, ast.JoinedStr):
                template = _joined_template(value.left)
            elif isinstance(value, ast.BinOp) and isinstance(value.left, ast.Constant) \
                    and isinstance(value.left.value, str):
                template = value.left.value
            if template is not None:
                pathvars[node.targets[0].id] = template

    calls, unresolved = [], []
    for node in ast.walk(func):
        if not (isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
                and node.func.id in ("_api_request", "_api_request_text")
                and len(node.args) >= 2):
            continue
        method_arg, path_arg = node.args[0], node.args[1]
        method = method_arg.value if isinstance(method_arg, ast.Constant) else None
        template = None
        if isinstance(path_arg, ast.Constant) and isinstance(path_arg.value, str):
            template = re.sub(r"\?.*$", "", path_arg.value)
        elif isinstance(path_arg, ast.JoinedStr):
            template = _joined_template(path_arg)
        elif isinstance(path_arg, ast.Name):
            template = pathvars.get(path_arg.id)
        if method is None or template is None:
            unresolved.append(func.name)
        else:
            calls.append((str(method).upper(), _normalize(template)))
    return calls, unresolved


@pytest.fixture(scope="module")
def server_tools():
    tree = _load_server_ast()
    funcs = {n.name: n for n in tree.body if isinstance(n, ast.FunctionDef)}
    registered = _registered_tools(tree)
    per_tool = {}
    unresolved = []
    for name in registered:
        if name in funcs:
            calls, unres = _extract_calls(funcs[name])
            per_tool[name] = calls
            unresolved.extend(unres)
    return registered, per_tool, unresolved


@pytest.fixture(scope="module")
def snapshot_ops():
    doc = json.loads(SNAPSHOT.read_text(encoding="utf-8"))
    ops = set()
    for path, item in doc["paths"].items():
        for method in item:
            if method.upper() in HTTP_METHODS:
                ops.add((method.upper(), _normalize(path[len("/api"):])))
    assert ops, "snapshot koordinacneho API je prazdny"
    return ops


def test_coordination_tools_still_registered(server_tools):
    """D-85: ziadny existujuci koordinacny nastroj nesmie zmiznut zo zoznamu."""
    registered, _, _ = server_tools
    missing = [t for t in COORDINATION_TOOLS if t not in registered]
    assert not missing, f"MCP nastroje zmizli z create_mcp_server: {missing}"


def test_mcp_calls_map_to_snapshot_operations(server_tools, snapshot_ops):
    """Kazde koordinacne volanie nastroja existuje v REST snapshotove.

    Chyba triedy `workitem_change_*` (path bez `/v1`) sem spadne: rodina
    `/work-items/...` je v scope, ale `('POST', '/work-items/{}/changes')`
    v snapshotove nie je — snapshot zna len `/v1/work-items/{}/changes`.
    """
    _, per_tool, _ = server_tools
    broken = []
    for tool, calls in per_tool.items():
        for method, path in calls:
            if _in_scope(path) and (method, path) not in snapshot_ops:
                broken.append(f"{tool}: {method} {path}")
    assert not broken, (
        "MCP volania, ktore patria do koordinacnej oblasti, neexistuju "
        f"v REST snapshotove: {sorted(broken)}"
    )


def test_parity_gaps_ratchet(server_tools, snapshot_ops):
    """Ratchet: medzery smie byt len uzamknuty zoznam; nova medza = cervena."""
    _, per_tool, _ = server_tools
    covered = {c for calls in per_tool.values() for c in calls if c in snapshot_ops}
    gaps = snapshot_ops - covered
    locked = {(g.split(" ", 1)[0], _normalize(g.split(" ", 1)[1][len("/api"):]))
              for g in KNOWN_GAPS}
    new_gaps = gaps - locked
    assert not new_gaps, (
        "Nova MCP↔REST parity medzera (snapshot operacia bez MCP nastroja): "
        f"{sorted(m + ' ' + '/api' + p for m, p in new_gaps)}. Pridat nastroj, "
        "alebo uzamknut ako zname — nie oboje naraz."
    )
    # poistka, ze ratchet neslúzi na ospravedlnenie uplneho nezhody
    assert len(covered) >= len(snapshot_ops) - len(KNOWN_GAPS)


def test_no_new_unresolved_api_calls(server_tools):
    """Nove API volanie s nerozlozitelnu cestou musi byt uzamknute, nie tiche."""
    _, _, unresolved = server_tools
    new = sorted(set(unresolved) - set(KNOWN_UNRESOLVED_CALLS))
    assert not new, f"Nove API volania s dynamicou cestou (pridaj do KNOWN_UNRESOLVED_CALLS " \
                    f"len po vedomom zvazeni): {new}"

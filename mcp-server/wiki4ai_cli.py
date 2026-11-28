#!/usr/bin/env python3
"""wiki4ai_cli.py — the safe way for an agent to write a work item comment (WIKI4AI-243).

Why this exists
---------------
Agents wrote comments with `python3 -c "..."` or curl and put the text inside double
quotes. The shell then treated backticks in that text as command substitution: the
code names were EXECUTED and replaced by their (usually empty) output, and the stored
comment silently lost them. Two agents, one evening, MyHood work item 54, comments
#526 and #548. The comment cannot be edited or deleted afterwards — it is immutable by
design — so both agents had to post a second, corrected comment.

This CLI removes the shell from the path of the text: the body is read from a FILE
(--body-file) and posted verbatim. The recommended recipe:

    cat > /tmp/note.md << 'EOF'
    Použil `git status` a pomohlo.
    EOF
    python3 wiki4ai_cli.py comment --item 54 --kind note --body-file /tmp/note.md

The heredoc delimiter MUST be quoted ('EOF'): an unquoted EOF lets the shell expand
the body again. With a quoted delimiter the file holds exactly what you typed, and
this CLI sends exactly what the file holds.

Correcting a comment
--------------------
Comments are immutable; there is no edit and no delete. Post the corrected text and
name what it replaces:

    python3 wiki4ai_cli.py comment --item 54 --kind note --body-file /tmp/fixed.md \
        --supersedes 526

The new comment is an ordinary append-only comment; reading the item's comments then
reports comment 526 with the added field "supersededBy": <new id>. Only the author of
the target may supersede it (403 otherwise).

Withdrawing a comment (retract)
-------------------------------
A comment written by mistake can be marked as withdrawn (WIKI4AI-217):

    python3 wiki4ai_cli.py retract --item 54 --comment 526 --reason "written by mistake"

Nothing is edited or deleted: the backend appends a retraction comment and the read
then reports comment 526 with "retracted": true and the reason. The retracted comment
drops out of every actor's inbox streams but stays in the audit and in the item's
comment list. Only its author (or an ADMIN) may retract it; retracting twice is a
harmless retry that appends no second audit row.

Reading your opening package (agent-brief)
----------------------------------------
WIKI4AI-227: the rules, the plan, your work items with their leases, the newest
decisions and the project's actors, composed into one Markdown document:

    python3 wiki4ai_cli.py agent-brief --project myhoodsocialnetwork --actor dsh207-manager

The brief is read from the wiki every call, so a rule corrected in a document is in
the next brief without anyone editing a start prompt. Documents are found by their
title; --rules / --plan / --decisions name them by slug when the convention does not
fit. The output is Markdown on stdout — write it to a file and read it from there
rather than pasting it through a shell.

Authentication
--------------
The token comes from --token or the environment variable WIKI4AI_TOKEN (never put the
token in the command line if the environment can carry it). The base URL comes from
--base-url or WIKI4AI_BASE_URL (default http://192.0.2.219:8086/api — the DEV
stack; production is a different decision and a different URL).

Exit codes: 0 on 2xx, 1 on an HTTP error (the response body is printed), 2 on a usage
error. No third-party dependencies — urllib only, like mcp_server.py.
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.request

DEFAULT_BASE_URL = "http://192.0.2.219:8086/api"
KINDS = ("status", "blocker", "result", "handoff", "note", "decision", "review",
         "question", "approval_request")


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="wiki4ai_cli.py",
        description="Safe work item coordination writes for agents (WIKI4AI-243).")
    parser.add_argument("--base-url", default=os.environ.get("WIKI4AI_BASE_URL", DEFAULT_BASE_URL),
                        help="API base URL, default WIKI4AI_BASE_URL or " + DEFAULT_BASE_URL)
    parser.add_argument("--token", default=os.environ.get("WIKI4AI_TOKEN"),
                        help="w4a_ API token; default the WIKI4AI_TOKEN environment variable")

    sub = parser.add_subparsers(dest="command", required=True)

    comment = sub.add_parser("comment", help="append a comment to a work item")
    comment.add_argument("--item", type=int, required=True, help="work item id")
    comment.add_argument("--kind", required=True, choices=KINDS)
    body_group = comment.add_mutually_exclusive_group()
    body_group.add_argument("--body-file",
                            help="path to a UTF-8 file with the comment text — RECOMMENDED:"
                                 " the shell never sees the text, backticks survive")
    body_group.add_argument("--body",
                            help="the text inline; prefer --body-file, an inline value is"
                                  " one unquoted shell away from the WIKI4AI-243 incident")
    comment.add_argument("--stdin", action="store_true",
                         help="read the text from standard input (pipe or heredoc)")
    comment.add_argument("--supersedes", type=int, metavar="COMMENT_ID",
                         help="WIKI4AI-243: replace your own comment with this id "
                              "(payload key supersedes_comment_id)")
    comment.add_argument("--answers-question", type=int, metavar="QUESTION_ID",
                         help="WIKI4AI-263: with --kind decision, CLOSE the open question "
                              "with this id — it leaves the project's open-question list "
                              "(payload key answers_question_id)")
    comment.add_argument("--payload-json",
                         help='extra payload as a JSON object, e.g. {"needs_human": true}')

    brief = sub.add_parser("agent-brief",
                           help="compose the opening package for a project (WIKI4AI-227)")
    brief.add_argument("--project", required=True,
                       help="project slug (not its id, not its title)")
    brief.add_argument("--actor",
                       help="handle whose work items and lease to list")
    brief.add_argument("--rules", help="slug of the rules document, when the title convention fails")
    brief.add_argument("--plan", help="slug of the plan document")
    brief.add_argument("--decisions", help="slug of the decision registry")

    questions = sub.add_parser("questions",
                               help="list the questions a project is waiting on "
                                    "(WIKI4AI-246)")
    questions.add_argument("--project", required=True,
                           help="project SLUG, not its numeric id — the project API "
                                "addresses projects by slug everywhere")
    questions.add_argument("--state", choices=("open", "answered", "all"), default="open",
                           help="open (default): questions nobody answered with a decision "
                                "carrying answers_question_id")

    # WIKI4AI-238: súrodenec `questions` pre žiadosti o schválenie — aby aj čas čakania
    # (waitingMs) bol vidno z CLI. Cesta /projects/{slug}/approvals nie je v
    # koordinačnom snapshote (rovnaká rodina ako `questions`), preto nie je
    # v CLI_COMMANDS echo harnessu.
    approvals = sub.add_parser("approvals",
                               help="list the approval requests a project is waiting on "
                                    "(WIKI4AI-238); every row carries waitingMs — how long "
                                    "it has been waiting for a decision")
    approvals.add_argument("--project", required=True,
                           help="project SLUG, not its numeric id — the project API "
                                "addresses projects by slug everywhere")
    approvals.add_argument("--state", choices=("pending", "decided", "all"), default="pending",
                           help="pending (default): requests nobody decided yet; "
                                "decided: approved/denied with the decision audit")

    # WIKI4AI-233: notifikačné kanály — notify(kind, text) a čítanie routingu.
    # Cesty /projects/{slug}/notification-* nie sú v koordinačnom snapshote
    # (rovnaká rodina ako `questions`), preto nie sú v CLI_COMMANDS echo harnessu.
    notify = sub.add_parser("notify",
                            help="notify(kind, text) — wiki4ai routes it by policy (WIKI4AI-233)")
    notify.add_argument("--project", required=True, help="project SLUG")
    notify.add_argument("--kind", required=True,
                       help="lowercase event token: question, blocker, milestone, incident, review...")
    notify.add_argument("--text", required=True, help="message body (up to 4000 chars)")
    notify.add_argument("--item", type=int, help="optional work item id the event belongs to")
    notify.add_argument("--dedup-key",
                       help="episode key; the same kind+key notifies once, never twice (pattern 239)")

    notif_channels = sub.add_parser("notif-channels",
                                    help="read the project's notification channels (WIKI4AI-233)")
    notif_channels.add_argument("--project", required=True, help="project SLUG")

    notif_channel_set = sub.add_parser("notif-channel-set",
                                       help="set/replace the channel of a role (admin; WIKI4AI-233)")
    notif_channel_set.add_argument("--project", required=True, help="project SLUG")
    notif_channel_set.add_argument("--role", required=True, choices=("owner", "director"))
    notif_channel_set.add_argument("--type", required=True, dest="channel_type",
                                   help="telegram, email, webhook, ... (lowercase token)")
    notif_channel_set.add_argument("--target", required=True,
                                   help="address: @handle/chat id, e-mail, or http(s) URL")
    notif_channel_set.add_argument("--disabled", action="store_true",
                                   help="write the channel disabled (explicit pause, not a delete)")

    notif_policies = sub.add_parser("notif-policies",
                                    help="read the project's notification policies (WIKI4AI-233)")
    notif_policies.add_argument("--project", required=True, help="project SLUG")

    notif_policy_set = sub.add_parser("notif-policy-set",
                                      help="route an event kind to a role (admin; WIKI4AI-233)")
    notif_policy_set.add_argument("--project", required=True, help="project SLUG")
    notif_policy_set.add_argument("--event", required=True,
                                  help="event kind token, e.g. question or milestone")
    notif_policy_set.add_argument("--role", required=True, choices=("owner", "director"))

    notif_list = sub.add_parser("notif-list",
                                help="read the outbox an external sender picks up (WIKI4AI-233)")
    notif_list.add_argument("--project", required=True, help="project SLUG")
    notif_list.add_argument("--state", choices=("pending", "sent", "all"), default="pending")

    notif_sent = sub.add_parser("notif-sent",
                                help="acknowledge one outbox row as sent (sender door; WIKI4AI-233)")
    notif_sent.add_argument("--project", required=True, help="project SLUG")
    notif_sent.add_argument("--notification", required=True, type=int, help="outbox row id")

    wake = sub.add_parser("wake",
                          help="read or set an actor's wake configuration (WIKI4AI-218)")
    wake.add_argument("--handle", required=True, help="actor handle, e.g. dsh207-manager")
    wake.add_argument("--adapter", default="", help="'webhook' or 'dsh'")
    wake.add_argument("--url", default="", help="delivery URL; may contain {sessionId}")
    wake.add_argument("--window", default="", help="minutes between wakes (default 10)")
    wake.add_argument("--policy", default="",
                      help="comma-separated: mention,handoff,decision,blocker,lease_reaped")
    wake.add_argument("--params", default="", help='JSON, e.g. {"sessionId":"abc"}')
    wake.add_argument("--secret", default="", help="HMAC key or bearer token (write-only)")
    wake.add_argument("--get", action="store_true", help="read the configuration instead")
    wake.add_argument("--log", action="store_true", help="read the delivery log instead")
    wake.add_argument("--size", default="", help="log page size (default 20)")
    wake.set_defaults(func=cmd_wake)

    retract = sub.add_parser("retract",
                             help="mark your own comment as withdrawn, audit kept (WIKI4AI-217)")
    retract.add_argument("--item", type=int, required=True, help="work item id")
    retract.add_argument("--comment", type=int, required=True, metavar="COMMENT_ID",
                         help="id of the comment to retract")
    retract.add_argument("--reason", required=True,
                         help="why it is withdrawn; required, shown to every reader")

    _add_parity_commands(sub)
    return parser


# --- WIKI4AI-235 vrstva 3: CLI parita s MCP nástrojmi --------------------------
# Aditívne (D-85): existujúce príkazy sa nemenia. Každý nový príkaz zavolá práve
# jednu metódu CoordinationClient, teda práve jednu (METÓDA, CESTA) zo snapshotu
# docs/openapi/coordination-api.json. tests/test_echo_harness.py porovnáva
# množinu CLI-covered operácií s množinou operácií pokrytých MCP nástrojmi —
# je to množinový zoznam, nie xfail: operácia pokrytá MCP bez CLI príkazu je červená.

def _client(args):
    from wiki4ai_client import CoordinationClient
    return CoordinationClient(base_url=args.base_url, token=args.token)


def _body_json(args):
    if not getattr(args, "body_json", None):
        return None
    try:
        value = json.loads(args.body_json)
    except json.JSONDecodeError as exc:
        sys.stderr.write(f"--body-json is not valid JSON: {exc}\n")
        sys.exit(2)
    if not isinstance(value, dict):
        sys.stderr.write("--body-json must be a JSON object\n")
        sys.exit(2)
    return value


def _parse_json_object(raw, flag: str) -> dict:
    """One --*-payload flag → dict, with the flag named in the error.

    Same rule as --body-json: bad JSON is exit 2 with the parser's message, never a
    body that the backend would 400 on for a reason the CLI could have said first.
    """
    try:
        value = json.loads(raw)
    except json.JSONDecodeError as exc:
        sys.stderr.write(f"{flag} is not valid JSON: {exc}\n")
        sys.exit(2)
    if not isinstance(value, dict):
        sys.stderr.write(f"{flag} must be a JSON object\n")
        sys.exit(2)
    return value


def _run(fn) -> int:
    """One client call, printed verbatim; exit codes mirror the existing commands."""
    try:
        value = fn()
    except urllib.error.HTTPError as exc:
        sys.stderr.write(f"HTTP {exc.code}\n")
        sys.stderr.write(exc.read().decode("utf-8", "replace") + "\n")
        return 1
    except (urllib.error.URLError, RuntimeError) as exc:
        sys.stderr.write(f"{exc}\n")
        return 1
    if isinstance(value, str):
        print(value)  # Markdown (brief) — print verbatim, never JSON-wrap it
    else:
        print(json.dumps(value, ensure_ascii=False, indent=2) if value is not None else "")
    return 0


CALLS = {
    "whoami": lambda a: _client(a).actor_whoami(),
    "workitem-list": lambda a: _client(a).workitem_list(a.project_id, a.status, a.label),
    "workitem-get": lambda a: _client(a).workitem_get(a.item),
    "workitem-create": lambda a: _client(a).workitem_create(_create_body(a)),
    "workitem-update": lambda a: _client(a).workitem_update(a.item, _update_body(a)),
    "workitem-claim": lambda a: _client(a).workitem_claim(a.item),
    "workitem-cancel": lambda a: _client(a).workitem_cancel(a.item, _cancel_body(a)),
    "workitem-external-create": lambda a: _client(a).workitem_external_create(
        a.item, _external_create_body(a)),
    "workitem-release": lambda a: _client(a).workitem_release(a.item),
    "workitem-lease": lambda a: _client(a).workitem_lease(a.item, _body_json(a)),
    "comment-get": lambda a: _client(a).workitem_comment_get(a.item, a.comment),
    "comment-get-by-id": lambda a: _client(a).comment_get_by_id(a.comment),
    "next": lambda a: _client(a).project_actor_next(a.project),
    "queue-get": lambda a: _client(a).project_actor_queue_get(a.project, a.actor),
    "queue-set": lambda a: _client(a).project_actor_queue_set(a.project, a.actor, _body_json(a)),
    "inbox": lambda a: _client(a).inbox_poll(a.actor, a.cursor, a.limit),
    "inbox-seen": lambda a: _client(a).inbox_mark_seen(
        a.actor, {"eventId": a.event_id} if a.event_id is not None else None),
    "events": lambda a: _client(a).project_events(a.project, a.cursor, a.limit),
    "decisions": lambda a: _client(a).workitem_decisions(a.item),
    "changes": lambda a: _client(a).workitem_change_list(a.item),
    "change-register": lambda a: _client(a).workitem_change_register(a.item, _body_json(a)),
    "change-mirror": lambda a: _client(a).workitem_change_mirror(a.item, a.change, _body_json(a)),
    "dependencies": lambda a: _client(a).workitem_dependencies_get(a.item),
    "dependencies-add": lambda a: _client(a).workitem_dependencies_add(a.item, _body_json(a)),
    # WIKI4AI-268: parita CLI ↔ MCP nástroj workitem_dependencies_remove
    # (DELETE /work-items/{id}/dependencies/{dependsOnId}).
    "dependencies-remove": lambda a: _client(a).workitem_dependencies_remove(
        a.item, a.depends_on),
    "resources": lambda a: _client(a).resource_list(),
    "resource-get": lambda a: _client(a).resource_get(a.key),
    "reservations": lambda a: _client(a).reservation_list(a.key),
    "reserve": lambda a: _client(a).reservation_create(a.key, _reserve_body(a)),
    "reservation-release": lambda a: _client(a).reservation_release(a.reservation),
    # WIKI4AI-251 MR1: dostupnost — plan, docasna vynimka, vypocitana buducnost.
    # Cesty drzia s REST: resource-schedule je GET /api/v1/resources/{key}/schedule/next
    # a odvodeny stav je slovník available | scheduled_off | override_on | override_off.
    "availability-get": lambda a: _client(a).resource_availability_get(a.key),
    "availability-set": lambda a: _client(a).resource_availability_set(
        a.key, _availability_body(a)),
    "override-add": lambda a: _client(a).resource_override_add(a.key, _override_body(a)),
    "resource-schedule": lambda a: _client(a).resource_schedule(a.key, a.transitions),
    # WIKI4AI-251 MR2: akcie pri hranici okna + okno aktéra. Parita CLI ↔ MCP
    # nástroj je ratchet: agent, ktorý vidí nástroj, musí mať aj príkaz.
    "actions-get": lambda a: _client(a).resource_actions_get(a.key),
    "actions-set": lambda a: _client(a).resource_actions_set(a.key, _actions_body(a)),
    "due-actions": lambda a: _client(a).resource_due_actions(a.now, a.since),
    # WIKI4AI-251 časť E: adaptér hlási výsledok. Príkaz je tu preto, lebo parita
    # CLI ↔ MCP nástroj je ratchet — a lebo človek s terminalom na hostiteľovi má
    # potvrdiť to isté, čo adaptér posiela z cronu.
    "action-result": lambda a: _client(a).resource_action_result_post(
        a.key, _action_result_body(a)),
    "action-results": lambda a: _client(a).resource_action_results_get(a.key, a.limit),
    # WIKI4AI-148: admin nahľad do auditu čítania trezora. Príkaz existuje, lebo parita
    # CLI ↔ MCP nástroj je ratchet — a preto, lebo človek s terminalom (director,
    # operátor s admin-scope tokenom) musí vidieť to isté, čo MCP nástroj.
    "vault-read-audit": lambda a: _client(a).vault_read_audit(
        a.actor, a.entry, a.granted, a.operation, a.page, a.size),
    "actor-availability-get": lambda a: _client(a).actor_availability_get(a.actor),
    "actor-availability-set": lambda a: _client(a).actor_availability_set(
        a.actor, _availability_body(a, "actor-availability-set")),
    "actor-override-add": lambda a: _client(a).actor_override_add(
        a.actor, _override_body(a, "actor-override-add", "actor")),
    "actor-schedule": lambda a: _client(a).actor_schedule_next(a.actor, a.transitions),
    "actor-alias": lambda a: _client(a).project_actor_set_alias(
        a.project, a.actor, {"roleAlias": a.alias}),
    "wake-get": lambda a: _client(a).actor_wake_get(a.handle),
    "wake-set": lambda a: _client(a).actor_wake_set(a.handle, _body_json(a)),
    "wake-log": lambda a: _client(a).actor_wake_log(a.handle, a.size),
    "brief": lambda a: _client(a).project_agent_brief(a.project, a.actor,
                                                      a.rules, a.plan, a.decisions),
    # WIKI4AI-226: save volá POST .../comments (snapshot operácia, handoff s checkpoint
    # blokom), resume volá GET .../checkpoint-resume (nova snapshot operacia).
    "checkpoint-save": lambda a: _client(a).workitem_comment(a.item, _checkpoint_body(a)),
    "checkpoint-resume": lambda a: _client(a).actor_checkpoint_resume(a.actor, a.item),
    # WIKI4AI-232: adaptér harnessu hlási zdravie relácie (POST /actors/{id}/events).
    "event-report": lambda a: _client(a).actor_event_report(a.actor, _event_body(a)),
    "actor-events": lambda a: _client(a).actor_events(a.actor, a.page, a.size),
    "actor-alerts": lambda a: _client(a).actor_alerts(a.actor, a.page, a.size),
}


def _event_body(args) -> dict:
    # WIKI4AI-232: teleslo hlásenia zdravia — práve tie polia, ktoré volajúci poslal.
    body = {"eventType": args.type}
    if args.pct is not None:
        body["pct"] = args.pct
    if args.detail:
        body["detail"] = args.detail
    if args.session:
        body["sessionRef"] = args.session
    return body


def _json_array_arg(args, attr: str) -> list:
    raw = getattr(args, attr)
    try:
        value = json.loads(raw)
    except json.JSONDecodeError as exc:
        sys.stderr.write(f"--{attr.replace('_', '-')} is not valid JSON: {exc}\n")
        sys.exit(2)
    if not isinstance(value, list):
        sys.stderr.write(f"--{attr.replace('_', '-')} must be a JSON array\n")
        sys.exit(2)
    return value


def _checkpoint_body(args) -> dict:
    # The WIKI4AI-226 shape: a handoff whose payload carries the typed checkpoint block.
    # The server validates the block; the CLI only assembles it.
    block = {
        "goal": args.goal,
        "done": _json_array_arg(args, "done"),
        "remaining": _json_array_arg(args, "remaining"),
        "next": args.next_step,
    }
    payload = {"to_handle": args.to_handle or "", "context": args.context or args.goal,
               "checkpoint": block}
    if not payload["to_handle"]:
        # No explicit target: ask the server who this token is, exactly like the MCP
        # tool defaults it — a checkpoint is a handoff to your own next session.
        who = _client(args).actor_whoami() or {}
        payload["to_handle"] = who.get("handle") or ""
    return {"kind": "handoff", "body": f"checkpoint: {args.goal}", "payload": payload}


def _create_body(a) -> dict:
    body = {"projectId": a.project_id, "title": a.title}
    if a.body:
        body["body"] = a.body
    if a.status:
        body["status"] = a.status
    if a.priority:
        body["priority"] = a.priority
    if a.external_ref:
        body["externalRef"] = a.external_ref
    if a.parent_id is not None:
        body["parentId"] = a.parent_id
    if a.labels:
        body["labels"] = a.labels.split(",")
    return body


def _update_body(a) -> dict:
    body = {}
    for flag, key in ((a.title, "title"), (a.body, "body"), (a.status, "status"),
                      (a.priority, "priority")):
        if flag:
            body[key] = flag
    if a.labels:
        body["labels"] = a.labels.split(",")
    if a.clear_external_ref:
        # WIKI4AI-237 follow-up: the additive unbind signal. Absent flag = the
        # request cannot carry it, so the older calls are byte-identical.
        body["clearExternalRef"] = True
    if not body:
        sys.stderr.write("nothing to update: pass at least one of --title/--body/--status/"
                         "--priority/--labels/--clear-external-ref\n")
        sys.exit(2)
    return body


def _reserve_body(a) -> dict:
    body = {}
    if a.slots is not None:
        body["slots"] = a.slots
    if a.reason:
        body["reason"] = a.reason
    if a.work_item_id is not None:
        body["workItemId"] = a.work_item_id
    return body


def _availability_body(a, command: str = "availability-set") -> dict:
    # WIKI4AI-251: PUT availability is a whole replacement, not a patch — a schedule
    # without days or without both ends is not a schedule, so the CLI refuses it locally
    # with the same three names the backend asks for instead of sending a body that 400s.
    # `command` names the calling command in the message: the same three flags build the
    # window of a resource and of an actor (MR2), and an error that names the wrong one
    # sends the operator to the wrong endpoint.
    if not (a.days and a.from_time and a.to_time):
        sys.stderr.write(f"{command} needs --days, --from and --to "
                         "(PUT replaces the whole window), e.g. "
                         "--days Mon-Fri --from 07:00 --to 21:30 --tz Europe/Bratislava\n")
        sys.exit(2)
    body = {"days": a.days, "from": a.from_time, "to": a.to_time}
    if a.tz:
        body["tz"] = a.tz
    return body


def _override_body(a, command: str = "override-add", subject: str = "resource") -> dict:
    # `mode` is the direction of the exception and it has no default here either: a CLI
    # that quietly sent 'on' would turn a forgotten --mode into an announcement that the
    # resource is up. The backend refuses the same way, and the CLI says it earlier.
    # `command`/`subject` are parameters because the same two flags write an exception on
    # a resource (MR1) and on an actor (MR2); the message has to name the thing it is
    # talking about, and a zone hint that points at the wrong subject is a wrong hint.
    if not a.mode or not a.mode.strip():
        sys.stderr.write(f"{command} needs --mode: 'on' (available for the window) or "
                         f"'off' (not available, e.g. maintenance). There is no default — "
                         f"an exception that does not state its direction is not an "
                         f"instruction\n")
        sys.exit(2)
    mode = a.mode.strip().lower()
    if mode not in ("on", "off"):
        sys.stderr.write(f"{command}: --mode {a.mode!r} is not an override mode — use "
                         f"'on' (available for the window) or 'off' (not available, e.g. "
                         f"maintenance)\n")
        sys.exit(2)
    # `to` and `until` are one field spelled two ways; two different values is a caller
    # holding two answers to one question, so the CLI refuses rather than choosing.
    if a.to and a.until and a.to.strip() != a.until.strip():
        sys.stderr.write(f"{command}: --to and --until are the same field and were "
                         f"given different values ({a.to!r} vs {a.until!r})\n")
        sys.exit(2)
    end = a.to or a.until
    if not end:
        sys.stderr.write(f"{command} needs --to (or --until), e.g. "
                         f"--to 2026-11-25T23:00:00+01:00 --note 'dnes do 23:00'; "
                         f"a naive '2026-11-25T23:00:00' is read in the {subject}'s zone\n")
        sys.exit(2)
    body = {"mode": mode, "to": end}
    if a.from_time:
        body["from"] = a.from_time
    if a.note:
        body["note"] = a.note
    return body


# The three kinds the backend knows, and the payload keys each one uses. Mirrored
# here on purpose: the CLI refuses an unknown kind or an unknown payload key before
# it sends, with the same list the backend answers — and wiki performs none of them,
# so the only honest thing a local check can do is refuse a row that no adapter
# would be able to act on.
ACTION_KIND_KEYS = {
    "wol": ("mac",),
    "command": ("host", "cmd"),
    "webhook": ("url",),
}


def _actions_body(a) -> dict:
    """--start-kind/--start-payload and --stop-kind/--stop-payload → PUT body.

    WIKI4AI-251 MR2. PUT replaces BOTH edges, so a command that passes neither is
    refused here rather than silently wiping every action the resource has — the
    same reason the backend has no DELETE for a single edge.
    """
    if not (a.start_kind or a.stop_kind):
        sys.stderr.write("actions-set needs --start-kind and/or --stop-kind with the "
                         "matching --start-payload / --stop-payload, e.g. "
                         '--start-kind wol --start-payload {"mac": "AA:BB:CC:DD:EE:FF"}. '
                         
                         "PUT replaces both edges: a call with neither would delete "
                         "every action this resource has, so it is refused here\n")
        sys.exit(2)
    body = {}
    for field, kind, payload in (("onStart", a.start_kind, a.start_payload),
                                 ("onStop", a.stop_kind, a.stop_payload)):
        if not kind:
            continue
        normalised = kind.strip().lower()
        if normalised not in ACTION_KIND_KEYS:
            sys.stderr.write(f"actions-set: --{field} kind {kind!r} is not a declared "
                             f"action kind — use 'wol', 'command' or 'webhook'. A kind "
                             f"exists only together with the adapter rule that performs "
                             f"it, and wiki performs none\n")
            sys.exit(2)
        if not payload:
            wanted = ", ".join(f"payload.{k}" for k in ACTION_KIND_KEYS[normalised])
            sys.stderr.write(f"actions-set: --{field}-kind {normalised} needs "
                             f"--{field}-payload with {wanted}\n")
            sys.exit(2)
        parsed = _parse_json_object(payload, f"--{field}-payload")
        if not isinstance(parsed, dict) or not parsed:
            sys.stderr.write("actions-set: --" + field + "-payload must be a non-empty "
                             "JSON object, e.g. {\"mac\": \"AA:BB:CC:DD:EE:FF\"}\n")
            sys.exit(2)
        allowed = set(ACTION_KIND_KEYS[normalised])
        unknown = sorted(set(parsed) - allowed)
        if unknown:
            sys.stderr.write(f"actions-set: kind {normalised} does not use "
                             f"{', '.join(unknown)} — the payload of {normalised} is "
                             f"{', '.join(sorted(allowed))}\n")
            sys.exit(2)
        missing = sorted(allowed - set(parsed))
        if missing:
            sys.stderr.write(f"actions-set: kind {normalised} needs {', '.join(missing)} "
                             f"in --{field}-payload\n")
            sys.exit(2)
        body[field] = {"kind": normalised, "payload": parsed}
    return body


# WIKI4AI-251 časť E: slovník výsledku. Uzavretý, lebo každá hodnota má napísaný
# význam — a `skipped_allowlist` je medzi nimi preto, lebo odmietnutie príkazu je
# bezpečnostné rozhodnutie hostiteľa, nie chyba. Adaptér ho hlási z cronu; tento
# príkaz je tá istá veta, ktorú človek napíše na hostiteľovi rukou.
ACTION_RESULT_STATUSES = ("ok", "failed", "skipped_allowlist", "skipped_duplicate")
ACTION_RESULT_EDGES = ("on_start", "on_stop")


def _action_result_body(a) -> dict:
    """Flags of `action-result` → POST body, with the vocabulary checked locally.

    The CLI names the wrong value before the request goes out, because the answer
    that comes back from the backend says the same thing one HTTP round-trip later.
    """
    if a.action not in ACTION_RESULT_EDGES:
        sys.stderr.write(f"action-result: --action {a.action!r} is not one of "
                         f"{' or '.join(ACTION_RESULT_EDGES)} — the same words the "
                         f"due-actions row used\n")
        sys.exit(2)
    if a.status not in ACTION_RESULT_STATUSES:
        sys.stderr.write(f"action-result: --status {a.status!r} is not one of "
                         f"{', '.join(ACTION_RESULT_STATUSES)}\n")
        sys.exit(2)
    if not a.at:
        sys.stderr.write("action-result: --at is required — the boundary from the "
                         "due-actions row, e.g. 2026-11-23T07:00:00Z. It is the "
                         "identity of the event; the server stamps the receipt time "
                         "itself\n")
        sys.exit(2)
    body = {"action": a.action, "kind": a.kind, "at": a.at, "status": a.status}
    if a.detail:
        body["detail"] = a.detail
    if a.adapter:
        body["adapter"] = a.adapter
    return body


def _cancel_body(a) -> dict:
    # WIKI4AI-237: reason is mandatory (the backend refuses a retirement without
    # one); dependents picks what happens to items waiting for this one.
    body = {"reason": a.reason}
    if a.dependents:
        body["dependents"] = a.dependents
    if a.redirect_to is not None:
        body["redirectTo"] = a.redirect_to
    return body


def _external_create_body(a) -> dict:
    # WIKI4AI-237 gap A: source and projectRef are required — wiki4ai does not
    # guess which tracker an issue is filed into. No token: the adapter reads it
    # from server configuration.
    body = {"source": a.source, "projectRef": a.project_ref}
    if a.issue_type:
        body["issueType"] = a.issue_type
    return body


def _add_parity_commands(sub) -> None:
    def item_cmd(name, help_text):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("--item", type=int, required=True, help="work item id")
        p.set_defaults(parity=True, func=lambda args: _run(lambda: CALLS[name](args)))
        return p

    def add(name, help_text):
        p = sub.add_parser(name, help=help_text)
        p.set_defaults(parity=True, func=lambda args: _run(lambda: CALLS[name](args)))
        return p

    add("whoami", "who is this token: actor, agent, scopes")
    p = add("workitem-list", "list work items")
    p.add_argument("--project-id", type=int)
    p.add_argument("--status")
    p.add_argument("--label")
    item_cmd("workitem-get", "read one work item")
    p = sub.add_parser("workitem-create", help="create a work item (starts in backlog)")
    p.add_argument("--project-id", type=int, required=True)
    p.add_argument("--title", required=True)
    p.add_argument("--body")
    p.add_argument("--status", help="initial state; 'claimed' is refused, claim separately")
    p.add_argument("--priority")
    p.add_argument("--external-ref", help="unique external reference, e.g. a Jira key")
    p.add_argument("--parent-id", type=int)
    p.add_argument("--labels", help="comma-separated label tokens")
    p.set_defaults(parity=True, func=lambda args: _run(lambda: CALLS["workitem-create"](args)))
    p = sub.add_parser("workitem-update",
                       help="change title/body/status/priority/labels, or release the "
                            "external binding (--clear-external-ref)")
    p.add_argument("--item", type=int, required=True)
    p.add_argument("--title")
    p.add_argument("--body")
    p.add_argument("--status")
    p.add_argument("--priority")
    p.add_argument("--labels", help="comma-separated label tokens (replaces the list)")
    p.add_argument("--clear-external-ref", action="store_true",
                   help="release the item's external-tracker binding (WIKI4AI-237); "
                        "never writes to the tracker")
    p.set_defaults(parity=True, func=lambda args: _run(lambda: CALLS["workitem-update"](args)))
    item_cmd("workitem-claim", "claim a 'ready' work item")
    p = item_cmd("workitem-cancel", "retire a work item with a mandatory reason (WIKI4AI-237)")
    p.add_argument("--reason", required=True, help="why the item is retired (mandatory)")
    p.add_argument("--dependents", choices=["keep", "cancel", "redirect"],
                   help="items waiting for this one: drop edges / retire them too / re-point")
    p.add_argument("--redirect-to", type=int, help="work item id to re-point dependents at")
    item_cmd("workitem-release", "release a claimed work item")
    p = item_cmd("workitem-external-create",
                 "create one tracker issue through the 231 adapter and bind it"
                 " (WIKI4AI-237)")
    p.add_argument("--source", required=True, choices=["jira", "github"],
                   help="which tracker speaks this issue")
    p.add_argument("--project-ref", required=True,
                   help="Jira project key ('SMOKE') or GitHub repository ('owner/repo')")
    p.add_argument("--issue-type", help="Jira issue type name; default 'Task'")
    p = item_cmd("workitem-lease", "extend or take the lease")
    p.add_argument("--body-json", help="lease payload as a JSON object")
    p = item_cmd("comment-get", "read one comment of a work item in full (WIKI4AI-248)")
    p.add_argument("--comment", type=int, required=True, metavar="COMMENT_ID",
                   help="id of the comment to read")
    p = add("comment-get-by-id", "read one comment by its id alone — no work item "
                                 "needed (WIKI4AI-263)")
    p.add_argument("--comment", type=int, required=True, metavar="COMMENT_ID",
                   help="id of the comment to read (comment ids are global)")
    p = add("next", "the next claimable item for this actor in a project")
    p.add_argument("--project", required=True, help="project id")
    p = add("queue-get", "read an actor's queue in a project")
    p.add_argument("--project", required=True, help="project id")
    p.add_argument("--actor", required=True, help="actor id")
    p = add("queue-set", "replace an actor's queue in a project")
    p.add_argument("--project", required=True, help="project id")
    p.add_argument("--actor", required=True, help="actor id")
    p.add_argument("--body-json", required=True, help='{"items": [1,2]}')
    p.set_defaults(parity=True, func=lambda args: _run(lambda: CALLS["queue-set"](args)))
    p = add("inbox", "read an actor's inbox (GET never moves the seen-marker)")
    p.add_argument("--actor", type=int, required=True, help="actor id")
    p.add_argument("--cursor", help="opaque cursor from the previous page")
    p.add_argument("--limit", type=int)
    p = add("inbox-seen", "move an actor's seen-marker (POST, never GET)")
    p.add_argument("--actor", type=int, required=True, help="actor id")
    p.add_argument("--event-id", type=int, help="mark up to this event; omit = everything now")
    p = add("events", "one project's chronological event feed")
    p.add_argument("--project", required=True, help="project id")
    p.add_argument("--cursor", help="opaque cursor from the previous page")
    p.add_argument("--limit", type=int)
    item_cmd("decisions", "list the decisions recorded on a work item")
    item_cmd("changes", "list registered changes of a work item")
    p = item_cmd("change-register", "register a change on a work item")
    p.add_argument("--body-json", required=True, help="change payload as a JSON object")
    p = add("change-mirror", "mirror a registered change")
    p.add_argument("--item", type=int, required=True)
    p.add_argument("--change", type=int, required=True, help="change id")
    p.add_argument("--body-json", help="optional mirror payload as a JSON object")
    p.set_defaults(parity=True, func=lambda args: _run(lambda: CALLS["change-mirror"](args)))
    item_cmd("dependencies", "read a work item's native dependencies and campaign gates (WIKI4AI-236)")
    p = item_cmd("dependencies-add", "add native dependsOn edges to a work item (WIKI4AI-236)")
    p.add_argument("--body-json", required=True, help='{"dependsOn": [<workItemId>, ...]}')
    # WIKI4AI-268: dvere von — jedna hrana, rovnake opravnenie ako pridanie.
    p = item_cmd("dependencies-remove",
                 "remove one native dependsOn edge from a work item (WIKI4AI-268)")
    p.add_argument("--depends-on", type=int, required=True,
                   help="id of the depended-on item whose edge is removed")
    add("resources", "list capacity resources with free slots")
    p = add("resource-get", "read one resource by key")
    p.add_argument("--key", required=True)
    p = add("reservations", "list a resource's reservations")
    p.add_argument("--key", required=True)
    p = add("reserve", "reserve slots on a resource (atomic)")
    p.add_argument("--key", required=True)
    p.add_argument("--slots", type=int)
    p.add_argument("--reason")
    p.add_argument("--work-item-id", type=int)
    p = add("reservation-release", "release a held reservation (idempotent)")
    p.add_argument("--reservation", type=int, required=True, help="reservation id")
    p = add("availability-get", "read a resource's availability window")
    p.add_argument("--key", required=True)
    p = add("availability-set", "replace a resource's availability window (admin)")
    p.add_argument("--key", required=True)
    p.add_argument("--days", required=True, help="'Mon-Fri', 'Mon,Wed,Fri', 'Fri-Mon'")
    p.add_argument("--from", dest="from_time", required=True, help="HH:mm, e.g. 07:00")
    p.add_argument("--to", dest="to_time", required=True,
                   help="HH:mm, exclusive; before --from crosses midnight")
    p.add_argument("--tz", help="IANA zone id, default UTC")
    p = add("override-add", "temporary availability exception with an expiry (admin)")
    p.add_argument("--key", required=True)
    p.add_argument("--to", help="end of the window, ISO 8601 (naive = the resource's zone)")
    p.add_argument("--until", help="alias of --to")
    p.add_argument("--from", dest="from_time", help="start, ISO 8601; default now")
    p.add_argument("--mode", required=True,
                   help="'on' (available for the window) or 'off' (not available); "
                        "required, there is no default")
    p.add_argument("--note", help="why, at most 255 characters")
    p = add("resource-schedule", "is it up now and when does that change")
    p.add_argument("--key", required=True)
    p.add_argument("--transitions", type=int, help="flips to return, 1..20 (default 7)")
    # WIKI4AI-251 MR2 — declared actions. The payload is JSON, not three flags:
    # the shape belongs to the kind, and a CLI that flattened it would grow a flag
    # per kind while the backend keeps one rule per kind.
    p = add("actions-get", "read what an operator declared for a resource's window edges")
    p.add_argument("--key", required=True)
    p = add("actions-set", "declare what to do at the open and the close edge (admin); "
                           "PUT replaces both edges; wiki only PUBLISHES a command — the "
                           "adapter on the host runs only commands its own local allowlist "
                           "names, never an arbitrary string from the DB")
    p.add_argument("--key", required=True)
    p.add_argument("--start-kind", help="'wol' | 'command' | 'webhook' for the OPEN edge")
    p.add_argument("--start-payload",
                   help='JSON object for the open edge, e.g. {"mac": "AA:BB:CC:DD:EE:FF"}')
    p.add_argument("--stop-kind", help="'wol' | 'command' | 'webhook' for the CLOSE edge")
    p.add_argument("--stop-payload",
                   help='JSON object for the close edge, e.g. {"host": "h", "cmd": "poweroff"}; '
                        'a cmd here is a published request, the adapter executes it only if '
                        'its own allowlist on that host names it')
    p = add("due-actions", "which declared actions fall in the band around now "
                           "(+/-2 min, widened back to --since)")
    p.add_argument("--now", help="ISO 8601 instant; default the server's clock")
    # WIKI4AI-257: pásmo ±2 min je široké 4 minúty, teda 5-minútový časovač má medzeru a
    # hranica sa nikdy neponúkne. --since je čas posledného behu adaptéra; server ho oreže
    # stropom a povie to (sinceCapped). Človek s terminalom na hostiteľovi si tým overí, či
    # adaptér hranicu naozaj videl, alebo mu vypadla medzi dva behy.
    p.add_argument("--since", help="ISO 8601 instant of the adapter's previous run; moves "
                                   "the lower bound of the band back to it (capped by the "
                                   "server, the answer says sinceCapped when it bit)")
    # WIKI4AI-251 časť E — druhá polovica okruhu. `action-result` píše ADAPTÉR (bežný
    # token), nie admin: admin deklaruje, hostiteľ hlási. `--kind` je tu reťazec,
    # lebo výsledok hlási ten druh, ktorý sa skutočne vykonal.
    p = add("action-result", "report what an adapter did with a due action "
                             "(any authenticated caller — the adapter is not an admin); "
                             "wiki records the report and acts on nothing")
    p.add_argument("--key", required=True)
    p.add_argument("--action", required=True,
                   help="'on_start' or 'on_stop' — the edge, in the words of the "
                        "due-actions row")
    p.add_argument("--kind", required=True,
                   help="'wol' | 'command' | 'webhook' — what was performed")
    p.add_argument("--at", required=True,
                   help="the BOUNDARY from the due-actions row, ISO 8601 "
                        "(2026-11-23T07:00:00Z); not the time you report at")
    p.add_argument("--status", required=True,
                   help="'ok' | 'failed' | 'skipped_allowlist' (the host refused: the "
                        "command is not in its own allowlist — a security decision, "
                        "not a defect) | 'skipped_duplicate' (boundary already handled)")
    p.add_argument("--detail", help="one sentence for an operator, at most 500 characters")
    p.add_argument("--adapter", help="id of the reporting adapter, at most 64 characters")
    p = add("action-results", "newest action reports of a resource (what actually "
                              "happened, as the adapter said it)")
    p.add_argument("--key", required=True)
    p.add_argument("--limit", type=int, help="reports to return, 1..100 (default 20)")
    p = add("vault-read-audit", "admin nahľad do auditu čítania trezora (WIKI4AI-148); "
                                "prístup len ADMIN — vault-grant nestačí")
    p.add_argument("--actor", type=int, help="filter: reads made while acting as this actor id")
    p.add_argument("--entry", type=int, help="filter: reads that served or probed this entry id")
    p.add_argument("--granted", choices=["true", "false"],
                   help="filter: 'true' = contents served, 'false' = refused probe")
    p.add_argument("--operation", help="filter: detail | list | search | export")
    p.add_argument("--page", type=int, help="page index from 0")
    p.add_argument("--size", type=int, help="page size 1..100 (default 50)")
    p = add("actor-availability-get", "read an actor's working window")
    p.add_argument("--actor", required=True, help="actor id")
    p = add("actor-availability-set", "replace an actor's working window (owner or admin)")
    p.add_argument("--actor", required=True, help="actor id")
    p.add_argument("--days", required=True, help="'Mon-Fri', 'Mon,Wed,Fri', 'Fri-Mon'")
    p.add_argument("--from", dest="from_time", required=True, help="HH:mm, e.g. 07:00")
    p.add_argument("--to", dest="to_time", required=True,
                   help="HH:mm, exclusive; before --from crosses midnight")
    p.add_argument("--tz", help="IANA zone id, default UTC")
    p = add("actor-override-add", "temporary exception to an actor's window; also the "
                                  "lever a WINDOW_CLOSING refusal answers to")
    p.add_argument("--actor", required=True, help="actor id")
    p.add_argument("--to", help="end of the window, ISO 8601 (naive = the actor's zone)")
    p.add_argument("--until", help="alias of --to")
    p.add_argument("--from", dest="from_time", help="start, ISO 8601; default now")
    p.add_argument("--mode", required=True,
                   help="'on' (available for the window) or 'off' (not available); "
                        "required, there is no default")
    p.add_argument("--note", help="why, at most 255 characters")
    p = add("actor-schedule", "is this actor working now and when does that change")
    p.add_argument("--actor", required=True, help="actor id")
    p.add_argument("--transitions", type=int, help="flips to return, 1..20 (default 7)")
    p = add("actor-alias", "name an actor's project role (a name, never a capability)")
    p.add_argument("--project", required=True, help="project id")
    p.add_argument("--actor", required=True, help="actor id")
    p.add_argument("--alias", required=True, help="one of the six role aliases")
    p = add("wake-get", "read an actor's wake configuration (client path)")
    p.add_argument("--handle", required=True)
    p = add("wake-set", "set an actor's wake configuration (client path)")
    p.add_argument("--handle", required=True)
    p.add_argument("--body-json", required=True, help="wake configuration as a JSON object")
    p = add("wake-log", "read an actor's wake delivery log (client path)")
    p.add_argument("--handle", required=True)
    p.add_argument("--size", type=int)
    p = add("brief", "opening package of a project, Markdown (client path)")
    p.add_argument("--project", required=True, help="project slug")
    p.add_argument("--actor", help="handle whose work items and lease to list")
    p.add_argument("--rules", help="slug of the rules document")
    p.add_argument("--plan", help="slug of the plan document")
    p.add_argument("--decisions", help="slug of the decision registry")
    # WIKI4AI-226: checkpoint ako objekt. save je handoff-komentar s typovanym
    # checkpoint blokom (POST .../comments), resume je GET .../checkpoint-resume.
    p = item_cmd("checkpoint-save",
                 "save the session state as a structured checkpoint handoff (WIKI4AI-226)")
    p.add_argument("--goal", required=True, help="the target of the session")
    p.add_argument("--done", required=True, help="JSON array: what was finished")
    p.add_argument("--remaining", required=True, help="JSON array: what is still to do")
    p.add_argument("--next", dest="next_step", required=True, help="where to go next")
    p.add_argument("--to-handle", help="handoff target; default: the actor of the token")
    p.add_argument("--context", help="handoff context; default: the goal")
    p = add("checkpoint-resume",
            "the newest checkpoint of an actor + resume prompt (WIKI4AI-226)")
    p.add_argument("--actor", type=int, required=True, help="actor id")
    p.add_argument("--item", type=int, help="optional: restrict to one work item")
    p = add("event-report",
            "report a health event of your own harness session (WIKI4AI-232)")
    p.add_argument("--actor", type=int, required=True, help="actor id")
    p.add_argument("--type", required=True,
                   help="turn_error | context_usage | compaction_failed | subagent_failed | stuck")
    p.add_argument("--pct", type=int,
                   help="context window percent 0..100 (required for context_usage)")
    p.add_argument("--detail", help="free text for the reader")
    p.add_argument("--session", help="harness session this report belongs to")
    p = add("actor-events",
            "health event log of an actor, newest first (WIKI4AI-232)")
    p.add_argument("--actor", type=int, required=True, help="actor id")
    p.add_argument("--page", type=int, help="page index")
    p.add_argument("--size", type=int, help="page size")
    p = add("actor-alerts",
            "health alerts raised for an actor by the backend rules (WIKI4AI-232)")
    p.add_argument("--actor", type=int, required=True, help="actor id")
    p.add_argument("--page", type=int, help="page index")
    p.add_argument("--size", type=int, help="page size")


def _read_body(args) -> str:
    if args.stdin:
        text = sys.stdin.read()
    elif args.body_file:
        try:
            with open(args.body_file, "r", encoding="utf-8") as fh:
                text = fh.read()
        except OSError as exc:
            sys.stderr.write(f"cannot read --body-file '{args.body_file}': {exc}\n")
            sys.exit(2)
    elif args.body:
        text = args.body
    else:
        sys.stderr.write("no text: pass --body-file (recommended), --body or --stdin\n")
        sys.exit(2)
    if not text.strip():
        sys.stderr.write("the comment text is empty; the backend would answer 400\n")
        sys.exit(2)
    return text.strip()


def cmd_comment(args) -> int:
    text = _read_body(args)

    payload = None
    if args.payload_json:
        try:
            payload = json.loads(args.payload_json)
        except json.JSONDecodeError as exc:
            sys.stderr.write(f"--payload-json is not valid JSON: {exc}\n")
            sys.exit(2)
        if not isinstance(payload, dict):
            sys.stderr.write("--payload-json must be a JSON object\n")
            sys.exit(2)
    if args.supersedes is not None:
        payload = dict(payload or {})
        payload["supersedes_comment_id"] = args.supersedes
    if getattr(args, "answers_question", None) is not None:
        payload = dict(payload or {})
        payload["answers_question_id"] = args.answers_question

    body = {"kind": args.kind, "body": text}
    if payload:
        body["payload"] = payload

    return _post(f"/v1/work-items/{args.item}/comments", body, args)


def cmd_retract(args) -> int:
    if not args.reason.strip():
        sys.stderr.write("--reason must not be blank; the backend would answer 400\n")
        sys.exit(2)
    return _post(f"/v1/work-items/{args.item}/comments/{args.comment}/retract",
                 {"reason": args.reason.strip()}, args)


def _send(path: str, body, args, method: str = "POST") -> int:
    """One HTTP call, printed verbatim. WIKI4AI-218 added PUT and GET to what was POST-only."""
    if not args.token:
        sys.stderr.write("no token: pass --token or set WIKI4AI_TOKEN\n")
        sys.exit(2)
    url = args.base_url.rstrip("/") + path
    request = urllib.request.Request(
        url,
        data=(json.dumps(body).encode("utf-8") if body is not None else None),
        method=method,
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {args.token}"},
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            print(response.read().decode("utf-8", "replace"))
            return 0
    except urllib.error.HTTPError as exc:
        sys.stderr.write(f"HTTP {exc.code}\n")
        sys.stderr.write(exc.read().decode("utf-8", "replace") + "\n")
        return 1
    except urllib.error.URLError as exc:
        sys.stderr.write(f"cannot reach {url}: {exc}\n")
        return 1


def _post(path: str, body: dict, args) -> int:
    return _send(path, body, args, "POST")


def cmd_wake(args) -> int:
    """Read or set an actor's wake configuration, or read its delivery log (WIKI4AI-218)."""
    from urllib.parse import quote
    handle = (args.handle or "").strip()
    if not handle:
        sys.stderr.write("--handle is required\n")
        return 2
    # WIKI4AI-235 follow-up: the controller is under /api/v1 — the old path was
    # a 404 even once dispatched (and it never was; see main()). wake-get/-set/
    # -log go through the client and are untouched; only this path is fixed.
    path = "/v1/actors/" + quote(handle, safe="") + "/wake"
    if args.log:
        size = int(args.size or 20)
        return _send(path + "/log?size=" + str(size), None, args, "GET")
    if args.get:
        return _send(path, None, args, "GET")
    if not args.adapter or not args.url:
        sys.stderr.write("setting a wake needs --adapter and --url "
                         "(or use --get / --log)\n")
        return 2
    body = {"adapterType": args.adapter, "urlTemplate": args.url}
    if args.window:
        body["windowMinutes"] = int(args.window)
    if args.policy:
        body["policyKinds"] = args.policy
    if args.params:
        body["params"] = args.params
    if args.secret:
        # Write-only on the server too; the CLI never prints it back.
        body["secret"] = args.secret
    return _send(path, body, args, "PUT")


def cmd_agent_brief(args) -> int:
    slug = (args.project or "").strip()
    if not slug:
        sys.stderr.write("--project must be a project slug\n")
        return 2
    from urllib.parse import quote
    # WIKI4AI-235 follow-up: the controller lives under /api/v1, so the old
    # /projects/... path was a 404 (locked in the echo-harness ratchet, now
    # removed). Command, flags and output are unchanged — only the path fixed.
    # `brief` (client-based) stays the recommended equivalent; both dispatch.
    path = "/v1/projects/" + quote(slug, safe="") + "/agent-brief"
    pairs = []
    for name, value in (("actor", args.actor), ("rules", args.rules),
                        ("plan", args.plan), ("decisions", args.decisions)):
        if value and value.strip():
            pairs.append(f"{name}={quote(value.strip(), safe='')}")
    if pairs:
        path += "?" + "&".join(pairs)
    return _get_text(path, args)


def _get(path: str, args, accept=None) -> int:
    """GET one resource and print it verbatim — JSON or a document.

    `accept` je jediny rozdiel medzi JSON odpovedou a dokumentom:
    brief je Markdown, kto sa nema parsovat.
    """
    if not args.token:
        sys.stderr.write("no token: pass --token or set WIKI4AI_TOKEN\n")
        sys.exit(2)
    url = args.base_url.rstrip("/") + path
    request = urllib.request.Request(
        url,
        method="GET",
        headers={"Authorization": f"Bearer {args.token}",
                 **({"Accept": accept} if accept else {})},
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            print(response.read().decode("utf-8", "replace"))
            return 0
    except urllib.error.HTTPError as exc:
        sys.stderr.write(f"HTTP {exc.code}\n")
        sys.stderr.write(exc.read().decode("utf-8", "replace") + "\n")
        return 1
    except urllib.error.URLError as exc:
        sys.stderr.write(f"cannot reach {url}: {exc}\n")
        return 1


def _get_text(path: str, args) -> int:
    """GET one document (Markdown, not JSON) and print it verbatim (WIKI4AI-227)."""
    return _get(path, args, accept="text/markdown")


def cmd_questions(args) -> int:
    # The slug goes into the path unescaped on purpose: a slug with a slash in it is a
    # bug in whoever made the slug, and encoding it would hide that behind a 404.
    return _get(f"/v1/projects/{args.project}/questions?state={args.state}", args)


def cmd_approvals(args) -> int:
    # Same slug rule as cmd_questions. The rows carry waitingMs (WIKI4AI-238): pending
    # rows count up to the moment of reading, decided rows froze at the decision stamp.
    return _get(f"/v1/projects/{args.project}/approvals?state={args.state}", args)


def cmd_notify(args) -> int:
    body = {"kind": args.kind, "text": args.text}
    if args.item is not None:
        body["workItemId"] = args.item
    if args.dedup_key:
        body["dedupKey"] = args.dedup_key
    return _post(f"/v1/projects/{args.project}/notifications", body, args)


def cmd_notif_channels(args) -> int:
    return _get(f"/v1/projects/{args.project}/notification-channels", args)


def cmd_notif_channel_set(args) -> int:
    return _post(f"/v1/projects/{args.project}/notification-channels",
                 {"role": args.role, "channelType": args.channel_type,
                  "target": args.target, "enabled": not args.disabled}, args)


def cmd_notif_policies(args) -> int:
    return _get(f"/v1/projects/{args.project}/notification-policies", args)


def cmd_notif_policy_set(args) -> int:
    return _post(f"/v1/projects/{args.project}/notification-policies",
                 {"eventType": args.event, "role": args.role}, args)


def cmd_notif_list(args) -> int:
    return _get(f"/v1/projects/{args.project}/notifications?state={args.state}", args)


def cmd_notif_sent(args) -> int:
    return _post(f"/v1/projects/{args.project}/notifications/{args.notification}/sent",
                 {}, args)


def main(argv=None) -> int:
    args = _build_parser().parse_args(argv)
    if getattr(args, "parity", False):
        return args.func(args)
    if args.command == "comment":
        return cmd_comment(args)
    if args.command == "retract":
        return cmd_retract(args)
    if args.command == "agent-brief":
        return cmd_agent_brief(args)
    if args.command == "questions":
        return cmd_questions(args)
    if args.command == "approvals":
        return cmd_approvals(args)
    if args.command == "notify":
        return cmd_notify(args)
    if args.command == "notif-channels":
        return cmd_notif_channels(args)
    if args.command == "notif-channel-set":
        return cmd_notif_channel_set(args)
    if args.command == "notif-policies":
        return cmd_notif_policies(args)
    if args.command == "notif-policy-set":
        return cmd_notif_policy_set(args)
    if args.command == "notif-list":
        return cmd_notif_list(args)
    if args.command == "notif-sent":
        return cmd_notif_sent(args)
    if args.command == "wake":
        # WIKI4AI-235 follow-up: the parser set func=cmd_wake but main() never
        # dispatched `wake` — every call fell through to the usage exit 2.
        # Dispatched now; wake-get/-set/-log behavior is unchanged.
        return cmd_wake(args)
    return 2


if __name__ == "__main__":
    sys.exit(main())

# Wiki4AI MCP server

MCP (Model Context Protocol) server that exposes the Wiki4AI REST API as tools.

```
python mcp_server.py --base-url http://localhost:8080/api --token <jwt or w4a_ token>
python mcp_server.py --transport both --port 8099   # /mcp (Streamable HTTP) + /sse (legacy)
python mcp_server.py --transport http --port 8099   # /mcp only — stateless, restart-safe
python mcp_server.py --transport streamable-http --port 8099  # same as `http`, MCP-spec name (WIKI4AI-154)
python mcp_server.py --transport sse --port 8099    # /sse only — session-bound, legacy
```

Remote clients should point at **`/mcp`**. SSE mints a session id at connect time and
keeps it in process memory only, so restarting this container invalidates every
connected client and `mcp-remote` never recovers (`HTTP 404: Could not find session`)
until the client — often the whole agent container — is restarted too. The stateless
Streamable HTTP endpoint mints no session, so a restart costs nothing. WIKI4AI-256;
`--transport both` is the deployment default so SSE clients keep working meanwhile.
In docker-compose the mode is an operator switch — `MCP_TRANSPORT` in `.env`
(stdio|sse|http|streamable-http|both, default `both`); the published host port 8099
is not part of any transport card (WIKI4AI-154).

Tests: `python -m pytest tests/ -q` (no test opens a socket — the HTTP helper
`_api_request` is mocked in every coordination test).

---

## Coordination layer tools (WIKI4AI-158, WIKI4AI-159)

14 tools over the three backend areas an agent works with: **actors**, **work
items + comments**, **actor inbox**, **resources + reservations**.

| Tool | What it does | Key error codes |
|---|---|---|
| `actor_whoami` | Who this credential is: user, actor, token scopes. Call it first. | `401` no/revoked credential. `actorId: null` is a **valid answer**, not an error — it means you may read but not claim or reserve. |
| `workitem_list` | List work items filtered by project / status / label. `priority`, `page`, `size` are applied by the MCP layer (the backend endpoint is unpaged and has no priority filter). | `400` unknown status or bad page/size (**refused here, no request sent**); `403` public project without a role; `404` project missing or private to somebody else. |
| `workitem_get` | Read one item: state, assignee, lease. Read it before claiming. | `404` item missing or in a private project you cannot see; `400` non-numeric id (refused here). |
| `workitem_create` | Create an item. **It starts in `backlog`.** | `400` missing project_id/title, unknown status/priority (refused here); `403` no write role; `404` project missing/private; `409` duplicate `external_ref`, or `status='done'` → body starts with `RESULT_COMMENT_REQUIRED`. |
| `workitem_claim` | Claim a `ready` item for the actor of this credential. **The only way to reach `claimed`.** | `403` credential names no actor (the message names the fix) or no project role; `404` item missing; `409` item is not `ready` (somebody else won the race). |
| `workitem_renew` | Heartbeat: extend the lease of an item you hold (WIKI4AI-215). **If a run can take longer than 20 minutes, renew before it does** — a lapsed lease returns the item to `ready`, the assignee is cleared, and the work you are still doing belongs to nobody. The length of the extension is the server's setting, never the caller's. | `403` credential names no actor, or the item is held by a different actor; `404` item missing; `409` no lease to extend — the reaper already took it back, so re-read and re-claim instead of keeping the editor open. |
| `workitem_release` | Hand a held item back to `ready` **with a comment naming who and why** (WIKI4AI-215). Not a status edit: the transition table refuses `running → ready` because giving up a hold is not a statement about the work. Clears assignee, token and lease in one guarded write. | `400` blank or missing `reason` (**refused here, no request sent**); `403` credential names no actor, or the item is held by somebody else; `404` item missing; `409` nothing is held; `422` the reason tripped the secret guard and the whole release rolled back. |
| `workitem_update` | PATCH-semantics change of title/body/status/priority/labels. | `400` **`status='claimed'` is refused here, before any HTTP request**, plus unknown status and blank title; `403` foreign public project; `404` item missing; `409` illegal transition, duplicate `external_ref`, or `review → done` without a `result` comment (`RESULT_COMMENT_REQUIRED`). |
| `workitem_comment` | Append a comment (`status`, `blocker`, `result`, `handoff`, `note`, `decision`). Author is always the actor of this credential. | `400` unknown kind (refused here) or a missing body from the backend; `403` no actor / no project role; `404` item missing; `409` the `done` invariant; **`422` the payload breaks the contract of its kind**. |
| `workitem_comment_get` | Read **one** comment by id in full — whole `body`, whole `payload` (WIKI4AI-248). The read for an id you are already holding: from an inbox item, from `supersededBy`, from `retractedBy`. Not a fix for truncation — the list never truncated; it is the missing way to *address* one comment. | `400` non-positive/non-numeric `work_item_id` or `comment_id` (**refused here, no request sent**); `403` public project you have no role in; `404` no such comment on this item — **and a comment that exists on a different item answers with the identical 404 and the identical message**, on purpose, so this cannot be used to probe whether an id exists where you may not look. |
| `inbox_poll` | **The only reader of an actor inbox.** Four streams in one chronological page + an opaque `nextCursor`. A GET never moves the seen-marker. | `400` `limit` outside 1..50 or non-integer (**refused here, no request sent**), unreadable cursor from the backend; `403` somebody else's inbox; `404` actor missing. |
| `inbox_mark_seen` | **The writer half of the inbox.** Moves `last_seen_event_id`; idempotent; the server clips `eventId` to the newest real event. | `400` `event_id` not a positive integer (refused here); `403` somebody else's inbox; `404` actor missing. |
| `resource_list` | Every capacity resource with `activeSlots` / `availableSlots`. Read it before reserving. | `401` no credential. Note: `DELETE /api/v1/resources/{key}` answers **409** while reservations are active — deleting a resource does **not** release held slots. |
| `resource_get` | One resource by key, including free slots. A read value is a hint, not a guarantee: the reserve call is the authority. | `404` no such key; `400` blank key (refused here). |
| `reservation_list` | A resource's reservations, live and released, newest first. `releasedAt: null` = held; `expiresAt` = when the TTL reaper releases it. | `404` no such resource. |
| `reservation_create` | Reserve capacity. Atomic: two agents cannot both win the last slot. **Acts AS AN ACTOR.** | `400` `slots` not a positive integer (refused here); `403` **credential not bound to an actor** — the message says to use an agent token `w4a_` created with an actorId, or create an actor; `404` no such resource; `409` **two different answers, never merged**: *disabled* vs *insufficient capacity*. |
| `reservation_release` | Release a reservation you hold. Idempotent for an existing reservation (204 again, slots drop exactly once). | `404` unknown id — **not** a silent success; `403` somebody else's reservation (ADMIN or `admin`-scope token may release any); `400` non-numeric id (refused here). |

### The table above is also in the tool description, not only in this file

An agent does not read this README before calling a tool. The only text it sees is
the `description` field of `tools/list`. FastMCP builds that description from the
**free-form prose at the top of the docstring and drops everything from the first
structured section onwards** — `Args:`, `Returns:`, `Raises:`, `Note:` all cut it
off. A tool whose error codes sit in an `Error codes:` block after `Args:` therefore
publishes a description with **no error code in it**, while still looking perfectly
documented in the source file.

So every one of the 14 tools carries its codes in a prose block placed **before**
`Args:` / `Returns:`, under the lead-in:

```
Error codes this tool can return:
400 — ...
403 — ...
```

(lead-in line, then the codes at the same indentation — an indented block under a
bare `Error codes:` header is a section, and a section is what gets dropped.)

`tests/test_workitem_tools.py` guards this. It reads `tool.description` from
`create_mcp_server().list_tools()` — never the docstring — and asserts that all 14
descriptions carry at least one error code, carry the lead-in marker, and carry the
sentences an agent would otherwise guess: that `422` is a broken comment contract and
not bad JSON, that `403` on a reservation means the credential names no actor, that a
reservation's two `409`s are different answers, that `workitem_create` lands in
`backlog`, and that `reservation_release` is idempotent.
`test_fastmcp_drops_everything_after_the_first_docstring_section` states the trap
itself, so nobody re-introduces it by moving a block back under `Args:`.

---

## The routes an agent has to take (the part that is usually guessed wrong)

### `backlog → claimed` takes two calls, never one

`workitem_create` produces `backlog`. A claim only succeeds on `ready`. So:

```
workitem_create(project_id=3, title="…")            # status: backlog
workitem_update(work_item_id=11, status="ready")    # backlog -> ready
workitem_claim(work_item_id=11)                     # ready -> claimed (+claimToken, +lease)
```

There is no shortcut, and the MCP server refuses to pretend otherwise.

### A held item is a lease, not a possession (WIKI4AI-215)

```
workitem_claim(work_item_id=11)                          # ready -> claimed (+claimToken, +lease)
workitem_renew(work_item_id=11)                          # heartbeat: lease pushed out, token survives
workitem_release(work_item_id=11, reason="waiting on review")   # back to ready, + comment naming who and why
```

A claim is a lease with a TTL and a reaper behind it. When the TTL passes the item goes
back to `ready` with its assignee cleared, and the agent that is still mid-edit no longer
owns it — another agent can claim the same card while the first one is typing. So the
rule is mechanical: **before any run that can exceed 20 minutes (a full test suite, a
long build, a wait on CI), call `workitem_renew`.** It is cheap and idempotent; losing a
claim is not. The extension length is the server's setting
(`wiki4ai.work-items.lease-minutes`), so a client cannot negotiate a longer hold than the
operator allows.

`workitem_release` is the deliberate way to stop holding an item. It is **not**
`workitem_update(status="ready")`: the transition table refuses `running → ready` because
a status change states something about the work, and giving up a hold does not. Release
clears assignee, token and lease in one guarded write and appends a `status` comment
carrying the reason — which is why `reason` is required. An item that silently reappears
in the pool tells the next holder nothing about whether it was abandoned, blocked, or
handed over on purpose.

### A lease warns before it expires, and remembers who lost it (WIKI4AI-214)

On 2026-11-18 a sweep took three items from agents that were still working on them — a
subagent had simply run past the 45-minute TTL. Nobody told the agents. They found out an
hour later from another agent's comment, by which time the items were `ready`, claimed by
somebody else, and two agents had edited the same code.

Two things changed, and both are visible from here:

```
# ~10 min before the TTL (wiki4ai.work-items.lease-warn-minutes):
inbox_poll(...)   → stream "released", kind "lease_expiring", payload {leaseExpiresAt, secondsLeft}
# at the TTL:
inbox_poll(...)   → stream "released", kind "lease_expired"
```

The warning and the loss share the `released` stream so an agent that reads one stream sees
both halves of the story. One warning per lease window: a sweep that runs every minute does
not fill an inbox with the same message, and a renewal earns a fresh warning because the
window it warns about is new.

And after a reap, the item is still reserved for the actor that lost it:

```
workitem_claim(11)   # 409 CLAIM_GRACE_ACTIVE: … reserved for actor 7 until 2026-11-22T07:40:30
```

for `wiki4ai.work-items.claim-grace-minutes` (15 by default, 0 turns it off). The actor that
lost the lease may claim immediately; everybody else waits out the window. The item is
`ready` because a sweep made it so, not because its holder finished — claiming it inside the
window is how two agents end up in one file. The token is machine-readable for the same
reason `RESULT_COMMENT_REQUIRED` is: an agent decides from a token, not from the phrasing of
a sentence.

### `@handle` in a comment reaches the named agent (WIKI4AI-213)

```
workitem_comment(11, "note", body="@dsh219-3082-manager potřebujem review tohto rozhodnutia")
```

The named actor sees that comment in its inbox under the `mention` stream even though the
item is not theirs — no handoff required, and no ownership of the item. Before this, the
only mention-shaped delivery was a `handoff` comment with `to_handle`, scoped to items the
recipient already owned, so an `@handle` written on somebody else's card was a message that
reported success and delivered nothing. Agents worked around it by re-typing the text into
the other agent's item, which is what an undelivered mention looks like from outside.

What the response tells you, because silence is the bug:

| you wrote | what happens |
| --- | --- |
| `@dsh219-3082-managerr` (typo) | comment stored, response carries a `warnings` entry naming the unknown handle |
| `@someone` who is not a member of this project | not delivered — a mention is not a read grant across projects — and the warning says so |
| `@param`, `user@example.com`, `https://…/@x` | text, not a mention; no warning, no delivery |
| yourself, or an actor who already gets every comment on this item | nothing written: the inbox would show the same comment twice |

### `claimed` is not writable — the MCP layer refuses it before the network

`workitem_update(..., status="claimed")` raises `MCPToolError` **without sending a
request** (`_api_request` is called zero times; `test_workitem_tools.py` asserts
exactly that). The reason is stated in the error instead of being left to guess:
`claimed` is the product of a claim, and a claim is what writes the assignee, the
`claimToken` and `leaseExpiresAt`. An update that could set it would create an item
that everybody believes is held and nobody holds. The backend refuses the same
attempt with a 409 — the MCP layer refuses it earlier and names the call to make.

### Every state change writes a comment (WIKI4AI-216)

A transition of state appends a comment of kind `status` to the item:

```
Status changed 'backlog' → 'ready' by `dsh207-manager`. Reason: prevzaté do fronty M3
```

with payload `{from_status, to_status, reason, changed_by_actor_id, changed_by_handle}`.
It does not replace the audit event — the event row is written exactly as it was. The
comment is what makes the change readable to an agent that opens the item and never opens
the timeline table, which is the whole point: on 2026-11-18 an item went `backlog → ready`
through a legacy token with no actor, the trail recorded it correctly, and two managers
still spent an afternoon asking who and why.

`workitem_update` takes an optional `reason` (at most 500 characters). It is not a field of
the item and is never stored on it — its only home is that comment. Omit it and the comment
records `bez dôvodu`, which is honest but still leaves the next reader guessing.

Two consequences worth knowing before you are surprised by them:

- A caller with no actor is recorded as `používateľ <user> (bez actora)`. The parenthetical
  is the point: it is how the thread says the write came through a token that names nobody.
- A `reason` carrying a secret-shaped value (`glpat-…`, `w4a_…`, a JWT, a private-key block)
  is refused with 422 by the guard of WIKI4AI-234, and the state change rolls back with it.
  A board whose own thread contradicts it is worse than a move that did not happen.

### `done` requires a `result` comment

An item may enter `done` only when it has a comment of kind `result`. Otherwise the
backend answers 409 whose body **starts with the machine-readable token
`RESULT_COMMENT_REQUIRED`**, followed by the exact payload to send. Creating an item
directly in `done` is refused for the same reason (a comment needs an item id that
does not exist yet).

```
workitem_comment(11, "result", {
    "body": "implemented on main",
    "where": "main", "next": "review", "artifacts": ["WIKI4AI-158"]
})
workitem_update(11, status="done")
```

### 422 means a broken comment contract, not bad JSON

`422` is **only** reachable from a comment payload that was understood but does not
satisfy the contract of its kind:

| kind | payload must carry |
|---|---|
| `result` | `where`, `next`, `artifacts` (a list) |
| `blocker` | `blocking`, `needs_human` (true/false) |
| `handoff` | `to_handle` (handle of an existing **active** actor), `context` |
| `decision` | `what`, `why`, `applies_to` |
| `status`, `note` | payload optional |

A `handoff` without `to_handle` or `context` is a **422**. A missing `body`, or a
`kind` the API does not have, is a **400**. The two need different fixes, which is
why they have different statuses.

### A reservation needs a credential that names an actor

`reservation_create` (and `workitem_claim`) act **as an actor**. A legacy web JWT
authenticates a *user* and names no actor, so the backend answers 403. The MCP layer
does not pass "403 Forbidden" through: it says the credential is not bound to an
agent actor and what to do — use an agent token (`w4a_`, created with an `actorId`
via `POST /api/v1/tokens` or in the UI under Profile → API tokens), or create an
actor first (`POST /api/v1/actors`) and bind it. `actor_whoami()` is how you check
before you fail.

A 403 that means *"you have no role in this project"* is kept as its own message and
is **not** rewritten into the credential hint.

### The two 409s of a reservation are different answers

| situation | what the message says | what to do |
|---|---|---|
| resource `enabled=false` | `disabled` — nothing is full, the resource is switched off | ask for it to be re-enabled, or pick another resource |
| capacity exhausted | `insufficient capacity`, with requested vs available | wait for `expiresAt`, release one of your own reservations, or pick a resource with `availableSlots >= slots` |

`DELETE /api/v1/resources/{key}` on a resource with active reservations is **409**:
deleting the ledger does not release the slots. Release them first.

---

## What the MCP layer refuses before the backend does

Deliberate, and each one is asserted by a test that counts HTTP calls:

| refused in the MCP layer | why |
|---|---|
| `status='claimed'` in `workitem_update` / `workitem_create` | the agent must be told which call to make, not handed a 409 to interpret |
| unknown `status` value | the backend's allowed set is known here; a round trip would teach nothing |
| unknown comment `kind`, non-object `payload` | same reason |
| `limit` outside 1..50 in `inbox_poll` | the backend caps a page at 50; the MCP layer says it before the request |
| non-numeric or non-positive ids, `slots <= 0`, blank `key`/`title`/`project_id` | a 400 that names the field, without a round trip |
| a cursor the agent invented | `inbox_poll` never builds a cursor: it sends back the one it was given, and an empty cursor is the first page |

Everything else — visibility, ownership, transitions, the claim race, capacity
arithmetic, the `done` invariant — stays in the backend services (SPEC rule 7). The
MCP layer preserves the status code and the backend's reason, and adds the sentence
an agent can act on.

---

## Backend endpoints used

```
GET    /api/v1/actors/whoami
GET    /api/v1/work-items            (projectId, status, label)
GET    /api/v1/work-items/{id}
POST   /api/v1/work-items
PUT    /api/v1/work-items/{id}
POST   /api/v1/work-items/{id}/claim
POST   /api/v1/work-items/{id}/comments
GET    /api/v1/actors/{id}/inbox?cursor=&limit=
POST   /api/v1/actors/{id}/inbox/mark-seen      {"eventId": 123}
GET    /api/v1/resources
GET    /api/v1/resources/{key}
GET    /api/v1/resources/{key}/reservations
POST   /api/v1/resources/{key}/reserve
POST   /api/v1/reservations/{id}/release
```

Not exposed as tools in this story (endpoints exist, no AC asked for them):
`DELETE /api/v1/work-items/{id}`, `POST /api/v1/work-items/{id}/lease`,
`GET /api/v1/work-items/{id}/comments`, `GET /api/v1/actors/{id}/inbox/unseen`,
and the resource ledger writes (`POST|PUT|DELETE /api/v1/resources/{key}`), which
need an ADMIN user or an `admin`-scope token.

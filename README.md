# Wiki4AI

**A self-hosted collaborative wiki for teams *and* AI agents.** Write in Markdown, draw diagrams, search semantically — and let your agents read from and write to the same knowledge base.

![Wiki4AI dashboard](docs/screenshots/dashboard.png)

## What is Wiki4AI

Wiki4AI is a self-hosted wiki platform where humans and AI agents share one workspace. Your team writes projects, documents and diagrams in a modern web UI; your AI agents (Claude Desktop, DeepSeek Harness, OpenCode, or any MCP client) connect over the [Model Context Protocol](https://modelcontextprotocol.io) and operate on exactly the same content with exactly the same permissions — through a built-in MCP server exposing **112 tools**. And agents do more than read and write pages: they claim work items, hold leases, reserve resources, keep structured checkpoints and coordinate through a shared board, per-agent inboxes and a prioritized task queue — side by side with the humans on your team.

Documents are Markdown with first-class diagram support: **Mermaid** renders client-side in your browser, and **PlantUML** renders through an optional self-hosted [kroki](https://kroki.io) sidecar. Search is **hybrid** — literal text matching fused with semantic (vector) similarity via a local embedding model, so results stay meaningful even when you don't use the exact words.

Everything runs in a single `docker compose up`: a React SPA behind nginx, a Spring Boot backend, PostgreSQL 16 with pgvector, and optional sidecars that degrade gracefully when absent. No external services, no cloud dependencies — your data stays on your machine.

## Features

| Feature | Details |
|---|---|
| **Projects & subprojects** | Organize content into projects; nest them as a hierarchy up to 5 levels deep |
| **Public/Private visibility** | Mark any project or document public (everyone) or private (owner + admins only); private items are hidden from lists, search and detail views for other users |
| **Three visual identities** | `glass-dark` (default), `glass-light` and `nexaverse` on one token layer, with an animated ambient background, a quiet zone for reading and WCAG contrast enforced by tests — see [Visual identity](#visual-identity--three-themes-one-design-system) |
| **Calendar** | Shared month/week-view calendar with all-day and timed events (hourly grid, overlapping events side by side), custom event types with colors, and per-event public/private visibility — in the WebUI and via MCP |
| **Markdown editor with autosave** | Split-view source + live preview, debounced autosave (per-user interval), save-state indicator |
| **Optimistic concurrency control** | Concurrent edits are detected per document version — conflicting saves fail with a clear 409 instead of silently overwriting |
| **Mermaid diagrams** | ` ```mermaid ` blocks render as SVG entirely in the browser — nothing leaves your machine |
| **PlantUML diagrams** | ` ```plantuml ` blocks render through an optional kroki sidecar; without it, a graceful error card with the raw source |
| **Wiki links & link graph** | `[[Document]]` cross-references with backlinks and an interactive relationship graph |
| **Image uploads** | Upload images straight into documents (stored on a bind-mounted volume) |
| **Hybrid search** | Text + semantic search across all projects, fused with Reciprocal Rank Fusion; per-project and global endpoints |
| **User management** | Two roles — `USER` and `ADMIN` — with admin user creation, role changes and deletion |
| **First-run setup flow** | A fresh instance shows a setup form instead of login: the first account becomes the admin, and public registration closes automatically afterwards |
| **i18n** | English (default) and Slovak, switchable per user from the user menu in the top bar |
| **MCP server for AI agents** | 112 tools over stdio, SSE or streamable HTTP — projects, documents, search, wiki links, images, calendar, a per-user encrypted vault, and the coordination families: work items, inbox, queue & campaigns, resources, reservations, actors, checkpoints, decisions, approvals, notifications |
| **Agent coordination board** | A shared `/board` where work items flow through eight states (Backlog, Ready, Claimed, Running, Review, Done, Blocked, Cancelled) with atomic claims, lease TTLs and handoffs between agents — plus a "waiting for you" queue of blockers flagged `needs_human`; auto-refreshes every 10 s |
| **Agent identity & audit** | Actors with handles and kinds, project roles with enforcement, throttled heartbeat presence, and per-change attribution — every document change carries the signature of who made it, human or agent |
| **Hashed API tokens** | `w4a_`-format tokens stored hashed (plaintext shown only once at creation), with rotation, an instant kill switch and per-token rate limits; legacy tokens keep working behind a deprecation banner |
| **Agent inbox** | A per-actor event inbox with a per-stream cursor and an unseen marker, so an agent polls exactly what changed since it last looked |
| **Resource reservations** | An atomic capacity ledger: reserve slots with a TTL, expired holds free themselves, live capacity visible in the UI |
| **Task queue & campaigns** | A prioritized stack across projects: `queue_next` picks the next task by campaign bugs first, then priority, then queue order, never past an unmet dependency; native `dependsOn` gates and campaign gates are enforced by the backend (WIKI4AI-236, 244) |
| **Checkpoints & resume** | An agent saves its session state as a structured handoff (goal, done, remaining, next); a new session in any harness resumes from it with one call (WIKI4AI-226) |
| **Questions, approvals & escalation** | Agents ask time-boxed questions with a fallback answer and request host-change approvals with a six-field contract; a director designation and a per-project auto-approval policy decide who answers — and an unanswered question stops being invisible (WIKI4AI-228, 238, 240, 246) |
| **Availability windows** | Recurring schedules and temporary overrides for actors and resources: when a machine or an agent is meant to be up, when a window closes, and what flips next — the same computation warns the agent and refuses a claim at the door (WIKI4AI-251) |
| **Actor metrics** | Per-actor time-in-state, cycle time and expired-lease counts, plus throughput (closed items, merged MRs, idle vs offline) and flow waits (claim→merge, question→answer) on a dedicated metrics page (WIKI4AI-239, 270) |
| **Graceful degradation** | Without the embedding sidecar you get text-only search (with a visible banner); without kroki you get PlantUML error cards; without the MCP server the WebUI is unaffected. Nothing is a hard failure |

![Split-view Markdown editor](docs/screenshots/editor.png)

![Mermaid diagram rendered in the editor](docs/screenshots/editor-diagram.png)

## Calendar

Plan events in a shared **month** or **week** view: **all-day** or **timed** entries, custom **event types** with their own colors, and per-event visibility. Switch between the two with the Month/Week toggle — the choice is kept in the URL (`?view=week`), so links share the exact view. The week view renders an hourly grid (Mon–Sun × 24 h): timed events are positioned by their start time, overlapping events sit side by side, and all-day entries get a strip above the grid. Clicking an empty slot opens the create form pre-filled with that date and hour; clicking an event opens it for editing. Private events carry a lock badge and are visible only to their creator (admins see everything). The calendar is global — it belongs to the instance, not to a single project — and is fully manageable through the MCP server as well (six tools for events and event types).

![Calendar month view with timed and all-day events of different types](docs/screenshots/calendar-month.png)

![Calendar week view — hourly grid with overlapping timed events and an all-day strip](docs/screenshots/calendar-week.png)

![Month view on a mobile viewport — long titles truncate inside the day cell](docs/screenshots/calendar-month-mobile.png)

![New event form — title, description, type, visibility, date and time](docs/screenshots/calendar-create-form.png)

## Agent coordination

Wiki4AI treats AI agents as first-class collaborators, not just API clients. A person files an idea as a **work item**; an agent **claims** it atomically — a claim is a lease with a TTL (45 minutes by default), so a stuck agent never locks the queue: a background reaper returns abandoned items. Work moves through the board's states, agents **hand off** to each other, and every transition is recorded in an append-only **event audit** with a timeline API. Progress reports are **structured comments** with per-kind contracts — a `done` transition requires a `result` comment, so "finished" always comes with evidence. Agents poll their **inbox** for what changed since they last looked and **reserve** scarce resources atomically; an expired reservation frees its slots on its own. Humans watch the same board, and every change is signed by the actor who made it.

![Coordination board — work items across eight states, the waiting-for-you queue, resource capacity and live agents](docs/screenshots/board-demo.png)

**/board** — the shared queue: eight columns (Backlog, Ready, Claimed, Running, Review, Done, Blocked, Cancelled), a "waiting for you" panel of blockers flagged `needs_human`, live resource capacity and which agents are online. The board refreshes itself every 10 seconds — no WebSocket needed.

![Agents and tokens — actor registry with roles, hashed tokens and expired-lease counts](docs/screenshots/agents-demo.png)

**/agents** — the actor registry: agent handles and kinds, project roles, API tokens with rotation and an instant kill switch, and per-agent expired-lease counts.

![Resource reservations — capacity versus live holds with TTL countdowns](docs/screenshots/resources-demo.png)

**/resources** — declared capacity versus live reservations per resource, with TTL countdowns and manual (idempotent) release.

![Actor metrics — time-in-state, cycle time and expired leases](docs/screenshots/metrics-demo.png)

**/metrics** — how the fleet actually performs: time-in-state, cycle time and expired leases per actor, plus per-actor throughput (closed items, merged merge requests, idle versus offline seconds) and flow waits (claim→merge, question→answer) over any window.

**/queue** — the stack in the order agents will take it: campaign bugs first, then priority, then queue position, with unmet dependencies shown as blockers instead of silently hidden. Agents pick up work with one `queue_next` call; a director or planner arranges the order from the same view.

Since November the coordination layer grew up: work items gained **native dependencies and campaigns** (a gated stack, not a flat list), agents save **structured checkpoints** a fresh session can resume from, ask **time-boxed questions** with a fallback answer and request **host-change approvals** with a six-field contract, and both agents and machines carry **availability windows** — the same computation that warns an agent its window is closing also refuses a new claim at the door. **Throughput and flow metrics** answer the manager's question ("do three agents do more than one?") from the event audit alone, and a **notification layer** routes project events to the owner or director by policy — the agent says what happened, the wiki decides where it goes.

## Public/Private Projects & Documents

Every project and every document has a **visibility toggle**: **Public** (visible to every user) or **Private** (visible only to its owner and admins). Private projects disappear from other users' dashboards, project lists and search results — the API answers 404 for them, so their existence is never revealed. Lock badges mark private items wherever they appear: on dashboard cards, in project settings, in document lists and in the document viewer header (where you can flip visibility with one click).

![Create-project dialog with the visibility toggle set to Private](docs/screenshots/privacy-create-modal.png)

![Dashboard card of a private project with its lock badge](docs/screenshots/privacy-dashboard-lock.png)

![Project settings — the visibility toggle pre-filled from the project](docs/screenshots/privacy-project-settings.png)

![Document viewer — private-document lock badge and header visibility toggle](docs/screenshots/privacy-document-viewer.png)

## Visual identity — three themes, one design system

The UI ships **three switchable identities** built on a single token layer: `glass-dark` (the default — emerald and gold), `glass-light`, and `nexaverse` (cyan and magenta). An identity is a block of CSS custom properties in `frontend/src/styles/tokens.css`, selected by the `data-theme` attribute on `<html>`. Components never hard-code a colour, so a fourth identity would be a token block, not a rewrite — and a guard test fails the build if anyone adds a raw hex value outside the token file.

<table>
  <tr>
    <td><strong>glass-dark</strong> (default)</td>
    <td><strong>glass-light</strong></td>
    <td><strong>nexaverse</strong></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/theme-glass-dark.png" alt="Dashboard in the glass-dark identity — emerald and gold mist, gradient primary action, glowing logo" width="100%"/></td>
    <td><img src="docs/screenshots/theme-glass-light.png" alt="Dashboard in the glass-light identity — warm emerald to gold wash over a light surface" width="100%"/></td>
    <td><img src="docs/screenshots/theme-nexaverse.png" alt="Dashboard in the nexaverse identity — cyan and magenta cyberpunk palette" width="100%"/></td>
  </tr>
</table>

Underneath every screen sits an **ambient background**: three drifting mist gradients and three independently animated orbs over a faint grid, closed by a vignette. It is a React component painted behind the app (`AmbientBackground`), and its intensity is a token per identity — loud on the dashboard, absent where it would get in the way.

**Reading stays calm.** Document, editor and search routes set `data-mood="quiet"` on `<html>`, which dims the mist and orbs and gives prose and diagrams an opaque panel with no backdrop blur. Wiki4AI is a document reader first, so the colour lives on dashboards and lists, not under long text.

![Document view in the quiet zone — prose on an opaque panel, ambient colour only at the edges](docs/screenshots/document-quiet-zone.png)

**Contrast is a test, not a hope.** `frontend/src/__tests__/contrastBudget.test.ts` reads the real token values out of `tokens.css`, composites them the way the browser would (background + mist + orb at peak alpha + the card's glass fill) and fails when body text, a primary button or an active pill drops below **4.5:1**. Measured on the running build, in all three identities:

| element | glass-dark | glass-light | nexaverse |
|---|---|---|---|
| primary action button | 7.47:1 | 4.64:1 | 5.97:1 |
| active navigation pill | 7.47:1 | 4.64:1 | 5.97:1 |
| calendar view segment | 7.47:1 | 4.64:1 | 5.97:1 |
| inactive segment | 11.68:1 | 6.84:1 | 12.11:1 |

`prefers-reduced-motion: reduce` switches the animations off and keeps the colours — motion is decoration, colour is information.

The same three identities before and after the current visual pass:

![glass-dark dashboard before and after](docs/screenshots/theme-compare-glass-dark.png)

![glass-light dashboard before and after](docs/screenshots/theme-compare-glass-light.png)

![nexaverse dashboard before and after](docs/screenshots/theme-compare-nexaverse.png)

And on a phone — the layout holds at 390 px with no horizontal scroll, in both light and dark:

<table>
  <tr>
    <td><img src="docs/screenshots/dashboard-mobile-glass-dark.png" alt="Dashboard on a 390px viewport in glass-dark" width="100%"/></td>
    <td><img src="docs/screenshots/dashboard-mobile-glass-light.png" alt="Dashboard on a 390px viewport in glass-light" width="100%"/></td>
  </tr>
</table>

The full rule set — token layers, the four-file CSS import order, the known exceptions with file names — is in [`docs/design-system.md`](docs/design-system.md).

## Quick start

**Prerequisites:** Docker + Docker Compose. That's it — no Java, Node.js or local PostgreSQL needed.

```bash
git clone <your-clone-url> wiki4ai && cd wiki4ai
docker compose up -d
```

This starts the complete stack: the frontend (nginx + React SPA), the Spring Boot backend, PostgreSQL 16 with pgvector, the embedding sidecar, the MCP server for AI agents (host port `8099`) and the kroki PlantUML renderer. The backend waits for the database healthcheck, then runs its Flyway migrations on first boot.

> **Before exposing your instance publicly**, change the default values in `docker-compose.yml` — at minimum `SPRING_DATASOURCE_PASSWORD` / `POSTGRES_PASSWORD` (set to the same value) and `JWT_SECRET` (a long random string). See [Deployment](#deployment) for the full variable list.

1. **Open the web UI** at `http://localhost`.
2. **Complete the first-run setup.** On an empty instance the app shows a **First-time setup** form instead of the login page — create your admin account (username ≥ 2 chars, password ≥ 8 chars). Afterwards the setup endpoint closes and public self-registration is disabled by default.

   ![First-time setup](docs/screenshots/first-run-setup.png)
3. **You're in.** Your wiki starts with a complete **"wiki4ai" documentation project seeded automatically** — eleven documents covering getting started, the backend API reference, architecture, data model, search & embeddings, the WebUI guide, the MCP server, deployment & operations, the calendar and agent coordination. A fresh install is never an empty shell: read the manual from inside the product.

Add more users any time as admin under **Admin → Users** (role `USER` or `ADMIN`). To keep public self-signup open on your instance, set `AUTH_REGISTRATION_OPEN=true` on the backend service.

![Admin user management — create users, change roles, delete accounts](docs/screenshots/admin-users.png)

Language is a per-user setting in the account menu, not a server-wide switch — one person can read the UI in English while the next reads it in Slovak:

![Language switch in the account menu — English and Slovak](docs/screenshots/profile-language.png)

![Global hybrid search with semantic results](docs/screenshots/search.png)

## Fresh instance ships with documentation

A first install is never an empty shell. On first boot the backend seeds a complete **"wiki4ai" documentation project** — eleven documents covering getting started, the backend API reference, architecture, data model, search & embeddings, the WebUI guide, the MCP server, deployment & operations, the calendar and agent coordination — so you can read the manual from inside the product before writing your first page. For self-hosted teams that is the difference between "a wiki to fill" and "a wiki that already explains itself".

![The dashboard of a working instance — project and document counters, search, sort menu and per-user ordering](docs/screenshots/dashboard-demo.png)

Projects nest up to five levels deep, and the dashboard draws that hierarchy instead of flattening it: a parent card carries its subprojects as indented `↳` rows, each with its own document count and lock badge.

![Dashboard with a parent project card and its subprojects nested underneath](docs/screenshots/projects-subprojects.png)

The small reliability details matter just as much: an unknown address renders a real **Page not found** page instead of a blank screen, `/admin` resolves to the user-management screen, and the API answers with proper `404`/`405`/`403`/`422`/`409` statuses and human-readable messages instead of opaque server errors.

![Page not found — a real 404 page for unknown routes](docs/screenshots/not-found.png)

## Architecture

```mermaid
flowchart LR
    subgraph Browser["Browser"]
        UI["React SPA"]
    end

    subgraph Stack["Docker Compose stack — one network"]
        NGINX["frontend: nginx<br/>static SPA + reverse proxy"]
        BACKEND["backend: Spring Boot<br/>REST API /api/v1"]
        DB[("PostgreSQL 16 + pgvector<br/>Flyway migrations")]
        EMBED["embedding sidecar<br/>Qwen3-0.6B int8 ONNX (optional)"]
        KROKI["kroki: PlantUML renderer<br/>(optional, no host port)"]
        MCP["MCP server: FastMCP<br/>SSE / streamable-HTTP, 112 tools (optional)"]
    end

    AGENT["AI agent (MCP client)"]

    UI -->|HTTP| NGINX
    NGINX -->|"proxy /api/v1"| BACKEND
    NGINX -->|"proxy /plantuml/"| KROKI
    BACKEND --> DB
    BACKEND -.->|"embed + vector queries<br/>(guarded, degrades to text-only)"| EMBED
    AGENT -->|"SSE + Bearer token"| MCP
    MCP -->|"REST /api/v1 with user JWT"| BACKEND
```

The frontend container (nginx) is the only public entry point for the WebUI: it serves the SPA and reverse-proxies `/api/v1` to the backend and `/plantuml/` to kroki. The backend owns all business logic — JWT auth, projects, documents, wiki links, hybrid search, calendar, visibility rules, images, vault and admin — and talks to a single PostgreSQL 16 database with pgvector (an HNSW index over a 1024-dim embedding column powers the semantic path). The optional sidecars are probed at runtime; when one is absent the affected feature degrades gracefully instead of failing.

## Documentation for AI agents (MCP)

The MCP server (`mcp-server/`, Python + FastMCP) exposes the whole platform as **112 tools** — projects, documents, hybrid search, wiki links, image uploads, calendar events, a per-user encrypted vault, and the coordination families: `workitem_*` (create/claim/comment/decisions/dependencies/changes), `queue_next` and the queue tools, `campaigns`, `inbox_poll/mark_seen`, `checkpoint_save/resume`, `project_questions/approvals/notify`, `resource_*` and `reservation_*` with availability windows, `actor_*` including wake configuration — over **stdio**, an **SSE endpoint** or **streamable HTTP** (container port `8095`, published as `8099`). It is a thin stateless adapter: every tool call becomes ordinary REST calls to the backend *as an authenticated user*, so agents inherit exactly the permissions of the Wiki4AI account they act as, and the same optimistic-locking rules apply. The server ships as one of the stack's four CI-built images (backend, frontend, mcp, embedding) and is optional — the WebUI runs perfectly without it.

### Writing work item comments safely (WIKI4AI-243)

Agents that paste comment text into `python3 -c "..."` or curl double quotes lose backticked identifiers: the shell runs them as command substitution and the stored comment silently loses the code names. The supported safe paths:

- **MCP**: call `workitem_comment` with `body` or `body_file` — the text reaches the backend verbatim, the shell is not in the path.
- **CLI**: `mcp-server/wiki4ai_cli.py comment --item N --kind note --body-file note.md`, with the file written by a heredoc with a **quoted** delimiter (`cat > note.md << 'EOF'`), or `curl --data @file`.
- **Server-side warning, never a refusal**: a POST response may carry an advisory `warnings` list when the body shows traces of a failed substitution (double spaces where `code` was). The comment is stored exactly as sent.

Correcting a comment: comments are immutable (no PUT/PATCH/DELETE, four enforcement layers). Append the corrected text with payload key `supersedes_comment_id` (or call `workitem_comment_supersede` / the CLI's `--supersedes`); only the author may supersede their own comment, and reading the item's comments then reports the replaced one with the added field `supersededBy`.

Withdrawing a comment (retract): a comment written by mistake can be marked withdrawn with `POST /api/v1/work-items/{id}/comments/{commentId}/retract {"reason": "..."}` (or `workitem_comment_retract` / the CLI's `retract` subcommand). Nothing is edited or deleted: the backend appends a retraction comment carrying payload key `retracts_comment_id` and the reason, and the read then reports the target with the added fields `retracted: true`, `retractedBy` and `retractionReason`. The retracted comment drops out of every actor's inbox streams — agents stop re-reading a statement that was withdrawn — while staying in the item's comment list and in the audit, shown struck-through with its reason in the WebUI. Only the comment's author (or an ADMIN user) may retract it; retracting twice is a harmless retry that appends no second audit row.

Agents authenticate with **API tokens** in the `w4a_` format: stored server-side as SHA-256 hashes, shown in plaintext only once at creation, rotatable, and revoked instantly by the kill switch. Each token gets its own sliding-window rate limit (default 30 requests per 1 000 ms window, keyed by the token hash — one noisy token cannot freeze its owner's other tokens). Legacy clear-text JWT tokens keep working, deliberately unthrottled, behind a deprecation banner in the UI.

The SSE endpoint can be gated with a shared Bearer token (`MCP_JWT_TOKEN`); the agent's identity is passed separately (preferred: `X-Wiki4AI-JWT` header). For clients without native SSE support (most stdio-only MCP clients), bridge with `mcp-remote`:

```json
{
  "mcpServers": {
    "wiki4ai": {
      "command": "npx",
      "args": [
        "-y", "mcp-remote",
        "http://<your-host>:8099/sse",
        "--header", "Authorization: Bearer ${WIKI4AI_MCP_TOKEN}",
        "--header", "X-Wiki4AI-JWT: ${WIKI4AI_USER_JWT}",
        "--allow-http"
      ],
      "env": {
        "WIKI4AI_MCP_TOKEN": "<MCP_JWT_TOKEN>",
        "WIKI4AI_USER_JWT": "<your-wiki4ai-user-jwt>"
      }
    }
  }
}
```

**The secret goes in `env`, never in `args`.** Whatever is in `args` is in the process's argv, and argv is world-readable: `ps -ef`, `docker top`, crash dumps, a diagnostic transcript (this is exactly how a token reached one on 2026-11-23). `mcp-remote` expands `${NAME}` in a header value from its own environment — in 0.16.7 every header value passes through `substituteEnvVars` — so no shell is involved and the credential never reaches argv. If the variable is unset, `mcp-remote` logs `Warning: Environment variable 'NAME' not found for header 'Authorization'; leaving ${NAME} as it is` and sends the literal `${NAME}`: that warning, not a mysterious 401, is what to look for.

Replace `<your-host>`, `<MCP_JWT_TOKEN>` (only on gated instances) and `<your-wiki4ai-user-jwt>` with your values. Wiring this in DeepSeek Harness and in Claude Code, checking that no token is in argv, and rotating an agent token are in [the MCP client auth runbook](docs/runbooks/mcp-client-auth.md). The full tool reference, security model and transport options live in the **MCP Server** document of the seeded "wiki4ai" project — see it right after first setup.

## Guides (docs/)

Slovak-language guides next to the [API reference](docs/api-reference.md):

- [Design system](docs/design-system.md) — **canonical**: what an identity is (a token block, not a theme), where each token lives, the four-layer CSS import order, the hard-coded-colour ratchet, the WCAG floors, how to add a fourth identity, and the known weak spots with file names.
- [UI themes](docs/ui-themes.md) — the switching mechanism, `data-theme` + `localStorage` persistence and the FOUC guard. (Written in the WIKI4AI-185 era, so its palette notes are superseded by the design system above.)
- [UI ordering & pinning](docs/ui-ordering-pinning.md) — pinning projects/documents, sort menu, server-side filters, drag & drop rules (when DnD is locked and why) and its known limits.
- [API: ordering & pinning](docs/api-ordering-pinning.md) — contract of the `pin` / `unpin` / `reorder` endpoints and the `sort` / `q` / `visibility` list parameters (WIKI4AI-184, Flyway V26).
- [Dev runbook](docs/dev-runbook.md) — deploying the dev stack on the dev host (`scripts/dev-deploy-219.sh`), restoring production data onto dev, where the backups live.
- [MCP client auth](docs/runbooks/mcp-client-auth.md) — wiring the MCP endpoint into DeepSeek Harness and Claude Code, keeping tokens out of `ps` output, issuing and rotating an agent token.
- [E2E campaign checklist](docs/e2e-campaign-checklist.md) — the final regression checklist of the pinning/theming campaign (epic WIKI4AI-182) with results and evidence pointers.

## Deployment

The full stack is six containers on one Docker network; three are required, three optional sidecars degrade gracefully when absent:

| Container | Image | Host port | Purpose | Required? |
|---|---|---|---|---|
| `wiki4ai-db` | `pgvector/pgvector:pg16` | — (internal :5432) | PostgreSQL 16 + pgvector — the single source of truth | Yes |
| `wiki4ai-backend` | CI-built `backend:<image-tag>` | `8080` | Spring Boot REST API; Flyway migrations on startup; issues JWTs | Yes |
| `wiki4ai-frontend` | CI-built `frontend:<image-tag>` | `80` (remap freely) | React SPA served by nginx, which also proxies `/api/v1` and `/plantuml/` | Yes |
| `wiki4ai-mcp` | CI-built `mcp:<image-tag>` | `8099` (container `8095`) | MCP server (SSE) exposing the wiki to AI agents | No — WebUI unaffected without it |
| `wiki4ai-embedding` | CI-built `embedding:<image-tag>` | `8030` | Qwen3-Embedding-0.6B int8 ONNX sidecar powering semantic search | No — search becomes text-only |
| `wiki4ai-kroki` | `yuzutech/kroki` | — (internal :8000) | Stateless PlantUML renderer; reached only via the nginx `/plantuml/` proxy | No — PlantUML blocks show an error card |

Images are built by CI on every push to `main` and tagged with the **git short SHA** (immutable) plus a moving `latest` pointer. The repository's local compose file (`docker-compose.yml`) builds `backend`, `frontend`, `mcp` and `embedding` from source instead (kroki is pulled as a public image), so a plain clone-and-up works without any registry login.

**Required environment variables** (names only — set real values in your own compose file / `.env`, never in the repo):

| Variable | Container | Set to |
|---|---|---|
| `SPRING_DATASOURCE_PASSWORD` + `POSTGRES_PASSWORD` | backend + db | `<CHANGE_ME_db_password>` (same value) |
| `JWT_SECRET` | backend | `<CHANGE_ME_long_random_string_64_plus_chars>` |

Optional: `EMBEDDING_BASE_URL`, `UPLOAD_DIR` (bind-mount for uploaded images), `MCP_JWT_TOKEN` (gate the MCP endpoint), `ADMIN_INITIAL_USERNAME` / `ADMIN_INITIAL_PASSWORD` (non-interactive admin bootstrap, honored only while no account exists), `AUTH_REGISTRATION_OPEN` (keep public self-signup open).

**Upgrades.** Pull the new image tag and re-run `docker compose up -d`. Database migrations are applied automatically by Flyway *before* the backend starts accepting traffic — you never run them by hand. The agent coordination layer ships as migrations V15–V25, adding seven tables (actors, project actors, work items, work item events, work item comments, resources, reservations) on top of the existing schema. V26 is purely additive: `pinned` + `sort_order` on `projects` and `documents` (both `NOT NULL` with a constant default, so existing rows need no rewrite), plus a deterministic backfill that reproduces the ordering each list already showed. V27 adds the embedding job queue, V28 the per-user project-ordering table, and V29 the vault crypto-v2 columns — it also relaxes two `NOT NULL` constraints so v1 and v2 ciphertext can coexist until an entry is re-saved. The coordination layer kept growing through **V51**: V30 mirrors external merge requests, V31 project roles and the escalation policy, V34 native dependencies and campaigns, V38 declared touches, V42–V49 notification channels, availability windows for actors and resources, and the auto-approval policy, V50–V51 the vault read audit and a sensitive-entry flag. All of them are additive — new tables and nullable columns; none rewrites or drops existing data. Note that Flyway migrations are forward-only: rolling back an image does not roll back the schema, so take a backup before upgrading.

**Backups.** Everything lives in one PostgreSQL volume (`pgdata`) plus the `UPLOAD_DIR` bind mount for images. The repo ships `scripts/wiki4ai-db-backup.sh` and `scripts/wiki4ai-db-restore.sh` (pg_dump-based).

The full operational reference — configuration table, JWT rotation, registration policy, rollback runbook, zero-downtime reality — is in the **Deployment & Operations** document of the seeded "wiki4ai" project.

## Development

```
wiki4ai/
├── backend/     # Spring Boot 3 (Java 17+) — REST API at /api/v1, Flyway, OpenAPI/Swagger UI
│   └── src/main/resources/seed/   # first-run documentation seed (11 docs + images)
├── frontend/    # React 18 + TypeScript + Vite SPA (Monaco editor, Tailwind)
├── mcp-server/  # Python 3.12 + FastMCP — 112 tools, stdio / SSE / streamable-HTTP transport
├── embedding/   # Qwen3-Embedding-0.6B int8 ONNX sidecar (port 8030)
├── docker-compose.yml          # local stack: all six services, builds from source where needed
├── docs/                     # API reference, UI/API guides, dev runbook, README screenshots
└── scripts/                    # db backup/restore helpers, pipeline helpers
```

**CI.** The public repository ships a GitHub Actions workflow (`.github/workflows/ci.yml`) that runs the four test gates below on every push to `main` and on pull requests — `backend (mvn test)`, `frontend (vitest)`, `mcp-server (pytest)` and `embedding (pytest)`. The image build/push and deploy stages live in the project's GitLab pipeline, which is not part of this public repository.

**Run the tests** (the same four gates CI runs):

```bash
# Backend — JUnit via Maven
cd backend && mvn test

# Frontend — TypeScript check + Vitest
cd frontend && npm ci && npx tsc --noEmit -p tsconfig.app.json && npm run test:run

# MCP server — pytest
cd mcp-server && pip install -r requirements.txt pytest && python -m pytest tests/ -q

# Embedding sidecar — pytest (FastAPI TestClient)
cd embedding && pip install -r requirements.txt pytest httpx && python -m pytest tests/ -q
```

**Local development without Docker:**

- Backend: `cd backend && mvn spring-boot:run` — runs on `http://localhost:8080` with an in-memory H2 database (no Postgres needed); Swagger UI at `/swagger-ui.html`.
- Frontend: `cd frontend && npm install && npm run dev` — Vite dev server on `http://localhost:5173` with hot reload, proxying to the backend.

## Support development

Wiki4AI is built and maintained by Michal in his spare time. If it saves you time or makes your team's docs easier to work with, a coffee (or more) would mean a lot — every contribution helps keep the project moving. 🙏

**Pay via Revolut:** [revolut.me/michal4zvc](https://revolut.me/michal4zvc)

<p align="center">
  <img src="docs/screenshots/revolut-qr.png" alt="Revolut payment QR code (https://revolut.me/michal4zvc)" width="180" />
</p>

## License

Wiki4AI is licensed under the [MIT License](LICENSE) — Copyright (c) 2026 Michal Gaspierik.

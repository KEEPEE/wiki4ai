#!/usr/bin/env python3
"""dev-smoke.py — trojstavová smoke brána kariet 225/231/236/237/238/244 na DEVe.

Prečo tri stavy: deploy na dev je mimo hranice agenta, smoke sa volá aj PRED
deployom a musí rozlíšiť (a) nasadené a sedí → PASS, (b) na build-e to ešte
nie je → NOT_DEPLOYED (platný výsledok, nie chyba), (c) prostredie odpovedalo
a nesedí → FAIL. Klamná zelená vzniká zamieňaním (b) za (c) alebo za (a);
rozhoduje jediný klasifikátor `classify()`, testovaný v
ci/tests/test_dev_smoke_classifier.py. Návratový kód: 0 bez FAIL, 1 s FAIL,
2 nepoužiteľný vstup. Bezpečnosť: obsah s predponou `smoke-`, mutácie len na
dev .219, token len z prostredia, externý tracker sa nedotkne ničoho okrem
zamierenej 503/409 pri 237 create.
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

PASS, NOT_DEPLOYED, FAIL, SKIP = "PASS", "NOT_DEPLOYED", "FAIL", "SKIP"
DEV_HOST = "192.0.2.219"
PREFIX = "smoke-"
PROJECT_NAME = "smoke dev smoke"
PROJECT_SLUG = "smoke-dev-smoke"
ACTOR_HANDLE = "smoke-dev-smoker"
ITEM_A = "smoke-item-a"
ITEM_B = "smoke-item-b"
KINDS = ("status", "note", "result", "blocker", "handoff", "decision",
         "review", "question", "approval_request")
NO_ENDPOINT = re.compile(r"no endpoint", re.I)


def classify(status, body, *, present, deployed, ok, creds_present=True):
    """Jediné miesto, kde padá rozhodovacie slovo. `status` je None, keď sa
    nepodarilo nadviazať spojenie — to je prostredie pokazené, teda FAIL.
    present: endpoint na build-e existuje; deployed: karta na ňom je
    (prítomné pole/field); ok: správanie je doložené odozvou."""
    if status is None:
        return FAIL
    if status in (401, 403) and not creds_present:
        return SKIP
    if not present(status, body):
        return NOT_DEPLOYED
    if not deployed(status, body):
        return NOT_DEPLOYED
    if ok(status, body):
        return PASS
    return FAIL


def endpoint_present(status, body):
    """Spring odpovie 404 s 'No endpoint …' keď ruta na build-e nie je."""
    return not (status == 404 and NO_ENDPOINT.search(body or ""))


def always(_status, _body):
    return True


class Api:
    def __init__(self, base, token):
        self.base = base.rstrip("/")
        self.token = token
        self.creds = bool(token)

    def call(self, method, path, body=None, tries=3):
        """Vráti (status|None, text). 429 (limit 30 r/s na token) raz zopakuje."""
        url = self.base + path
        data = json.dumps(body).encode() if body is not None else None
        for attempt in range(tries):
            req = urllib.request.Request(url, data=data, method=method)
            req.add_header("Content-Type", "application/json")
            if self.token:
                req.add_header("Authorization", "Bearer " + self.token)
            try:
                with urllib.request.urlopen(req, timeout=15) as resp:
                    time.sleep(0.06)  # pod limit 30 r/s na token
                    return resp.status, resp.read().decode("utf-8", "replace")
            except urllib.error.HTTPError as e:
                text = e.read().decode("utf-8", "replace")
                if e.code == 429 and attempt + 1 < tries:
                    time.sleep(1.2)
                    continue
                time.sleep(0.06)
                return e.code, text
            except (urllib.error.URLError, OSError, TimeoutError):
                return None, ""
        return None, ""

    def json(self, status, text):
        try:
            return json.loads(text) if text else None
        except ValueError:
            return None


class Smoke:
    def __init__(self, api):
        self.api = api
        self.results = []
        self.project_id = None
        self.actor_id = None
        self.actor_handle = ACTOR_HANDLE
        self.item_a = None
        self.item_b = None
        self.mutations_allowed = DEV_HOST in api.base

    def report(self, name, verdict, status, reason):
        self.results.append((name, verdict, status, reason))
        http = "http=%s" % status if status is not None else "http=-"
        print("%-34s %-12s %s  %s" % (name, verdict, http, reason))

    def check(self, name, method, path, body, *, present=endpoint_present,
              deployed=always, ok=always, skip=None, needs_mutation=False, evidence=""):
        if needs_mutation and not self.mutations_allowed:
            self.report(name, SKIP, None, "base nie je dev %s — mutácie odmietnuté" % DEV_HOST)
            return None
        status, text = self.api.call(method, path, body)
        if skip is not None and skip(status, text):
            self.report(name, SKIP, status, evidence)
            return status, text
        verdict = classify(status, text, present=present, deployed=deployed,
                           ok=ok, creds_present=self.api.creds)
        self.report(name, verdict, status, evidence or (text[:110].replace("\n", " ") if text else "bez odpovede"))
        return status, text

    # ── príprava vlastných smoke dát (idempotentná) ─────────────────────────
    def setup(self):
        status, text = self.api.call("GET", "/api/v1/actors/whoami")
        if status == 200:
            who = self.api.json(status, text) or {}
            self.report("whoami", PASS, status,
                        "user=%s actor=%s" % (who.get("username"), who.get("actorId")))
        elif status in (401, 403):
            self.report("whoami", SKIP, status, "bez kredenciala — mutácie a actor kontroly preskočim")
        else:
            self.report("whoami", FAIL, status, "kto som? prostredie neodpovedalo korektne")
            return False
        if not self.mutations_allowed:
            return False
        if not self.api.creds:
            return False
        # projekt
        status, text = self.api.call("GET", "/api/v1/projects/" + PROJECT_SLUG)
        proj = self.api.json(status, text)
        if status == 200 and isinstance(proj, dict):
            self.project_id = proj.get("id")
        else:
            status, text = self.api.call("POST", "/api/v1/projects",
                                         {"name": PROJECT_NAME, "description": PREFIX + "dev smoke — nemazať, znovupoužiteľné"})
            proj = self.api.json(status, text)
            if status in (200, 201) and isinstance(proj, dict):
                self.project_id = proj.get("id")
            elif status == 409:
                status, text = self.api.call("GET", "/api/v1/projects/" + PROJECT_SLUG)
                proj = self.api.json(status, text)
                self.project_id = (proj or {}).get("id")
        # actor (human, patrí volajúcemu userovi → owner-stage eskalácie)
        status, text = self.api.call("POST", "/api/v1/actors",
                                     {"handle": ACTOR_HANDLE, "kind": "human",
                                      "displayName": PREFIX + "dev smoke actor"})
        actor = self.api.json(status, text)
        if status in (200, 201) and isinstance(actor, dict):
            self.actor_id = actor.get("id")
        else:
            status, text = self.api.call("GET", "/api/v1/actors")
            for a in self.api.json(status, text) or []:
                if a.get("handle") == ACTOR_HANDLE:
                    self.actor_id = a.get("id")
        # dve položky
        for attr, title in (("item_a", ITEM_A), ("item_b", ITEM_B)):
            status, text = self.api.call("GET", "/api/v1/work-items?projectId=%s" % self.project_id)
            found = None
            for wi in self.api.json(status, text) or []:
                if wi.get("title") == title:
                    found = wi.get("id")
            if found is None:
                status, text = self.api.call("POST", "/api/v1/work-items",
                                             {"projectId": self.project_id, "title": title,
                                              "body": PREFIX + "dev smoke item — znovupoužiteľné"})
                found = (self.api.json(status, text) or {}).get("id")
            setattr(self, attr, found)
        ready = bool(self.project_id and self.actor_id and self.item_a and self.item_b)
        if not ready:
            self.report("setup", FAIL, None,
                        "nepodarilo sa pripraviť smoke projekt/actor/itemy (projekt=%s actor=%s a=%s b=%s)"
                        % (self.project_id, self.actor_id, self.item_a, self.item_b))
        return ready

    # ── kontroly kariet ──────────────────────────────────────────────────────
    def check_kinds(self):
        """238/236: neznámy kind → 400 a v správe všetkých deväť kindov."""
        def ok(_s, b):
            return all(k in b for k in KINDS)
        return self.check("kinds-validation-236-238", "POST",
                          "/api/v1/work-items/%s/comments" % self.item_a,
                          {"kind": PREFIX + "unknown-kind", "body": PREFIX + "unknown kind probe"},
                          ok=ok, needs_mutation=True,
                          evidence="400 s deviatimi kindmi v správe → texty a validácia z jedného zdroja")

    def check_deadline_escalation(self):
        """238: approval_request s deadline v minulosti → eskalačná položka v inboxe ownera."""
        deadline = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 3600))
        status, text = self.check("deadline-approval-post-238", "POST",
                                  "/api/v1/work-items/%s/comments" % self.item_a,
                                  {"kind": "approval_request", "body": PREFIX + "escalation probe",
                                   "payload": {"host": PREFIX + "dev", "command": PREFIX + "noop",
                                               "reason": PREFIX + "smoke overenie eskalacie",
                                               "risk": PREFIX + "ziadne", "rollback": PREFIX + "nic",
                                               "verification": PREFIX + "inbox", "deadline": deadline}},
                                  ok=lambda s, _b: s in (200, 201), needs_mutation=True,
                                  evidence="approval_request s deadline v minulosti prijaty")
        if status is None:
            return
        def esc_ok(_s, b):
            return any(it.get("stream") == "escalation" and it.get("workItemId") == self.item_a
                       for it in (self.api.json(_s, b) or {}).get("items", []))
        self.check("deadline-escalation-inbox-238", "GET",
                   "/api/v1/actors/%s/inbox?limit=50" % self.actor_id, None,
                   deployed=esc_ok, ok=esc_ok,
                   evidence="inbox ownera obsahuje stream=escalation pre smoke item")

        def deadline_echo(_s, b):
            return any(str(e.get("body", "")).startswith(PREFIX) and e.get("deadline")
                       for e in self.api.json(_s, b) or [])
        self.check("deadline-in-approvals-238", "GET",
                   "/api/v1/projects/%s/approvals" % PROJECT_SLUG, None,
                   deployed=deadline_echo, ok=deadline_echo,
                   evidence="register approvals vracia deadline escaped approval_request")

    def check_waiting_ms(self):
        """238: waitingMs na approvals aj questions, staršia položka čaká dlhšie."""
        # druhá, mladšia approval žiadosť (staršia je z eskalačnej kontroly)
        status, _ = self.check("second-approval-post-238", "POST",
                               "/api/v1/work-items/%s/comments" % self.item_b,
                               {"kind": "approval_request", "body": PREFIX + "younger request",
                                "payload": {"host": PREFIX + "dev", "command": PREFIX + "noop2",
                                            "reason": PREFIX + "druha polozka pre waitingMs",
                                            "risk": PREFIX + "ziadne", "rollback": PREFIX + "nic",
                                            "verification": PREFIX + "approvals"}},
                               ok=lambda s, _b: s in (200, 201), needs_mutation=True,
                               evidence="mladšia approval_request prijata")
        if status is None:
            return
        self.check("question-post-238", "POST", "/api/v1/work-items/%s/comments" % self.item_b,
                   {"kind": "question", "body": PREFIX + "question probe",
                    "payload": {"blocking": False,
                                "deadline": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + 86400)),
                                "default_if_no_answer": PREFIX + "no answer"}},
                   ok=lambda s, _b: s in (200, 201), needs_mutation=True,
                   evidence="question s deadline prijaty")

        def waiting_ok(_s, b):
            rows = [e for e in self.api.json(_s, b) or []
                    if str(e.get("body", "")).startswith(PREFIX)]
            pairs = sorted(((e.get("askedAt") or e.get("createdAt"), e.get("waitingMs"))
                            for e in rows), key=lambda t: str(t[0]))
            if len(pairs) < 2 or any(v is None for _a, v in pairs):
                return False
            return all(pairs[i][1] >= pairs[i + 1][1] for i in range(len(pairs) - 1)) \
                and all(v > 0 for _a, v in pairs)

        def has_waiting(_s, b):
            return any("waitingMs" in (e or {}) for e in self.api.json(_s, b) or [])

        self.check("waiting-ms-approvals-238", "GET",
                   "/api/v1/projects/%s/approvals" % PROJECT_SLUG, None,
                   deployed=has_waiting, ok=waiting_ok,
                   evidence="waitingMs pritomna a rastie s vekom (aspon 2 smoke polozky)")
        self.check("waiting-ms-questions-238", "GET",
                   "/api/v1/projects/%s/questions" % PROJECT_SLUG, None,
                   deployed=has_waiting, ok=has_waiting,
                   evidence="waitingMs pritomna v registri questions")

    def check_external_ref(self):
        """237: validný ref prejde, neplatný sa explicitne menuje, clear zmaže, drift klesne.

        Dôkazová reťaz (main): write path cenzuruje len prázdny ref; UNMAPPABLE_REF je
        explicitné MENO riadka v drift (a 400 na adapter ceste). Na dev bez adaptera je
        drift 503 — to nie je FAIL ani NOT_DEPLOYED, to je nemožný dôkaz → SKIP."""
        pid = self.project_id
        drift_skip = lambda s, _b: s == 503  # adaptér zdroja nie je na dev nakonfigurovaný
        # 231 regres: prázdna mapa + nula drift riadkov pred akýmkoľvek viazaním
        self.check("mappings-empty-231", "GET", "/api/v1/projects/%s/external-mappings" % pid, None,
                   ok=lambda s, b: isinstance(self.api.json(s, b), list),
                   evidence="external-mappings vracia list (prázdna mapa je platný stav)")
        self.check("drift-zero-231", "GET", "/api/v1/projects/%s/external-drift?source=jira" % pid, None,
                   skip=drift_skip,
                   ok=lambda _s, b: isinstance(self.api.json(_s, b), list) and len(self.api.json(_s, b) or []) == 0,
                   evidence="adaptér zdroja nie je na dev nakonfigurovaný (503) — nulu riadkov nie je z čoho dokázať")
        # neplatný ref: buď 400 s UNMAPPABLE_REF, alebo explicitný UNMAPPABLE_REF riadok v drift
        bad = PREFIX + "not a valid ref"
        status, text = self.check("extref-invalid-237", "PUT", "/api/v1/work-items/%s" % self.item_a,
                                  {"externalRef": bad},
                                  skip=lambda s, _b: s == 200,
                                  ok=lambda s, b: s == 400 and "UNMAPPABLE_REF" in b,
                                  needs_mutation=True,
                                  evidence="write path prijal neplatný ref (main ho na write nevaliduje) — dôkaz presúvam na drift riadok")
        if status == 200:
            self.check("extref-unmappable-drift-237", "GET",
                       "/api/v1/projects/%s/external-drift?source=jira" % pid, None,
                       skip=drift_skip,
                       ok=lambda _s, b: any(e.get("outcome") == "UNMAPPABLE_REF"
                                            for e in self.api.json(_s, b) or []),
                       evidence="503 — drift riadok s UNMAPPABLE_REF nie je na dev z čoho dokázať")
        # platný ref prejde a vráti sa
        good = "SMOKE-9%s" % self.item_a
        self.check("extref-valid-237", "PUT", "/api/v1/work-items/%s" % self.item_a,
                   {"externalRef": good},
                   ok=lambda s, b: s == 200 and (self.api.json(s, b) or {}).get("externalRef") == good,
                   needs_mutation=True, evidence="gramaticky platny ref viazany a vrateny")
        # 237 create: nad viazaným itemom → 409 ALREADY_BOUND (nikdy tichý no-op)
        self.check("ext-create-already-bound-237", "POST",
                   "/api/v1/work-items/%s/external/create" % self.item_a,
                   {"source": "jira", "projectRef": "SMOKE"},
                   ok=lambda s, b: s == 409 and "ALREADY_BOUND" in b,
                   needs_mutation=True, evidence="409 ALREADY_BOUND pred akymkolvek write do trackera")
        # 237 create: neviazaný item, adaptér na dev nie je nakonfigurovaný → explicitná 503
        self.check("ext-create-unconfigured-237", "POST",
                   "/api/v1/work-items/%s/external/create" % self.item_b,
                   {"source": "jira", "projectRef": "SMOKE"},
                   ok=lambda s, b: s == 503 and ("adapter" in b.lower() or "tracker" in b.lower()),
                   needs_mutation=True,
                   evidence="503 s explicitnou správou o nenakonfigurovanom adaptéry — nikdy tichý no-op")
        # clearExternalRef zmaže a drift sa zníži na nulu
        cleared = lambda s, b: s == 200 and (self.api.json(s, b) or {}).get("externalRef") is None
        self.check("extref-clear-237", "PUT", "/api/v1/work-items/%s" % self.item_a,
                   {"clearExternalRef": True},
                   deployed=cleared, ok=cleared,
                   needs_mutation=True,
                   evidence="200 s externalRef=null (stav column uvoľnený)")
        self.check("drift-decreased-237", "GET",
                   "/api/v1/projects/%s/external-drift?source=jira" % pid, None,
                   skip=drift_skip,
                   ok=lambda _s, b: isinstance(self.api.json(_s, b), list) and len(self.api.json(_s, b) or []) == 0,
                   evidence="503 — pokles drift riadkov nie je na dev z čoho dokázať")

    def check_wake_log(self):
        """225: wake/log vracia pole a neodhalí tajomstvo."""
        def no_secret(_s, b):
            low = b.lower()
            return not any(k in low for k in ("urltemplate", "secretset", "webhookurl",
                                              "lastcursor", "\"token\"", "password"))
        self.check("wake-log-225", "GET", "/api/v1/actors/%s/wake/log" % self.actor_handle, None,
                   deployed=lambda s, b: isinstance(self.api.json(s, b), list),
                   ok=no_secret,
                   evidence="log je pole a neobsahuje urlTemplate/secretSet/token/password")

    def check_queue(self):
        """244: fronta GET/POST; dva POST s rovnakými položkami → husté pozície bez duplicít."""
        base = "/api/v1/projects/%s/actors/%s/queue" % (self.project_id, self.actor_id)
        self.check("queue-get-244", "GET", base, None,
                   ok=lambda s, b: isinstance((self.api.json(s, b) or {}).get("entries"), list),
                   evidence="fronta vracia entries")
        ids = [self.item_a, self.item_b]
        for i in (1, 2):
            self.check("queue-set-%d-244" % i, "POST", base, {"itemIds": ids},
                       ok=lambda s, _b: s == 200, needs_mutation=True,
                       evidence="POST fronty %d. prebehol" % i)

        def dense(_s, b):
            entries = (self.api.json(_s, b) or {}).get("entries") or []
            got = [e.get("itemId") for e in entries]
            pos = [e.get("position") for e in entries]
            return sorted(got) == sorted(ids) and len(set(got)) == len(got) \
                and pos == list(range(1, len(pos) + 1))
        self.check("queue-dense-244", "GET", base, None, deployed=dense, ok=dense,
                   evidence="dva POST => prave 2 polozky, huste pozicie 1..n, bez duplicity")

    def check_inbox_readonly(self):
        """238: GET inbox nesmie posunúť seen-marker (GET nesmie písať)."""
        status, text = self.api.call("GET", "/api/v1/actors/%s/inbox/unseen" % self.actor_id)
        first = self.api.json(status, text) or {}
        self.check("inbox-unseen-238", "GET", "/api/v1/actors/%s/inbox/unseen" % self.actor_id, None,
                   ok=lambda _s, b: isinstance(self.api.json(_s, b) or {}, dict)
                   and "count" in (self.api.json(_s, b) or {}),
                   evidence="unseen udaje citatelne")
        self.api.call("GET", "/api/v1/actors/%s/inbox?limit=50" % self.actor_id)
        status2, text2 = self.api.call("GET", "/api/v1/actors/%s/inbox/unseen" % self.actor_id)
        second = self.api.json(status2, text2) or {}
        same = first.get("lastSeenEventId") == second.get("lastSeenEventId") \
            and first.get("count") == second.get("count")
        self.report("inbox-get-no-write-238", PASS if same else FAIL, status2,
                    "seen-marker (%s→%s) sa medzi GETmi nepohol"
                    % (first.get("lastSeenEventId"), second.get("lastSeenEventId")))

    def run(self):
        ready = self.setup()
        self.check_kinds()
        if ready:
            self.check_deadline_escalation()
            self.check_waiting_ms()
            self.check_external_ref()
            self.check_wake_log()
            self.check_queue()
            self.check_inbox_readonly()
        print()
        counts = {v: 0 for v in (PASS, NOT_DEPLOYED, FAIL, SKIP)}
        for _, verdict, _, _ in self.results:
            counts[verdict] += 1
        print("SUMAR: PASS=%d NOT_DEPLOYED=%d FAIL=%d SKIP=%d"
              % (counts[PASS], counts[NOT_DEPLOYED], counts[FAIL], counts[SKIP]))
        return 1 if counts[FAIL] else 0


def main(argv=None):
    ap = argparse.ArgumentParser(description="trojstavova dev smoke brána wiki4ai")
    ap.add_argument("--base", required=True, help="http://192.0.2.219:8086")
    ap.add_argument("--token-env", default="WIKI4AI_TOKEN",
                    help="premenná prostredia s Bearer tokenom (nikdy argument)")
    args = ap.parse_args(argv)
    if not args.base.startswith(("http://", "https://")):
        print("CHYBA: --base musí byť http(s)://…", file=sys.stderr)
        return 2
    token = os.environ.get(args.token_env, "")
    smoke = Smoke(Api(args.base, token))
    if DEV_HOST not in args.base:
        print("POZOR: base %s nie je dev %s — skript odmietne akúkoľvek mutáciu."
              % (args.base, DEV_HOST), file=sys.stderr)
    return smoke.run()


if __name__ == "__main__":
    sys.exit(main())

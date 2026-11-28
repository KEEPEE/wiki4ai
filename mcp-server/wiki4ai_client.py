#!/usr/bin/env python3
"""wiki4ai_client.py — tenký typovaný klient nad koordinačným API (WIKI4AI-235 vrstva 3).

Jedna metóda = jedna operácia deklarovaná v `docs/openapi/coordination-api.json`
(vrstva 1). Žiadna logika navyše: žiadne retry, žiadne paginčné slučky, žiadne
cacheovanie, žiadne tichá dopĺňanie telies. Kurzor je hodnota, ktorú volajúci
podá a server vráti — GET nikdy neposúva kurzor ani seen-marker (D-85).

Echo harness (`tests/test_echo_harness.py`) je červený, ak:
  * táto mapa zavolá (METÓDA, CESTA), ktorú snapshot nedeklaruje, alebo
  * snapshotová operácia nemá v tejto mape metódu.
Pridáš REST operáciu → regeneruj snapshot (`-Dcontract.update=true`) a pridaj
metódu v tom istom MR.

Autentizácia: token len z premennej prostredia WIKI4AI_TOKEN (alebo argumentu
konštruktora) — nikdy ho nevkladaj do príkazového riadka ani do dokumentu.
Základná URL: WIKI4AI_BASE_URL (predvolená dev zásuvka).

Preprava (transport) je vstrúkovateľná: transport(method, path, body, accept)
-> parsovaná odpoveď. Testy vstrčia záznamovú prepravu bez siete.
"""

import json
import os
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_BASE_URL = "http://192.0.2.219:8086/api"


def _seg(value) -> str:
    """Jeden úsek cesty — kódovaný, aby id nemohlo uniesť do ďalšieho úseku."""
    return urllib.parse.quote(str(value), safe="")


def _query(**pairs) -> str:
    parts = [f"{k}={urllib.parse.quote(str(v), safe='')}"
             for k, v in pairs.items() if v is not None]
    return "?" + "&".join(parts) if parts else ""


class CoordinationClient:
    """Volania 1:1 so snapshotom. Súkromné _* nie sú operácie — harness ich ignoruje."""

    def __init__(self, base_url=None, token=None, transport=None, timeout=30):
        self.base_url = (base_url or os.environ.get("WIKI4AI_BASE_URL")
                         or DEFAULT_BASE_URL).rstrip("/")
        self.token = token if token is not None else os.environ.get("WIKI4AI_TOKEN")
        self.timeout = timeout
        self._transport = transport or self._urllib_transport

    # ---- doprava -----------------------------------------------------------
    def _urllib_transport(self, method, path, body, accept):
        if not self.token:
            raise RuntimeError("no token: set WIKI4AI_TOKEN or pass token= to the client")
        headers = {"Authorization": f"Bearer {self.token}"}
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode("utf-8")
        if accept:
            headers["Accept"] = accept
        request = urllib.request.Request(self.base_url + path, data=data,
                                         method=method, headers=headers)
        with urllib.request.urlopen(request, timeout=self.timeout) as response:
            raw = response.read().decode("utf-8", "replace")
        if accept == "text/markdown":
            return raw
        return json.loads(raw) if raw else None

    def _call(self, method, path, body=None, accept=None):
        return self._transport(method, path, body, accept)

    # ---- actors ------------------------------------------------------------
    def actors_list(self):
        return self._call("GET", "/v1/actors")

    def actor_create(self, body):
        return self._call("POST", "/v1/actors", body)

    def actor_whoami(self):
        return self._call("GET", "/v1/actors/whoami")

    def actor_get(self, actor_id):
        return self._call("GET", f"/v1/actors/{_seg(actor_id)}")

    def actor_update(self, actor_id, body):
        return self._call("PUT", f"/v1/actors/{_seg(actor_id)}", body)

    def actor_delete(self, actor_id):
        return self._call("DELETE", f"/v1/actors/{_seg(actor_id)}")

    def actor_heartbeat(self, actor_id, body=None):
        return self._call("POST", f"/v1/actors/{_seg(actor_id)}/heartbeat", body)

    # WIKI4AI-232: hlásenie zdravia posiela adaptér harnessu, nie agent — preto je
    # operácia v KNOWN_GAPS parity ratchetu (žiadny MCP nástroj), ale metódu klienta
    # mať musí: echo harness porovnáva pokrytie po operáciách, nie po významoch.
    def actor_event_report(self, actor_id, body=None):
        return self._call("POST", f"/v1/actors/{_seg(actor_id)}/events", body)

    def actor_events(self, actor_id, page=None, size=None):
        return self._call("GET", f"/v1/actors/{_seg(actor_id)}/events"
                          + _query(page=page, size=size))

    def actor_alerts(self, actor_id, page=None, size=None):
        return self._call("GET", f"/v1/actors/{_seg(actor_id)}/alerts"
                          + _query(page=page, size=size))

    def actor_wake_get(self, handle):
        return self._call("GET", f"/v1/actors/{_seg(handle)}/wake")

    def actor_wake_set(self, handle, body):
        return self._call("PUT", f"/v1/actors/{_seg(handle)}/wake", body)

    def actor_wake_log(self, handle, size=None):
        return self._call("GET", f"/v1/actors/{_seg(handle)}/wake/log{_query(size=size)}")

    def actor_tokens_delete(self, actor_id):
        return self._call("DELETE", f"/v1/actors/{_seg(actor_id)}/tokens")

    # ---- inbox (GET nikdy neposúva seen-marker; mark-seen je POST) ---------
    def inbox_poll(self, actor_id, cursor=None, limit=None):
        return self._call("GET",
                          f"/v1/actors/{_seg(actor_id)}/inbox{_query(cursor=cursor, limit=limit)}")

    def inbox_mark_seen(self, actor_id, body=None):
        return self._call("POST", f"/v1/actors/{_seg(actor_id)}/inbox/mark-seen", body)

    def inbox_unseen(self, actor_id):
        return self._call("GET", f"/v1/actors/{_seg(actor_id)}/inbox/unseen")

    # ---- checkpoint (WIKI4AI-226) --------------------------------------------
    # GET /actors/{id}/checkpoint-resume — najnovsi checkpoint + resume text.
    # GET, teda nikdy neposuva kurzor ani seen-marker (D-85).
    def actor_checkpoint_resume(self, actor_id, work_item_id=None):
        return self._call("GET",
                          f"/v1/actors/{_seg(actor_id)}/checkpoint-resume"
                          f"{_query(workItemId=work_item_id)}")

    # ---- project actors ----------------------------------------------------
    def project_actors_list(self, project_id):
        return self._call("GET", f"/v1/projects/{_seg(project_id)}/actors")

    def project_actor_create(self, project_id, body):
        return self._call("POST", f"/v1/projects/{_seg(project_id)}/actors", body)

    def project_actor_next(self, project_id):
        return self._call("GET", f"/v1/projects/{_seg(project_id)}/actors/me/next")

    def project_actor_update(self, project_id, actor_id, body):
        return self._call("PUT",
                          f"/v1/projects/{_seg(project_id)}/actors/{_seg(actor_id)}", body)

    def project_actor_delete(self, project_id, actor_id):
        return self._call("DELETE",
                          f"/v1/projects/{_seg(project_id)}/actors/{_seg(actor_id)}")

    def project_actor_set_alias(self, project_id, actor_id, body):
        return self._call("PUT",
                          f"/v1/projects/{_seg(project_id)}/actors/{_seg(actor_id)}/alias", body)

    def project_actor_queue_get(self, project_id, actor_id):
        return self._call("GET",
                          f"/v1/projects/{_seg(project_id)}/actors/{_seg(actor_id)}/queue")

    def project_actor_queue_set(self, project_id, actor_id, body):
        return self._call("POST",
                          f"/v1/projects/{_seg(project_id)}/actors/{_seg(actor_id)}/queue", body)

    # ---- project feeds -----------------------------------------------------
    def project_events(self, project_id, cursor=None, limit=None):
        return self._call("GET",
                          f"/v1/projects/{_seg(project_id)}/events{_query(cursor=cursor, limit=limit)}")

    def project_agent_brief(self, slug, actor=None, rules=None, plan=None, decisions=None):
        return self._call("GET",
                          f"/v1/projects/{_seg(slug)}/agent-brief"
                          + _query(actor=actor, rules=rules, plan=plan, decisions=decisions),
                          accept="text/markdown")

    # ---- resources / reservations ------------------------------------------
    def resource_list(self):
        return self._call("GET", "/v1/resources")

    def resource_create(self, body):
        return self._call("POST", "/v1/resources", body)

    def resource_get(self, key):
        return self._call("GET", f"/v1/resources/{_seg(key)}")

    def resource_update(self, key, body):
        return self._call("PUT", f"/v1/resources/{_seg(key)}", body)

    def resource_delete(self, key):
        return self._call("DELETE", f"/v1/resources/{_seg(key)}")

    def reservation_list(self, key):
        return self._call("GET", f"/v1/resources/{_seg(key)}/reservations")

    def reservation_create(self, key, body):
        return self._call("POST", f"/v1/resources/{_seg(key)}/reserve", body)

    def reservation_release(self, reservation_id):
        return self._call("POST", f"/v1/reservations/{_seg(reservation_id)}/release")

    # ---- availability (WIKI4AI-251 MR1) --------------------------------------
    # Plán je aditívny k ledgeru: `key` je rovnaká adresa ako pri rezerváciách.
    def resource_availability_get(self, key):
        return self._call("GET", f"/v1/resources/{_seg(key)}/availability")

    def resource_availability_set(self, key, body):
        return self._call("PUT", f"/v1/resources/{_seg(key)}/availability", body)

    def resource_override_add(self, key, body):
        # `body` carries `mode` ('on' | 'off') — the direction of the exception, required
        # by the backend with no default. `state` is gone from the request; the response
        # answers with `mode` (direction) and `status` (open/closed activity of the row).
        return self._call("POST", f"/v1/resources/{_seg(key)}/override", body)

    def resource_schedule(self, key, transitions=None):
        return self._call("GET",
                          f"/v1/resources/{_seg(key)}/schedule/next"
                          f"{_query(transitions=transitions)}")

    # ---- window actions & actor availability (WIKI4AI-251 MR2) ---------------
    # Wiki akcie NIKDY nevykonáva: tieto metódy deklarujú a zverejňujú, adapter
    # (Mac mini WoL, .207 night-off) ich číta a vykoná. `due-actions` je literálny
    # úsek cesty, nie {key} — preto samostatná metóda bez _seg().
    def resource_actions_get(self, key):
        return self._call("GET", f"/v1/resources/{_seg(key)}/actions")

    def resource_actions_set(self, key, body):
        # PUT nahrádza OBE hrany naraz: hrana, ktorú telo neobsahuje, sa maže.
        # `body` = {"onStart": {"kind": ..., "payload": {...}}, "onStop": ...}.
        return self._call("PUT", f"/v1/resources/{_seg(key)}/actions", body)

    def resource_due_actions(self, now=None, since=None):
        # WIKI4AI-257: `since` je okamih posledného behu volajúceho. Pásmo [-2,+2] min
        # je štvorminútové, takže adaptér na 5-minútovom časovači v ňom má medzeru a
        # hranica (WoL o 7:00, poweroff o 21:30) sa nikdy nevykoná. `since` posunie
        # spodnú hranicu na posledný beh; server ho oreže stropom
        # (wiki4ai.availability.due-lookback-max-minutes, default 15 min) a pri zásahu
        # vráti sinceCapped=True — vynechaná hranica tak nikdy nevyzerá ako
        # „nič nebolo na čas“.
        return self._call("GET", f"/v1/resources/due-actions{_query(now=now, since=since)}")

    # WIKI4AI-251 časť E: druhá polovica okruhu. Adaptér nim potvrdí, čo vykonal.
    # `body` = {"action": "on_start"|"on_stop", "kind": ..., "at": ISO, "status":
    # "ok"|"failed"|"skipped_allowlist"|"skipped_duplicate", "detail": ..., "adapter": ...}.
    # Píše ho adaptér (bežný token), nie admin — admin deklaruje, hostiteľ hlási.
    def resource_action_result_post(self, key, body):
        return self._call("POST", f"/v1/resources/{_seg(key)}/action-results", body)

    def resource_action_results_get(self, key, limit=None):
        return self._call("GET",
                          f"/v1/resources/{_seg(key)}/action-results{_query(limit=limit)}")

    # WIKI4AI-148: admin nahľad do auditu čítania trezora (GET /v1/vault-read-audit).
    # Cesta je zámerne mimo /api/v1/vault/** — vault matcher púšťa tokeny s vault-grantom
    # a audit je dôkaz o tom, čo čítali; prístup len ADMIN (human session alebo plný
    # 'admin' scope). Plochá rodina ako /v1/comments (WIKI4AI-263).
    def vault_read_audit(self, actor_id=None, entry_id=None, granted=None,
                         operation=None, page=None, size=None):
        return self._call("GET",
                          f"/v1/vault-read-audit{_query(actorId=actor_id, entryId=entry_id, granted=granted, operation=operation, page=page, size=size)}")

    def actor_availability_get(self, actor_id):
        return self._call("GET", f"/v1/actors/{_seg(actor_id)}/availability")

    def actor_availability_set(self, actor_id, body):
        return self._call("PUT", f"/v1/actors/{_seg(actor_id)}/availability", body)

    def actor_override_add(self, actor_id, body):
        return self._call("POST", f"/v1/actors/{_seg(actor_id)}/override", body)

    def actor_schedule_next(self, actor_id, transitions=None):
        return self._call("GET",
                          f"/v1/actors/{_seg(actor_id)}/schedule/next"
                          f"{_query(transitions=transitions)}")

    # ---- work items --------------------------------------------------------
    def workitem_list(self, project_id=None, status=None, label=None):
        return self._call("GET",
                          "/v1/work-items" + _query(projectId=project_id, status=status, label=label))

    def workitem_create(self, body):
        return self._call("POST", "/v1/work-items", body)

    def workitem_get(self, item_id):
        return self._call("GET", f"/v1/work-items/{_seg(item_id)}")

    def workitem_update(self, item_id, body):
        return self._call("PUT", f"/v1/work-items/{_seg(item_id)}", body)

    def workitem_cancel(self, item_id, body):
        # WIKI4AI-237: retire with a mandatory reason and the three dependent
        # choices (keep|cancel|redirect); 409 CANCEL_REQUIRES_RELEASE on held items.
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/cancel", body)

    def workitem_external_create(self, item_id, body):
        # WIKI4AI-237 gap A: the 231 adapter creates one issue in the tracker
        # (source jira|github, projectRef = Jira project key or 'owner/repo') and
        # the returned ref is bound to the item. The tracker credential is
        # server-side configuration — never an argument here.
        # 409 ALREADY_BOUND when the item already carries an external_ref.
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/external/create", body)

    def workitem_delete(self, item_id):
        return self._call("DELETE", f"/v1/work-items/{_seg(item_id)}")

    def workitem_claim(self, item_id):
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/claim")

    def workitem_release(self, item_id, body=None):
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/release", body)

    def workitem_lease(self, item_id, body=None):
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/lease", body)

    def workitem_comment(self, item_id, body):
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/comments", body)

    def workitem_comments_list(self, item_id):
        return self._call("GET", f"/v1/work-items/{_seg(item_id)}/comments")

    def workitem_comment_get(self, item_id, comment_id):
        return self._call("GET",
                          f"/v1/work-items/{_seg(item_id)}/comments/{_seg(comment_id)}")

    def comment_get_by_id(self, comment_id):
        """Read one comment by its id alone (WIKI4AI-263, GET /v1/comments/{id})."""
        return self._call("GET", f"/v1/comments/{_seg(comment_id)}")

    def workitem_comment_retract(self, item_id, comment_id, body):
        return self._call("POST",
                          f"/v1/work-items/{_seg(item_id)}/comments/{_seg(comment_id)}/retract", body)

    def workitem_approval_decision(self, item_id, request_id, body):
        return self._call("POST",
                          f"/v1/work-items/{_seg(item_id)}/approvals/{_seg(request_id)}/decision", body)

    def workitem_decisions(self, item_id):
        return self._call("GET", f"/v1/work-items/{_seg(item_id)}/decisions")

    def workitem_events(self, item_id, cursor=None, limit=None):
        """Timeline work itemu — snapshot deklaruje `page`/`size`, nie `cursor`/`limit`.

        WIKI4AI-235 follow-up: mená parametrov boli prevzaté z projektového feedu
        (WIKI4AI-222), ktorý naozaj používa opčný kurzor. Timeline work itemu je
        stránkovaný číselne (`page` 0-indexované, `size` default 50, max 100) a
        backend neznáme parametre ticho ignoruje (@RequestParam s defaultom) —
        caller s `limit=200` dostal vždy 50 položiek a s `cursor=...` znova prvú
        stránku, bez akejkoľvek chyby.

        Verejný podpis sa nemení (D-85): `cursor`/`limit` zostávajú a len sa
        mapujú na snapshotové mená. Na tejto operácii je `cursor` číslo stránky,
        nie opčný kurzor — kto chce kurzor, ten volá `project_events`.
        """
        return self._call("GET",
                          f"/v1/work-items/{_seg(item_id)}/events"
                          f"{_query(page=cursor, size=limit)}")

    def workitem_change_list(self, item_id):
        return self._call("GET", f"/v1/work-items/{_seg(item_id)}/changes")

    def workitem_change_register(self, item_id, body):
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/changes", body)

    def workitem_change_mirror(self, item_id, change_id, body=None):
        return self._call("POST",
                          f"/v1/work-items/{_seg(item_id)}/changes/{_seg(change_id)}/mirror", body)

    # ---- native dependencies (WIKI4AI-236) ---------------------------------
    # Brána je na serveri, nie tu: kým je závislosť nesplnená, ready/claim 409.
    # Klient ju nekopíruje — iba volá to, čo deklaruje snapshot.
    def workitem_dependencies_get(self, item_id):
        return self._call("GET", f"/v1/work-items/{_seg(item_id)}/dependencies")

    def workitem_dependencies_add(self, item_id, body):
        return self._call("POST", f"/v1/work-items/{_seg(item_id)}/dependencies", body)

    # WIKI4AI-268: dvere von z hrany. 236 mala bránu len na zamykanie — odstrániť
    # hranu dal sa len zrušením jedného z itemov, a to bol ten deadlock.
    def workitem_dependencies_remove(self, item_id, depends_on_id):
        return self._call("DELETE",
                          f"/v1/work-items/{_seg(item_id)}/dependencies/{_seg(depends_on_id)}")

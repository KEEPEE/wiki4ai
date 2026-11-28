#!/usr/bin/env python3
"""api_compat — the backward-compatibility gate of D-87/1.

Compares the surface produced by THIS build against the snapshot committed in
the repository, and classifies every difference:

  breaking  something was removed, renamed, retyped, or a field became
            required. Callers that exist today break. Exit 1.
  additive  something was added. Allowed by D-85/3, but the snapshot in the
            repository is now stale and must be regenerated in the SAME MR.
            Exit 2, so the pipeline is red until the author commits it.
  identical exit 0.

Exit 2 on a merely additive change is deliberate. A gate that only reports
"additions are fine" and stays green lets the snapshot rot, and a rotting
snapshot silently stops protecting anything: the next removal is then compared
against a snapshot that already lost the same field.

The comparison is structural, not textual. A reordered property list, a changed
description, or a reformatted JSON is not a contract change and must not make
the pipeline red, or people will start ignoring the job.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

MAX_LISTED = 15


def load(path: Path, optional: bool = False):
    if not path.exists():
        if optional:
            # Bootstrap: snapshot ešte neexistuje. Povrch sa porovná s prázdnotou,
            # takže všetko vyjde ako pridanie a job skončí 2 — autor snapshot
            # vygeneruje a commitne v tom istom MR. Chýbajúci snapshot nesmie
            # znamenať zelenú, inak by prvý MR po zavedení brány nepovedal nič.
            print(f"  snapshot chýba: {path} — beriem ako prázdny povrch")
            return {}
        sys.exit(f"CHÝBA súbor: {path}")
    return json.loads(path.read_text(encoding="utf-8"))


# ── OpenAPI ──────────────────────────────────────────────────────────────────
def openapi_operations(doc: dict) -> dict:
    """(METHOD path) -> {params, body, responses}. Normalised so ordering and
    prose cannot change the result."""
    ops: dict[str, dict] = {}
    for path, item in (doc.get("paths") or {}).items():
        for method, op in (item or {}).items():
            if method.startswith("x-") or not isinstance(op, dict):
                continue
            params = sorted(
                f"{p.get('name')}@{p.get('in')}:{(p.get('schema') or {}).get('type')}"
                for p in (op.get("parameters") or [])
            )
            body = (
                sorted((op.get("requestBody") or {}).get("content", {}).keys())
                if op.get("requestBody")
                else []
            )
            ops[f"{method.upper()} {path}"] = {
                "params": params,
                "body": body,
                "responses": sorted((op.get("responses") or {}).keys()),
            }
    return ops


def openapi_schemas(doc: dict) -> dict:
    out: dict[str, dict] = {}
    for name, schema in ((doc.get("components") or {}).get("schemas") or {}).items():
        props = schema.get("properties") or {}
        out[name] = {
            "props": {k: (v or {}).get("type") for k, v in sorted(props.items())},
            "required": sorted(schema.get("required") or []),
        }
    return out


# ── MCP ──────────────────────────────────────────────────────────────────────
def mcp_tools(doc: dict) -> dict:
    """Parametre sa nechávajú v celej forme ``{type, required}``. Minulá verzia
    si brala len typ a tým bola zmena „parameter zrazu povinný“ neviditeľná —
    test G to chytil: exit 0 tam, kde má byť 1. Starší klient parameter
    neposiela, takže sprísnenie je porušenie kontraktu rovnako ako pretypovanie."""
    return {
        t["name"]: {k: (v or {}) for k, v in sorted((t.get("params") or {}).items())}
        for t in (doc.get("tools") or [])
    }


def norm(value):
    """Hodnota poľa má v OpenAPI formu scalára (typ priamo), v MCP formu
    ``{"type": …, "required": …}``. Bez normalizácie komparátor pri schémach
    narazí na indexovanie reťazca — zlyhanie, ktoré vyšlo najavo až na reálnom
    197 kB sne (87 schém), nie na malých ukážkach."""
    if isinstance(value, dict):
        return value.get("type")
    return value


def compare_entries(old: dict, new: dict, label: str, breaking: list, additive: list, full: bool = False) -> None:
    """Jedna úroveň: mená položiek a ich hodnoty.

    ``full=False`` porovnáva typy (OpenAPI), ``full=True`` porovnáva celé
    popisy (MCP), kde zmena ``required`` z voliteľného na povinné je tiež
    porušenie — starší klient pole neposiela.
    """
    for key in sorted(set(old) - set(new)):
        breaking.append(f"{label} odstránený/premenovaný: {key}")
    for key in sorted(set(new) - set(old)):
        additive.append(f"{label} pridaný: {key}")
    for key in sorted(set(old) & set(new)):
        a, b = (old[key], new[key]) if full else (norm(old[key]), norm(new[key]))
        if a != b:
            breaking.append(f"{label} '{key}': hodnota {a!r} -> {b!r}")


def compare_presence(old: dict, new: dict, label: str, breaking: list, additive: list) -> None:
    """Len mená položiek: čo zmizlo a čo pribudlo. Obsah sa porovnáva zvlášť,
    inak výpis porušenia obsahuje celý starý a nový popis položky a nikto ho
    neprečíta."""
    for key in sorted(set(old) - set(new)):
        breaking.append(f"{label} odstránený/premenovaný: {key}")
    for key in sorted(set(new) - set(old)):
        additive.append(f"{label} pridaný: {key}")


def compare_operations(old: dict, new: dict, breaking: list, additive: list) -> None:
    """Operácie: prítomnosť parametrov, tela a kódov odpovede."""
    for key in sorted(set(old) - set(new)):
        breaking.append(f"operácia odstránená/premenovaná: {key}")
    for key in sorted(set(new) - set(old)):
        additive.append(f"operácia pridaná: {key}")
    for key in sorted(set(old) & set(new)):
        for part in ("params", "body", "responses"):
            a, b = set(old[key][part]), set(new[key][part])
            for gone in sorted(a - b):
                breaking.append(f"operácia '{key}': zmizlo {part}: {gone}")
            for added in sorted(b - a):
                additive.append(f"operácia '{key}': pribudlo {part}: {added}")


def report(title: str, breaking: list, additive: list) -> None:
    if breaking:
        print(f"\n  PORUŠENIE KOMPATIBILITY — {title}: {len(breaking)}")
        for line in breaking[:MAX_LISTED]:
            print(f"    ✗ {line}")
        if len(breaking) > MAX_LISTED:
            print(f"    … a ďalších {len(breaking) - MAX_LISTED}")
    if additive:
        print(f"\n  PRIDANIE — {title}: {len(additive)}")
        for line in additive[:MAX_LISTED]:
            print(f"    + {line}")
        if len(additive) > MAX_LISTED:
            print(f"    … a ďalších {len(additive) - MAX_LISTED}")


def main() -> int:
    ap = argparse.ArgumentParser()
    root = Path(__file__).resolve().parents[2]
    ap.add_argument("--openapi-current", default=str(root / "backend/target/openapi.json"))
    ap.add_argument("--mcp-current", default=str(root / "mcp-tools.json"))
    ap.add_argument("--openapi-snapshot", default=str(root / "ci/compat/openapi.json"))
    ap.add_argument("--mcp-snapshot", default=str(root / "ci/compat/mcp-tools.json"))
    a = ap.parse_args()

    snap_o, cur_o = load(Path(a.openapi_snapshot), optional=True), load(Path(a.openapi_current))
    snap_m, cur_m = load(Path(a.mcp_snapshot), optional=True), load(Path(a.mcp_current))

    breaking: list[str] = []
    additive: list[str] = []

    compare_operations(openapi_operations(snap_o), openapi_operations(cur_o), breaking, additive)
    compare_presence(openapi_schemas(snap_o), openapi_schemas(cur_o), "schéma", breaking, additive)
    so, sc = openapi_schemas(snap_o), openapi_schemas(cur_o)
    for name in sorted(set(so) & set(sc)):
        compare_entries(so[name]["props"], sc[name]["props"], f"schéma '{name}'", breaking, additive)
        for extra in sorted(set(sc[name]["required"]) - set(so[name]["required"])):
            breaking.append(f"schéma '{name}': pole '{extra}' je nov POVINNÉ (starí klienti ho neposielajú)")
    compare_presence(mcp_tools(snap_m), mcp_tools(cur_m), "MCP nástroj", breaking, additive)
    sm, mc = mcp_tools(snap_m), mcp_tools(cur_m)
    for name in sorted(set(sm) & set(mc)):
        for param in sorted(set(sm[name]) - set(mc[name])):
            breaking.append(f"MCP nástroj '{name}': parameter zmizol: {param}")
        for param in sorted(set(mc[name]) - set(sm[name])):
            additive.append(f"MCP nástroj '{name}': parameter pribudol: {param}")
        for param in sorted(set(sm[name]) & set(mc[name])):
            a, b = sm[name][param], mc[name][param]
            if a.get("type") != b.get("type"):
                breaking.append(f"MCP nástroj '{name}': parameter '{param}' mení typ {a.get('type')!r} -> {b.get('type')!r}")
            # Sprísnenie je porušenie: starší klient parameter neposiela.
            if not a.get("required") and b.get("required"):
                breaking.append(f"MCP nástroj '{name}': parameter '{param}' je nov POVINNÝ")
            # Uvoľnenie na voliteľné klientovi neuškodí, ale snapshot sa mení.
            if a.get("required") and not b.get("required"):
                additive.append(f"MCP nástroj '{name}': parameter '{param}' uvoľnený na voliteľný")

    if breaking:
        report("OpenAPI + MCP", breaking, additive)
        print(
            "\n  D-85/3 zakazuje meniť alebo odstraňovať existujúce pole, nástroj,\n"
            "  parameter či endpoint. Pridaj novú verziu/alias, staré nechaj stáť.\n"
            "  Ak je odstránenie zámerne a odsúhlasené, uprav snapshot v tom istom MR\n"
            "  a napíš do popisu, kto to schválil."
        )
        return 1
    if additive:
        report("OpenAPI + MCP", breaking, additive)
        print(
            "\n  Iba pridanie — to D-85/3 dovoľuje. Snapshot v repozitári je ale\n"
            "  zastaraný: regeneruj ho v TOM ISTOM MR\n"
            "    python ci/compat/dump_mcp_tools.py ci/compat/mcp-tools.json\n"
            "    (openapi.json stiahni z artifikátu jobu compat-openapi)\n"
            "  Bez toho sa brána nabudúce pozerá na starý snapshot a odstránenie,\n"
            "  ktoré zmizlo už teraz, nenájde nikto."
        )
        return 2
    print("  OpenAPI aj MCP surface sedí so snapshotom — bez zmeny kontraktu.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

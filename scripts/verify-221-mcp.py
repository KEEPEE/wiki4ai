# Live overenie MCP polovice WIKI4AI-221 na DEV (.219:8099, SSE).
# Kontrola: <name>Utc existuje a Local je odvodený z neho v Europe/Bratislava.
import asyncio, json, os, sys

# Guard a kontrola prostredia musia byť PRED importom 'mcp'. Dôvod je ten istý,
# aký bol opravený vo verify-221.sh (2026-11-21): požiadavka, ktorá zlyhá
# skôr, než odmietnutie zasiahne, sa tvári ako iná chyba. Merané: bez venv
# balíka 'mcp' tento skript pred opravou skončil na ImportError (exit 1)
# aj vtedy, keď MCP_URL ukazoval priamo na produkciu .4.
URL = os.environ.get("MCP_URL", "http://192.0.2.219:8099/sse")
if "192.0.2.4" in URL:
    print("SKONČIL SOM: MCP_URL ukazuje na produkčnú koordináciu (.4). Overuje sa iba na dev .219.")
    raise SystemExit(90)
TOK = os.environ.get("W4A_TOKEN", "")
if not TOK:
    print("SKONČIL SOM: W4A_TOKEN nie je nastavený (token agenta, read+write).")
    raise SystemExit(91)
try:
    from mcp import ClientSession
    from mcp.client.sse import sse_client
except ImportError:
    print("SKONČIL SOM: chýba python balík 'mcp'. Skript beží v venv, nie v systémovej python3:")
    print("  /home/deploy/.dshcache/venv-wiki4ai-mcp/bin/python scripts/verify-221-mcp.py")
    raise SystemExit(92)

# Guard rovnaký ako v verify-221.sh (riaditeľ, WI 6 #789): overovanie behá iba
# na dev. Produkčný token platí aj na dev, takže jediné, čo odlišuje zásobu, je
# adresa — guard musí udrieť skôr, než niečo urobíme.


async def main():
    async with sse_client(URL, headers={"Authorization": f"Bearer {TOK}"}, timeout=25) as (r, w):
        async with ClientSession(r, w) as s:
            await s.initialize()
            tools = await s.list_tools()
            print(f"  nástrojov: {len(tools.tools)}")
            res = await s.call_tool("workitem_get", {"work_item_id": 101})
            txt = "".join(c.text for c in res.content if getattr(c, "text", None))
            try:
                d = json.loads(txt)
            except Exception:
                print("  FAIL: odpoveď nie je JSON:", txt[:200]); return 1
            d = d.get("workItem") or d
            keys = [k for k in d if k.endswith("Utc") or k.endswith("Local")]
            print(f"  kľúče Utc/Local: {keys}")
            ok = True
            for k in [k for k in keys if k.endswith("Utc")]:
                loc = k[:-3] + "Local"
                naive = d.get(k[:-3])
                if d[k] is None:
                    # null čas nemá Local dvojníka zámerne (mcp_server.py:
                    # „z kľúča s null sa nedá odvodiť miestny čas") — nie je to
                    # chyba, je to správne správanie.
                    print(f"    {k}=null (pole nie je vyplnené, Local sa nedáva) — prehliada sa")
                    continue
                print(f"    {k}={d[k]!r}  naive={naive!r}  {loc}={d.get(loc)!r}")
                if not str(d[k]).endswith("Z"):
                    print("    FAIL: Utc nekončí na Z"); ok = False
                if loc not in d:
                    print("    FAIL: chýba Local => obraz nemá IANA databázu"); ok = False
                elif not d[loc].endswith(("+01:00", "+02:00")):
                    print("    FAIL: Local nie je v Europe/Bratislava"); ok = False
            print("  VÝSLEDOK MCP:", "OK" if ok else "FAIL")
            return 0 if ok else 1

sys.exit(asyncio.run(main()))

"""WIKI4AI-258: dokumentácia nesmie učiť secret v argv MCP klienta.

Karta 258 vznikla tak, že token sa dostal do prepisu relácie — nie útokom, ale
cez `ps`. Cesta viedla cez návod: README dlho ukazoval
`"--header", "Authorization: Bearer <MCP_JWT_TOKEN>"` a čitateľ to skopíroval.
Test strážia dve veci:

1. každá **dokumentovaná hodnota hlavičky** (JSON pole `--header`, YAML položka
   `- --header`, JSON objekt `headers`) je odkaz na premenné — nie literál a ani
   placeholder `<MCP_JWT_TOKEN>`, ktorý len hovorí „vlož sem hodnotu“;
2. v žiadnom dokumente repo sa nevyskytuje reťazec tvaru skutočného credentialu.

Shell príklad v runbooku, ktorý ukazuje *špatnú* formu, zámerne netrúfa žiadne
pravidlo: nie je to konfiguračný záznam a neobsahuje token.
"""
import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]

DOC_PATHS = (
    [REPO / "README.md", REPO / "mcp-server" / "README.md"]
    + sorted((REPO / "docs").rglob("*.md"))
)

# Skutočné tvary credentialu, nie placeholder. `w4a_…` alebo `<token>` sem nespadajú.
CREDENTIAL_SHAPES = (
    ("wiki4ai agent token", re.compile(r"w4a_[A-Za-z0-9]{16,}")),
    ("GitLab personal access token", re.compile(r"glpat-[A-Za-z0-9_-]{10,}")),
    ("JWT", re.compile(r"\beyJ[A-Za-z0-9_-]{20,}")),
)

# Miesta, kde dokumentácia uvádza hodnotu MCP hlavičky.
JSON_HEADER_PAIR = re.compile(r'"--header"\s*,\s*"([^"]*)"')
JSON_HEADERS_OBJECT = re.compile(r'"(?:Authorization|X-Wiki4AI-JWT|PRIVATE-TOKEN)"\s*:\s*"([^"]*)"')
YAML_HEADER_ENTRY = re.compile(r"^\s*-\s+--header\s*$")

# Hodnota je v poriadku, ak odkazuje na premenné: `${VAR}` (expanzia klienta),
# `{token}` (jazykový template) alebo `$VAR` (shell). Literál a `<…>` placeholder
# v poriadku nie sú — práve one učia vložiť secret do argv.
ENV_REFERENCE = re.compile(r"\$\{|\{[A-Za-z_]\w*\}|(?<![\w$])\$[A-Za-z_]\w*")


def _documents():
    documents = []
    for path in DOC_PATHS:
        assert path.is_file(), f"strážny test očakáva dokument, ktorý neexistuje: {path}"
        documents.append((path, path.read_text(encoding="utf-8")))
    return documents


def _header_values(lines):
    """(číslo riadky, hodnota) pre každú dokumentovanú hodnotu MCP hlavičky."""
    for index, line in enumerate(lines):
        for match in JSON_HEADER_PAIR.finditer(line):
            yield index + 1, match.group(1)
        for match in JSON_HEADERS_OBJECT.finditer(line):
            yield index + 1, match.group(1)
        if YAML_HEADER_ENTRY.match(line):
            following = lines[index + 1] if index + 1 < len(lines) else ""
            yield index + 1, following.strip().strip("'\"")


def test_documented_header_values_are_env_references():
    offenders = []
    for path, text in _documents():
        for line_number, value in _header_values(text.splitlines()):
            if not ENV_REFERENCE.search(value):
                offenders.append(f"{path.relative_to(REPO)}:{line_number}: {value!r}")
    assert not offenders, (
        "dokumentácia uvádza hodnotu MCP hlavičky priamo (nie odkaz na premenné): "
        + "; ".join(offenders)
        + ". Token patrí do `env` a do args/headers ide '${PREMENNA}' — "
          "mcp-remote ju expanduje sám (WIKI4AI-258)."
    )


def test_no_document_carries_a_credential_shaped_string():
    hits = []
    for path, text in _documents():
        for label, pattern in CREDENTIAL_SHAPES:
            for match in pattern.finditer(text):
                line = text[:match.start()].count("\n") + 1
                hits.append(f"{path.relative_to(REPO)}:{line} — {label}")
    assert not hits, "dokumentácia obsahuje reťazec tvaru skutočného credentialu: " + "; ".join(hits)


def test_readme_documents_the_safe_form():
    readme = (REPO / "README.md").read_text(encoding="utf-8")
    assert '"--header", "Authorization: Bearer ${' in readme, (
        "README neukazuje bezpečný tvar hlavičky s odkazom na premenné."
    )
    assert '"env"' in readme, "README neukazuje `env` blok, kam token patrí."
    assert "docs/runbooks/mcp-client-auth.md" in readme, (
        "README neodkazuje na runbook autentizácie MCP klienta."
    )


def test_readme_does_not_restore_the_argv_example():
    readme = (REPO / "README.md").read_text(encoding="utf-8")
    forbidden = '"--header", "Authorization: Bearer <MCP_JWT_TOKEN>"'
    assert forbidden not in readme, (
        "Do README sa vrátil príklad, ktorý dáva token do argv — presne tá forma, "
        "ktorá unikla do prepisu relácie (WIKI4AI-258)."
    )


def test_runbook_documents_verification_and_rotation():
    runbook = (REPO / "docs" / "runbooks" / "mcp-client-auth.md").read_text(encoding="utf-8")
    for needle in ("ps -eo args", "environ", "revoke", "kill switch", "${WIKI4AI_MCP_TOKEN}"):
        assert needle in runbook, f"runbook neobsahuje '{needle}' — krok, ktorý sa tým učí."

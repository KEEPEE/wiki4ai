"""WIKI4AI-221: časové pečiatky v MCP odpovediach.

Karta má akceptáciu doslovne: *„žiadne pole typu čas bez zóny v OpenAPI/MCP
odpovediach; test parsovania v Pythone `datetime.fromisoformat` dá aware čas."*
Prvý test je teda tá akceptácia v strovej forme — a zvyšok drží to, bez čoho by
sa dala splniť destruktívne (vymazaním naivných polí) alebo falošne (Local
odvodeným odhadom z naivného poľa).
"""

import json
from datetime import datetime
from unittest.mock import MagicMock, patch

import pytest

from mcp_server import _annotate_times, _parse_zoned


def _mock_response(body):
    """Mock urlopen context manager — rovnaký tvar ako iné testy tohto balíka."""
    resp = MagicMock()
    resp.read.return_value = json.dumps(body).encode("utf-8")
    return resp


class TestAkceptaciaKarty:
    def test_fromisoformat_dá_aware_čas(self):
        """Presne to, čo žiada karta: aware čas, nie naivný."""
        payload = {"createdAtUtc": "2026-11-18T15:23:52.290343Z"}

        annotated = _annotate_times(payload)

        utc_parsed = datetime.fromisoformat(annotated["createdAtUtc"].replace("Z", "+00:00"))
        local_parsed = datetime.fromisoformat(annotated["createdAtLocal"])
        assert utc_parsed.tzinfo is not None
        assert local_parsed.tzinfo is not None
        # Ten istý okamih, iný popis. Ak by sa Local líšil o hodinu, toto padne.
        assert utc_parsed == local_parsed

    def test_local_sa_píše_s_offsetom_a_nie_jako_naivný_reťazec(self):
        annotated = _annotate_times({"createdAtUtc": "2026-11-18T15:23:52Z"})
        assert annotated["createdAtLocal"].endswith("+01:00")

    def test_zimný_a_letný_offset_sa_líšia_lebo_bratislava_má_stredomorský_čas(self):
        """Offset pevný na +01:00 by prešiel v novembri a zlyhal v júli.

        To je presne chyba, ktorú agent robí rukou — a ktorú by tento test
        odhalil aj keby niekto „zjednodušil" _LOCAL_TZ na pevný offset.
        """
        winter = _annotate_times({"leaseExpiresAtUtc": "2026-11-21T10:00:00Z"})
        summer = _annotate_times({"leaseExpiresAtUtc": "2026-07-21T10:00:00Z"})

        assert winter["leaseExpiresAtLocal"].endswith("+01:00")
        assert summer["leaseExpiresAtLocal"].endswith("+02:00")
        assert winter["leaseExpiresAtLocal"].startswith("2026-11-21T11:00:00")
        assert summer["leaseExpiresAtLocal"].startswith("2026-07-21T12:00:00")


class TestNemeníSaNičIné:
    def test_naivné_pole_ostáva_presne_ako_bolo(self):
        """Spätná kompatibilita (D-85): staré pole sa nemaže ani netransformuje."""
        payload = {"createdAt": "2026-11-18T15:23:52.290343",
                   "createdAtUtc": "2026-11-18T15:23:52.290343Z"}

        annotated = _annotate_times(payload)

        assert annotated["createdAt"] == "2026-11-18T15:23:52.290343"

    def test_naivný_reťazec_nedostane_local_lebo_by_sme_hádali_zónu(self):
        """Kľúč bez `Utc` a bez zóny je naivné pole — Local k nemu je hádanie.

        Práve toto je chyba z karty: 15:23 bez zóny sa interpretuje ako miestny
        čas. Keby sme k naivnému poľu pridali Local, MCP by chybu zopakoval.
        """
        annotated = _annotate_times({"createdAt": "2026-11-18T15:23:52.290343"})
        assert "createdAtLocal" not in annotated

    def test_kľúč_končiaci_Utc_ale_nie_čas_dvojníka_nedostane(self):
        """Pravidlo je viazané na formát hodnoty, nie na meno kľúča."""
        annotated = _annotate_times({"reportUtc": "nie je čas", "countUtc": 5})
        assert annotated == {"reportUtc": "nie je čas", "countUtc": 5}

    def test_null_hodnota_nedostane_local(self):
        """ReservationDTO.releasedAt je null, keď je rezervácia aktívna."""
        annotated = _annotate_times({"releasedAtUtc": None})
        assert annotated == {"releasedAtUtc": None}

    def test_rekurzia_cez_zoznam_a_vnorený_dict(self):
        """Inbox aj zoznamy work itemov chodia ako pole objektov."""
        payload = {
            "items": [
                {"id": 1, "createdAtUtc": "2026-11-21T09:00:00Z"},
                {"id": 2, "nested": {"leaseExpiresAtUtc": "2026-11-21T10:30:00Z"}},
            ]
        }

        annotated = _annotate_times(payload)

        assert annotated["items"][0]["createdAtLocal"].endswith("+01:00")
        assert annotated["items"][1]["nested"]["leaseExpiresAtLocal"].endswith("+01:00")
        # Pôvodný objekt sa nesmie meniť — volajúci si ho môže držať.
        assert "createdAtLocal" not in payload["items"][0]

    def test_prázdny_a_nedict_vráti_hodnotu_bez_zmeny(self):
        assert _annotate_times([]) == []
        assert _annotate_times({}) == {}
        assert _annotate_times("text") == "text"
        assert _annotate_times(None) is None


class TestParseZoned:
    @pytest.mark.parametrize("value", [
        "", "not-a-date", "2026-11-18T15:23:52", None, 5, {"a": 1},
    ])
    def test_naivné_a_neplatné_hodnoty_vrácia_None(self, value):
        """Naivné aj nezmyselné hodnoty musia spadnúť do None, nie do výnimky."""
        assert _parse_zoned(value) is None

    def test_offset_sa_akceptuje_ako_zóna(self):
        parsed = _parse_zoned("2026-11-18T16:23:52+01:00")
        assert parsed is not None and parsed.utcoffset().total_seconds() == 3600


class TestApiRequestAnotuje:
    """Anotácia sedí v jedinom bode, kadiaľ prechádzajú odpovede backendu."""

    @patch("mcp_server.urlopen")
    def test_api_request_prida_local_k_utc_dvojníkovi(self, mock_urlopen):
        mock_urlopen.return_value.__enter__.return_value = _mock_response({
            "id": 7,
            "createdAt": "2026-11-18T15:23:52.290343",
            "createdAtUtc": "2026-11-18T15:23:52.290343Z",
        })

        from mcp_server import _api_request

        result = _api_request("GET", "/v1/work-items/7/comments")

        assert result["createdAt"] == "2026-11-18T15:23:52.290343"
        assert result["createdAtUtc"] == "2026-11-18T15:23:52.290343Z"
        assert result["createdAtLocal"] == "2026-11-18T16:23:52.290343+01:00"

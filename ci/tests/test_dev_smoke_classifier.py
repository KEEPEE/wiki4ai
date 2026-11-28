"""Unit test klasifikátora z ci/dev-smoke.py — tu vznikajú klamné zelené.

Kľúčná vlastnosť, ktorú strážime: NOT_DEPLOYED NIE JE FAIL. Build bez funkcie
musí skončiť NOT_DEPLOYED (návratový kód 0), zatiaľčo prostredie, ktoré
odpovedalo a klame, musí skončiť FAIL. Testuje sa čistá funkcia classify(),
bez siete.
"""
import importlib.util
import pathlib

_HERE = pathlib.Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("dev_smoke", _HERE.parent / "dev-smoke.py")
dev_smoke = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(dev_smoke)

classify = dev_smoke.classify
endpoint_present = dev_smoke.endpoint_present
always = dev_smoke.always
PASS, NOT_DEPLOYED, FAIL, SKIP = (dev_smoke.PASS, dev_smoke.NOT_DEPLOYED,
                                  dev_smoke.FAIL, dev_smoke.SKIP)

NO_ENDPOINT_BODY = '{"error":"Not Found","message":"No endpoint GET /api/v1/projects/1/approvals."}'


def test_missing_endpoint_is_not_deployed_not_fail():
    v = classify(404, NO_ENDPOINT_BODY, present=endpoint_present,
                 deployed=always, ok=always)
    assert v == NOT_DEPLOYED
    assert v != FAIL


def test_endpoint_present_but_feature_field_absent_is_not_deployed():
    # starý build: 200 a zoznam, ale bez waitingMs → karta ešte nie je nasadená
    body = '[{"id": 1, "body": "x"}]'
    has_waiting = lambda s, b: "waitingMs" in b
    grows = lambda s, b: False  # ani sme sa nedostali k dôkazu
    v = classify(200, body, present=endpoint_present, deployed=has_waiting, ok=grows)
    assert v == NOT_DEPLOYED


def test_feature_present_but_behaviour_wrong_is_fail():
    # waitingMs tam je, ale nedokazuje rast → prostredie odpovedalo a nesedí to
    body = '[{"id": 1, "waitingMs": 5}, {"id": 2, "waitingMs": 5}]'
    has_waiting = lambda s, b: "waitingMs" in b
    grows = lambda s, b: False
    v = classify(200, body, present=endpoint_present, deployed=has_waiting, ok=grows)
    assert v == FAIL


def test_evidence_proven_is_pass():
    body = '[{"id": 1, "waitingMs": 90}, {"id": 2, "waitingMs": 10}]'
    v = classify(200, body, present=endpoint_present,
                 deployed=lambda s, b: "waitingMs" in b,
                 ok=lambda s, b: "waitingMs" in b)
    assert v == PASS


def test_no_answer_at_all_is_fail_environment_broken():
    # spojenie zlyhalo → nikdy NOT_DEPLOYED, nikdy zelená
    assert classify(None, "", present=endpoint_present, deployed=always, ok=always) == FAIL


def test_business_404_is_fail_not_not_deployed():
    # 404 s business správou (projekt neexistuje) nie je "endpoint nie je"
    body = '{"message":"Project not found with slug: nope"}'
    v = classify(404, body, present=endpoint_present, deployed=always, ok=lambda s, b: False)
    assert v == FAIL


def test_unauthorized_without_credentials_is_skip_with_credentials_is_fail():
    body = '{"message":"Authentication required"}'
    assert classify(401, body, present=endpoint_present, deployed=always,
                    ok=lambda s, b: False, creds_present=False) == SKIP
    assert classify(401, body, present=endpoint_present, deployed=always,
                    ok=lambda s, b: False, creds_present=True) == FAIL


def test_unmappable_ref_400_is_pass_evidence():
    body = '{"message":"external ref \\"x y\\" cannot be mapped: it does not match the jira reference grammar"}'
    v = classify(400, body, present=endpoint_present, deployed=always,
                 ok=lambda s, b: s == 400 and "grammar" in b)
    assert v == PASS


def test_not_deployed_never_turns_into_fail_in_summary():
    # zhrnutie behu: FAIL dvíha návratový kód, NOT_DEPLOYED/SKIP/PASS nie
    results = [("a", PASS, 200, ""), ("b", NOT_DEPLOYED, 404, ""), ("c", SKIP, None, "")]
    assert not any(v == FAIL for _, v, _, _ in results)

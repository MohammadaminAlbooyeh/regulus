"""``RegulusClient`` and the session-state mapping."""

from __future__ import annotations

import csv
import json
import logging
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path

import httpx
import pytest

from regulus_adk import Decision, RegulusClient, RegulusUnavailableError
from regulus_adk import state as rs


@pytest.mark.parametrize("bad", [
    "localhost:8787",
    "127.0.0.1:8787",
    "ftp://example.com",
    "http://",
    "http://localhost:87x7",
    "http://localhost:99999",
    "http://localhost:0",
])
def test_invalid_base_url_is_an_error(bad):
    with pytest.raises(ValueError, match="base_url") as exc:
        RegulusClient(bad)
    assert bad in str(exc.value)


@pytest.mark.parametrize("bad", ["localhost:8787", "http://localhost:87x7"])
def test_invalid_base_url_from_environment_names_the_variable(monkeypatch, bad):
    monkeypatch.setenv("REGULUS_SERVER_URL", bad)
    with pytest.raises(ValueError, match="REGULUS_SERVER_URL") as exc:
        RegulusClient()
    assert bad in str(exc.value)


def test_valid_base_url_strips_trailing_slash():
    client = RegulusClient("https://regulus.internal:8443/")
    assert client.base_url == "https://regulus.internal:8443"


def test_timeout_reads_the_environment(monkeypatch):
    monkeypatch.setenv("REGULUS_SERVER_TIMEOUT", "0.5")
    client = RegulusClient("http://x")
    assert client.timeout == 0.5
    assert client._http.timeout.read == 0.5


def test_explicit_timeout_wins_over_the_environment(monkeypatch):
    monkeypatch.setenv("REGULUS_SERVER_TIMEOUT", "0.5")
    client = RegulusClient("http://x", timeout=9.0)
    assert client.timeout == 9.0


@pytest.mark.parametrize("timeout", [0, -1, float("nan"), float("inf"), float("-inf"), True, "5"])
def test_invalid_explicit_timeout_is_an_error(timeout):
    with pytest.raises(ValueError, match="timeout"):
        RegulusClient("http://x", timeout=timeout)


@pytest.mark.parametrize("timeout", [0.5, 5])
def test_valid_explicit_timeout_is_preserved(timeout):
    client = RegulusClient("http://x", timeout=timeout)
    assert client.timeout == timeout


def test_valid_explicit_timeout_wins_over_an_invalid_environment(monkeypatch):
    monkeypatch.setenv("REGULUS_SERVER_TIMEOUT", "nan")
    client = RegulusClient("http://x", timeout=0.5)
    assert client.timeout == 0.5


def test_timeout_defaults_to_five_seconds(monkeypatch):
    monkeypatch.delenv("REGULUS_SERVER_TIMEOUT", raising=False)
    assert RegulusClient("http://x").timeout == 5.0


@pytest.mark.parametrize("bad", ["abc", "0", "-1", "nan", "inf"])
def test_invalid_timeout_is_an_error(monkeypatch, bad):
    monkeypatch.setenv("REGULUS_SERVER_TIMEOUT", bad)
    with pytest.raises(ValueError, match="REGULUS_SERVER_TIMEOUT"):
        RegulusClient("http://x")


async def test_async_with_closes_the_client():
    async with RegulusClient("http://x") as client:
        assert not client._http.is_closed
    assert client._http.is_closed


async def test_check_sends_the_api_shape_and_the_token():
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["auth"] = request.headers.get("authorization")
        seen["body"] = request.read()
        return httpx.Response(200, json={"decision": "allow", "texts": ["<EMAIL_1>"], "redactions": {"EMAIL": 1}})

    client = RegulusClient("http://x", token="t", transport=httpx.MockTransport(handler))
    d = await client.check("model", {"tenant_id": "acme"}, target="m", texts=["a@b.com"])
    assert d.allowed and d.texts == ["<EMAIL_1>"] and d.redactions == {"EMAIL": 1}
    assert seen["auth"] == "Bearer t"
    assert b'"phase":"model"' in seen["body"].replace(b" ", b"")


async def test_check_sends_args_only_when_given():
    bodies = []

    def handler(request: httpx.Request) -> httpx.Response:
        bodies.append(json.loads(request.content))
        return httpx.Response(200, json={"decision": "allow", "texts": [], "redactions": {}})

    async with RegulusClient("http://x", transport=httpx.MockTransport(handler)) as client:
        await client.check("tool", {"tenant_id": "acme"}, target="payment", args={"amount": 50})
        await client.check("tool", {"tenant_id": "acme"}, target="payment")

    assert bodies[0]["args"] == {"amount": 50}
    assert "args" not in bodies[1]


@pytest.mark.parametrize("extra", [
    {},
    {"resource": "model-a", "message": "completed", "details": {"tokens": 7}},
])
async def test_record_sends_the_audit_event(extra):
    context = {"tenant_id": "acme"}

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "POST"
        assert request.url.path == "/v1/audit/events"
        assert json.loads(request.content) == {
            "context": context, "type": "model", "operation": "model.call", "outcome": "success", **extra,
        }
        return httpx.Response(200, json={"event_id": "evt-1"})

    async with RegulusClient("http://x", transport=httpx.MockTransport(handler)) as client:
        event = await client.record(context, type="model", operation="model.call", **extra)
    assert event == {"event_id": "evt-1"}


async def test_record_reports_the_operation_and_status_on_server_error():
    transport = httpx.MockTransport(lambda request: httpx.Response(500))
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await client.record({}, type="model", operation="model.call")
    assert "model.call" in str(exc.value)
    assert "500" in str(exc.value)


async def test_record_preserves_the_original_transport_error():
    error = httpx.ConnectError("unreachable")

    def handler(request: httpx.Request) -> httpx.Response:
        raise error

    async with RegulusClient("http://x", transport=httpx.MockTransport(handler)) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await client.record({}, type="model", operation="model.call")
    assert exc.value.__cause__ is error


async def test_record_raises_unavailable_on_an_unreadable_200():
    transport = httpx.MockTransport(lambda request: httpx.Response(200, text="<html>oops</html>"))
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await client.record({}, type="model", operation="model.call")
    assert str(exc.value) == "Could not record model.call: unreadable response"
    assert isinstance(exc.value.__cause__, json.JSONDecodeError)


@pytest.mark.parametrize("body", [[], "ok", 1, None])
async def test_record_raises_unavailable_on_a_non_object_json_200(body):
    transport = httpx.MockTransport(
        lambda request: httpx.Response(200, content=json.dumps(body), headers={"content-type": "application/json"})
    )
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await client.record({}, type="model", operation="model.call")
    assert str(exc.value) == "Could not record model.call: unexpected response"


async def test_health_raises_unavailable_on_an_unreadable_200():
    transport = httpx.MockTransport(lambda request: httpx.Response(200, text="<html>oops</html>"))
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await client.health()
    assert isinstance(exc.value.__cause__, json.JSONDecodeError)


@pytest.mark.parametrize("body", [[], "ok", 1, None])
async def test_health_raises_unavailable_on_a_non_object_json_200(body):
    transport = httpx.MockTransport(
        lambda request: httpx.Response(200, content=json.dumps(body), headers={"content-type": "application/json"})
    )
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await client.health()
    assert str(exc.value) == "Could not read health: unexpected response"


async def test_health_returns_the_answer():
    answer = {"version": "1.0.0", "profile": "uk-gdpr", "controls": []}
    transport = httpx.MockTransport(lambda request: httpx.Response(200, json=answer))
    async with RegulusClient("http://x", transport=transport) as client:
        assert await client.health() == answer


async def test_a_short_texts_answer_is_not_trusted():
    client = RegulusClient("http://x", transport=httpx.MockTransport(
        lambda r: httpx.Response(200, json={"decision": "allow", "texts": []})))
    d = await client.check("model", {}, texts=["NINO AB123456C"])
    assert not d.allowed and d.code == "control_plane_unreachable"


async def test_garbage_is_a_block():
    client = RegulusClient("http://x", transport=httpx.MockTransport(lambda r: httpx.Response(200, text="<html>")))
    assert (await client.check("run", {})).code == "control_plane_unreachable"


@pytest.mark.parametrize(("answer", "texts"), [
    ([], None),
    ({}, None),
    ({"decision": 1}, None),
    ({"decision": "block", "control": ["x"]}, None),
    ({"decision": "block", "code": 123}, None),
    ({"decision": "block", "reason": {"a": 1}}, None),
    ({"decision": "block", "clause": ["SYSC"]}, None),
    ({"decision": "block", "message": False}, None),
    ({"decision": "allow", "audit": "x"}, None),
    ({"decision": "allow", "texts": "xyz"}, ["one", "two", "three"]),
    ({"decision": "allow", "texts": [1, 2]}, ["one", "two"]),
    ({"decision": "allow", "redactions": ["EMAIL"]}, None),
])
async def test_an_unreadable_check_answer_fails_closed(answer, texts):
    client = RegulusClient("http://x", transport=httpx.MockTransport(
        lambda r: httpx.Response(200, json=answer)))
    d = await client.check("model", {}, texts=texts)
    assert not d.allowed and d.code == "control_plane_unreachable"


@pytest.mark.parametrize("answer", [
    {"decision": "permit"},
    {"decision": "ALLOW"},
    {"decision": ""},
])
async def test_an_unknown_decision_fails_closed(answer):
    client = RegulusClient("http://x", transport=httpx.MockTransport(
        lambda r: httpx.Response(200, json=answer)))
    d = await client.check("model", {})
    assert not d.allowed and d.code == "control_plane_unreachable"


@pytest.mark.parametrize("decision", ["allow", "block", "require_confirmation", "halt"])
async def test_valid_decisions_round_trip(decision):
    client = RegulusClient("http://x", transport=httpx.MockTransport(
        lambda r: httpx.Response(200, json={"decision": decision})))
    d = await client.check("model", {})
    assert d.decision == decision


def test_refusals_have_the_java_tool_result_shape():
    d = Decision("block", "regulus-policy", "tool_denied", "no mandate", "FCA SYSC 6.1.1R", "Regulus blocked this call")
    assert d.as_tool_result() == {
        "error": "Regulus blocked this call",
        "regulus": {"decision": "block", "control": "regulus-policy", "code": "tool_denied",
                    "reason": "no mandate", "clause": "FCA SYSC 6.1.1R"},
    }


# ── kill switch (offline) ──────────────────────────────────────────────────
# The server-backed coverage in tests/test_server.py is skipped without a running
# regulus-server. These pin the URL path, the scope quoting and the request body.

def _kill_switch_recorder(seen: list[dict], status: int = 200) -> httpx.MockTransport:
    def handler(request: httpx.Request) -> httpx.Response:
        seen.append({
            "method": request.method,
            # raw_path keeps the percent-encoding; URL.path is already decoded.
            "path": request.url.raw_path.decode("ascii"),
            "body": json.loads(request.content) if request.content else None,
        })
        return httpx.Response(status, json={"status": "ok"})

    return httpx.MockTransport(handler)


async def test_kill_switch_reads_the_global_scope():
    seen: list[dict] = []
    async with RegulusClient("http://x", transport=_kill_switch_recorder(seen)) as client:
        assert await client.kill_switch("global") == {"status": "ok"}
    assert seen == [{"method": "GET", "path": "/v1/kill-switch/global", "body": None}]


async def test_activate_kill_switch_keeps_the_scope_colon_unescaped():
    seen: list[dict] = []
    async with RegulusClient("http://x", transport=_kill_switch_recorder(seen)) as client:
        await client.activate_kill_switch("app:bank", "alice", "drill")
    assert seen == [{
        "method": "POST",
        "path": "/v1/kill-switch/app:bank/activate",
        "body": {"operator": "alice", "reason": "drill"},
    }]


@pytest.mark.parametrize(("scope", "encoded"), [
    ("tenant:acme corp", "tenant:acme%20corp"),
    ("tenant:acme/corp", "tenant:acme%2Fcorp"),
])
async def test_kill_switch_percent_encodes_unsafe_scope_characters(scope, encoded):
    seen: list[dict] = []
    async with RegulusClient("http://x", transport=_kill_switch_recorder(seen)) as client:
        await client.activate_kill_switch(scope, "alice", "drill")
    assert seen[0]["path"] == f"/v1/kill-switch/{encoded}/activate"


@pytest.mark.parametrize(("call", "message"), [
    (lambda c: c.kill_switch("app:bank"), "Could not read kill switch app:bank: unreadable response"),
    (lambda c: c.activate_kill_switch("app:bank", "alice", "drill"),
     "Could not activate kill switch app:bank: unreadable response"),
    (lambda c: c.request_kill_switch_deactivation("app:bank", "alice", "drill"),
     "Could not request deactivation of kill switch app:bank: unreadable response"),
    (lambda c: c.confirm_kill_switch_deactivation("app:bank", "bob"),
     "Could not confirm deactivation of kill switch app:bank: unreadable response"),
])
async def test_kill_switch_raises_unavailable_on_an_unreadable_200(call, message):
    transport = httpx.MockTransport(lambda request: httpx.Response(200, text="<html>"))
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await call(client)
    assert str(exc.value) == message
    assert isinstance(exc.value.__cause__, json.JSONDecodeError)


@pytest.mark.parametrize(("call", "message"), [
    (lambda c: c.kill_switch("app:bank"), "Could not read kill switch app:bank: unexpected response"),
    (lambda c: c.activate_kill_switch("app:bank", "alice", "drill"),
     "Could not activate kill switch app:bank: unexpected response"),
    (lambda c: c.request_kill_switch_deactivation("app:bank", "alice", "drill"),
     "Could not request deactivation of kill switch app:bank: unexpected response"),
    (lambda c: c.confirm_kill_switch_deactivation("app:bank", "bob"),
     "Could not confirm deactivation of kill switch app:bank: unexpected response"),
])
@pytest.mark.parametrize("body", [[1, 2], "ok", None])
async def test_kill_switch_raises_unavailable_on_a_non_object_json_200(call, message, body):
    transport = httpx.MockTransport(
        lambda request: httpx.Response(200, content=json.dumps(body), headers={"content-type": "application/json"})
    )
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(RegulusUnavailableError) as exc:
            await call(client)
    assert str(exc.value) == message


async def test_kill_switch_error_status_still_raises_http_status_error():
    async with RegulusClient("http://x", transport=_kill_switch_recorder([], status=503)) as client:
        with pytest.raises(httpx.HTTPStatusError):
            await client.kill_switch("global")


async def test_deactivation_and_confirmation_send_the_right_paths_and_bodies():
    seen: list[dict] = []
    async with RegulusClient("http://x", transport=_kill_switch_recorder(seen)) as client:
        await client.request_kill_switch_deactivation("app:bank", "alice", "drill")
        await client.confirm_kill_switch_deactivation("app:bank", "bob")
    assert seen == [
        {"method": "POST", "path": "/v1/kill-switch/app:bank/deactivate",
         "body": {"operator": "alice", "reason": "drill"}},
        {"method": "POST", "path": "/v1/kill-switch/app:bank/confirm",
         "body": {"operator": "bob"}},
    ]


@pytest.mark.parametrize("call", [
    lambda c: c.kill_switch("global"),
    lambda c: c.activate_kill_switch("app:bank", "alice", "drill"),
    lambda c: c.request_kill_switch_deactivation("app:bank", "alice"),
    lambda c: c.confirm_kill_switch_deactivation("app:bank", "bob"),
])
async def test_kill_switch_methods_raise_on_a_non_2xx_answer(call):
    transport = httpx.MockTransport(lambda r: httpx.Response(503, json={"error": "unavailable"}))
    async with RegulusClient("http://x", transport=transport) as client:
        with pytest.raises(httpx.HTTPStatusError) as exc:
            await call(client)
    assert exc.value.response.status_code == 503


@pytest.mark.parametrize("bad_scope", ["", " ", "tenant", "app:", "app: ", "tenant: acme", "app:\tbank", "region:eu"])
@pytest.mark.parametrize("call", [
    lambda c, s: c.kill_switch(s),
    lambda c, s: c.activate_kill_switch(s, "alice"),
    lambda c, s: c.request_kill_switch_deactivation(s, "alice"),
    lambda c, s: c.confirm_kill_switch_deactivation(s, "bob"),
])
async def test_kill_switch_rejects_a_bad_scope_before_any_request(call, bad_scope):
    seen: list[dict] = []
    async with RegulusClient("http://x", transport=_kill_switch_recorder(seen)) as client:
        with pytest.raises(ValueError) as exc:
            await call(client, bad_scope)
    assert seen == []
    assert repr(bad_scope) in str(exc.value)
    assert "global" in str(exc.value) and "app:<app_name>" in str(exc.value)


# RegulusStateTest reads the same scalar cases and expected wire values.
def _parse_scalar(kind: str, raw: str):
    if kind == "bool":
        if raw == "true":
            return True
        if raw == "false":
            return False
        raise ValueError(f"unexpected bool fixture: {raw!r}")
    if kind == "int":
        return int(raw)
    if kind == "float":
        return float(raw)
    raise ValueError(f"unexpected scalar fixture type: {kind!r}")


def _state_scalars(kind: str | None = None):
    with Path(__file__).with_name("state-scalars.csv").open(encoding="utf-8", newline="") as cases:
        return [
            (_parse_scalar(row["type"], row["value"]), row["expected"])
            for row in csv.DictReader(cases)
            if kind is None or row["type"] == kind
        ]


@pytest.mark.parametrize(("value", "expected"), _state_scalars("float"))
def test_float_attributes_match_javas_double_tostring(value, expected):
    assert rs.read({rs.ATTRIBUTE_PREFIX + "a": value}) == {"attributes": {"a": expected}}


@pytest.mark.parametrize(("state_key", "field_name"), [
    (rs.PURPOSE_CODE, "purpose_code"),
    (rs.SUBJECT_ID, "subject_id"),
    (rs.TENANT_ID, "tenant_id"),
    (rs.REGION, "region"),
])
@pytest.mark.parametrize(("value", "expected"), _state_scalars())
def test_plain_fields_match_java(state_key, field_name, value, expected):
    assert rs.read({state_key: value}) == {field_name: expected}


# RegulusStateTest reads the same inputs and expected wire values.
def _identity_expiries():
    with Path(__file__).with_name("identity-expiries.csv").open(encoding="utf-8", newline="") as cases:
        return [(row["value"], row["expected"]) for row in csv.DictReader(cases)]


@pytest.mark.parametrize(("value", "expected"), _identity_expiries())
def test_identity_expiry_matches_java(value, expected):
    assert rs.read({rs.IDENTITY_EXPIRES_AT: value}) == {"identity_expires_at": expected}


def test_datetime_expiry_needs_a_timezone_and_is_sent_in_utc():
    zone = timezone(timedelta(hours=5, minutes=30))
    expiry = datetime(2030, 1, 1, 5, 30, microsecond=123000, tzinfo=zone)
    assert rs.read({rs.IDENTITY_EXPIRES_AT: expiry}) == {"identity_expires_at": "2030-01-01T00:00:00.123Z"}
    assert rs.read({rs.IDENTITY_EXPIRES_AT: expiry.replace(tzinfo=None)}) == {"identity_expires_at": rs.EPOCH}


def test_expiry_outside_the_utc_datetime_range_fails_closed():
    expiry = datetime.min.replace(tzinfo=timezone(timedelta(hours=1)))
    assert rs.read({rs.IDENTITY_EXPIRES_AT: expiry}) == {"identity_expires_at": rs.EPOCH}


# PolicyDeciderPolicySetTest reads the same cases and expected wire values.
def _policy_attributes():
    with Path(__file__).with_name("policy-attributes.csv").open(encoding="utf-8", newline="") as cases:
        return [(row["case"], row["expected"]) for row in csv.DictReader(cases)]


_POLICY_ATTRIBUTE_VALUES = {
    "str": "hello",
    "bool_true": True,
    "bool_false": False,
    "int": 42,
    "float": 1.5,
    "decimal": Decimal("12.34"),
    "dict": {"tier": 1},
    "list": [True, False],
    "list_with_none": [None],
    "datetime": datetime(2026, 12, 20, 10, tzinfo=timezone.utc),
}


@pytest.mark.parametrize(("case", "expected"), _policy_attributes())
def test_policy_attributes_match_java(caplog, case, expected):
    value = _POLICY_ATTRIBUTE_VALUES[case]
    with caplog.at_level(logging.WARNING, logger="regulus_adk"):
        result = rs.read({rs.ATTRIBUTE_PREFIX + "attr": value})
    if expected == "":
        assert "attributes" not in result
        assert any(
            "attr" in record.getMessage() and type(value).__name__ in record.getMessage()
            for record in caplog.records
        )
    else:
        assert result == {"attributes": {"attr": expected}}
        assert not caplog.records


def test_state_mapping():
    assert rs.read(None) == {}
    assert rs.read({rs.PURPOSE_CODE: "  ", rs.REGION: "europe-west2"}) == {"region": "europe-west2"}
    assert rs.read({rs.IDENTITY_EXPIRES_AT: "  "}) == {}
    assert rs.read({rs.ATTRIBUTE_PREFIX + "a": True})["attributes"] == {"a": "true"}
    assert rs.read({rs.ATTRIBUTE_PREFIX + "a": False})["attributes"] == {"a": "false"}
    assert rs.read({rs.ATTRIBUTE_PREFIX + "a": 1})["attributes"] == {"a": "1"}
    assert "attributes" not in rs.read({rs.ATTRIBUTE_PREFIX + "a": "  ", rs.ATTRIBUTE_PREFIX + "b": None})
    # Same cases as the Java test (RegulusStateTest.blankAttributeNamesAreDropped).
    assert "attributes" not in rs.read({rs.ATTRIBUTE_PREFIX: "x"})
    assert "attributes" not in rs.read({rs.ATTRIBUTE_PREFIX + " ": "x"})
    assert rs.read({rs.ATTRIBUTE_PREFIX + "first name": "true"})["attributes"] == {
        "first name": "true"
    }

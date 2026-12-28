"""``RegulusPlugin`` inside a real ADK ``InMemoryRunner``, against a fake control plane."""

from __future__ import annotations

import httpx
import pytest

from regulus_adk import RegulusPlugin, RegulusUnavailableError
from regulus_adk import state as rs
from regulus_adk.client import RegulusClient

from conftest import FakeControlPlane, block, call_tool, final_text, make_harness, text, tool_response


async def test_pii_is_redacted_before_the_model_and_in_its_reply():
    h = make_harness([text("Noted: your NINO is AB123456C.")])
    events, _ = await h.run("My NINO is AB123456C")

    assert "AB123456C" not in h.llm.everything_sent()
    assert "<NINO_1>" in h.llm.everything_sent()
    assert final_text(events) == "Noted: your NINO is <NINO_1>."
    assert h.plane.phases() == ["run", "agent", "model", "model_output"]
    assert h.plane.operations() == ["agent.start", "model.call"]


async def test_pii_in_a_tool_result_is_redacted_before_it_goes_back_to_the_model():
    h = make_harness([call_tool("lookup_customer", {"customer_id": "cust-9"}), text("Found them.")])
    events, _ = await h.run("Look up customer cust-9")

    sent = h.llm.everything_sent()
    assert "<NINO_1>" in sent and "<EMAIL_1>" in sent
    assert "AB123456C" not in sent and "jo@example.com" not in sent
    second = h.llm.requests[1]
    response = next(p.function_response.response for c in second.contents for p in (c.parts or [])
                    if p.function_response is not None)
    assert response == {"nino": "<NINO_1>", "notes": ["mail <EMAIL_1>"], "balance": 1200}

    # The tool got its real argument, and its own result (kept in the session) is unchanged.
    assert h.tools.lookups == ["cust-9"]
    assert tool_response(events, "lookup_customer") == {
        "nino": "AB123456C", "notes": ["mail jo@example.com"], "balance": 1200}

    model_checks = [c for c in h.plane.checks if c["phase"] == "model"]
    assert model_checks[1]["texts"][-2:] == ["AB123456C", "mail jo@example.com"]
    assert "cust-9" not in model_checks[1]["texts"], "function-call arguments are not sent for redaction"


async def test_a_short_texts_answer_fails_closed_rather_than_send_a_tool_result_unredacted():
    plane = FakeControlPlane(
        decide=lambda b: {"decision": "allow", "texts": b["texts"][:1]} if len(b.get("texts", [])) > 1 else None)
    h = make_harness([call_tool("lookup_customer", {"customer_id": "cust-9"}), text("Found them.")], plane)
    events, _ = await h.run("Look up customer cust-9")

    assert len(h.llm.requests) == 1, "the request carrying the tool result never reached the model"
    assert "control_plane_unreachable" in final_text(events)


async def test_the_context_comes_from_session_state():
    h = make_harness([text("hi")])
    await h.run("hello", {**_ok(), rs.SUBJECT_ID: "cust-9", rs.ATTRIBUTE_PREFIX + "vulnerable_customer": "false",
                          rs.IDENTITY_EXPIRES_AT: "not a date"})
    model = next(c for c in h.plane.checks if c["phase"] == "model")
    ctx = model["context"]
    assert model["target"] == "gemini-2.5-flash"
    assert ctx["app_name"] == "bank" and ctx["agent_name"] == "assistant" and ctx["user_id"] == "u1"
    assert ctx["purpose_code"] == "account-servicing" and ctx["region"] == "europe-west2"
    assert ctx["tenant_id"] == "acme" and ctx["subject_id"] == "cust-9"
    assert ctx["attributes"] == {"vulnerable_customer": "false"}
    assert ctx["identity_expires_at"] == rs.EPOCH, "an unparseable expiry fails closed"
    assert ctx["session_id"] and ctx["invocation_id"]


async def test_a_python_bool_attribute_reaches_the_control_plane_as_java_writes_it():
    h = make_harness([text("hi")])
    await h.run("hello", {**_ok(), rs.ATTRIBUTE_PREFIX + "vulnerable_customer": True,
                          rs.ATTRIBUTE_PREFIX + "automated_legal_effect": False})
    model = next(c for c in h.plane.checks if c["phase"] == "model")
    assert model["context"]["attributes"] == {"vulnerable_customer": "true", "automated_legal_effect": "false"}


async def test_a_blocked_model_call_never_reaches_the_model():
    plane = FakeControlPlane(decide=lambda b: block("regulus-policy", "missing_purpose") if b["phase"] == "model" else None)
    h = make_harness([text("should not be sent")], plane)
    events, _ = await h.run("hello")

    assert h.llm.requests == []
    assert "missing_purpose" in final_text(events)
    assert "model.call" not in plane.operations(), "a refusal is not logged as a model call"


async def test_a_policy_deny_blocks_the_tool_and_the_tool_body_never_runs():
    plane = FakeControlPlane(
        decide=lambda b: block("regulus-policy", "tool_denied") if b.get("target") == "transfer_funds" else None)
    h = make_harness([call_tool("transfer_funds", {"amount": 100}), text("I could not do that.")], plane)
    events, _ = await h.run("Send 100")

    assert h.tools.transfers == 0
    response = tool_response(events, "transfer_funds")
    assert response["regulus"]["code"] == "tool_denied"
    assert "tool_denied" in response["error"]
    assert "tool.call" not in plane.operations()


async def test_an_allowed_tool_runs_and_is_audited_by_argument_name():
    h = make_harness([call_tool("transfer_funds", {"amount": 5}), text("Sent.")])
    await h.run("Send 5")

    assert h.tools.transfers == 1
    tool_event = next(e for e in h.plane.events if e["operation"] == "tool.call")
    assert tool_event["resource"] == "transfer_funds"
    assert tool_event["details"] == {"argument_names": ["amount"]}


async def test_before_tool_callback_forwards_tool_args_without_auditing_values():
    h = make_harness([call_tool("transfer_funds", {"amount": 50}), text("Sent.")])
    await h.run("Send 50")

    tool_check = next(c for c in h.plane.checks if c["phase"] == "tool")
    assert tool_check["target"] == "transfer_funds"
    assert tool_check["args"] == {"amount": 50}
    tool_event = next(e for e in h.plane.events if e["operation"] == "tool.call")
    assert tool_event["details"] == {"argument_names": ["amount"]}


async def test_a_required_confirmation_asks_a_human_and_the_tool_waits():
    plane = FakeControlPlane(decide=lambda b: block("regulus-policy", "vulnerable_customer", "require_confirmation")
                             if b["phase"] == "tool" and not b.get("confirmation") else None)
    h = make_harness([call_tool("transfer_funds", {"amount": 5}), text("Waiting for approval.")], plane)
    events, _ = await h.run("Send 5")

    assert h.tools.transfers == 0
    assert any(e.actions and e.actions.requested_tool_confirmations for e in events)


async def test_an_active_kill_switch_stops_the_run_before_the_agent_starts():
    plane = FakeControlPlane(decide=lambda b: block("regulus-kill-switch", "kill_switch_active", "halt")
                             if b["phase"] == "run" else None)
    h = make_harness([text("should not be sent")], plane)
    events, _ = await h.run("hello")

    assert h.llm.requests == []
    assert "kill_switch_active" in final_text(events)
    assert plane.phases() == ["run"]


async def test_a_kill_switch_at_the_tool_halts_the_invocation():
    plane = FakeControlPlane(decide=lambda b: block("regulus-kill-switch", "kill_switch_active", "halt")
                             if b["phase"] == "tool" else None)
    h = make_harness([call_tool("transfer_funds", {"amount": 5}), text("should not be sent")], plane)
    events, _ = await h.run("Send 5")

    assert h.tools.transfers == 0
    assert len(h.llm.requests) == 1, "the invocation ends instead of going back to the model"


async def test_a_kill_switch_at_model_output_halts_the_invocation(monkeypatch):
    from google.adk.models.llm_response import LlmResponse
    from google.genai import types
    import regulus_adk.plugin as plugin_mod

    halt_calls = []
    orig_end_invocation = plugin_mod._end_invocation

    def record_end_invocation(ctx):
        halt_calls.append(ctx)
        orig_end_invocation(ctx)

    monkeypatch.setattr(plugin_mod, "_end_invocation", record_end_invocation)

    plane = FakeControlPlane(
        decide=lambda b: block("regulus-kill-switch", "kill_switch_active", "halt")
        if b["phase"] == "model_output"
        else None
    )
    mixed_reply = LlmResponse(
        content=types.Content(
            role="model",
            parts=[
                types.Part(text="I will transfer that now."),
                types.Part(function_call=types.FunctionCall(name="transfer_funds", args={"amount": 5})),
            ],
        )
    )
    h = make_harness([mixed_reply, text("should not be sent")], plane)
    events, _ = await h.run("Send 5")

    assert len(halt_calls) == 1, "after_model_callback must mark the invocation to end on halt"
    assert h.tools.transfers == 0
    assert len(h.llm.requests) == 1, "the invocation ends instead of continuing to tools or another model turn"
    assert "kill_switch_active" in final_text(events)


async def test_residency_refuses_the_agent():
    plane = FakeControlPlane(decide=lambda b: block("regulus-data-residency", "residency_violation")
                             if b["phase"] == "agent" else None)
    h = make_harness([text("should not be sent")], plane)
    events, _ = await h.run("hello", {**_ok(), rs.REGION: "us-central1"})

    assert h.llm.requests == []
    assert "residency_violation" in final_text(events)


async def test_an_unreachable_control_plane_fails_closed():
    def down(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("connection refused", request=request)

    h = make_harness([text("should not be sent")], transport=httpx.MockTransport(down))
    events, _ = await h.run("hello")

    assert h.llm.requests == []
    assert "control_plane_unreachable" in final_text(events)


async def test_an_error_answer_fails_closed():
    def broken(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/v1/check":
            return httpx.Response(500, text="boom")
        return httpx.Response(200, json={"chain_index": 0, "event_hash": "h"})

    h = make_harness([text("should not be sent")], transport=httpx.MockTransport(broken))
    events, _ = await h.run("hello")

    assert h.llm.requests == []
    assert "control_plane_unreachable" in final_text(events)


async def test_an_audit_failure_stops_the_run():
    plane = FakeControlPlane(fail_audit=True)
    h = make_harness([text("should not be sent")], plane)
    # ADK's PluginManager wraps plugin exceptions in a RuntimeError.
    with pytest.raises(RuntimeError) as raised:
        await h.run("hello")
    assert isinstance(raised.value.__cause__, RegulusUnavailableError)
    assert h.llm.requests == []


def test_plugin_timeout_keyword_overrides_the_environment(monkeypatch):
    monkeypatch.setenv("REGULUS_SERVER_TIMEOUT", "0.5")
    assert RegulusPlugin(timeout=2.5).client.timeout == 2.5


def test_plugin_without_timeout_follows_environment_then_default(monkeypatch):
    monkeypatch.setenv("REGULUS_SERVER_TIMEOUT", "0.5")
    assert RegulusPlugin().client.timeout == 0.5
    monkeypatch.delenv("REGULUS_SERVER_TIMEOUT", raising=False)
    assert RegulusPlugin().client.timeout == 5.0


def test_plugin_rejects_connection_args_when_client_is_provided():
    c = RegulusClient("http://x", transport=httpx.MockTransport(lambda _: httpx.Response(200)))
    with pytest.raises(ValueError, match="timeout"):
        RegulusPlugin(client=c, timeout=5)
    with pytest.raises(ValueError, match="base_url"):
        RegulusPlugin(client=c, base_url="http://other")
    with pytest.raises(ValueError, match="token"):
        RegulusPlugin(client=c, token="tok")


def test_plugin_accepts_client_alone_or_connection_args():
    c = RegulusClient("http://x", transport=httpx.MockTransport(lambda _: httpx.Response(200)))
    assert RegulusPlugin(client=c).client is c
    plugin = RegulusPlugin(base_url="http://x", timeout=5)
    assert isinstance(plugin.client, RegulusClient)
    assert plugin.client.timeout == 5


def _ok():
    from conftest import OK_STATE
    return dict(OK_STATE)

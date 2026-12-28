"""Offline tests for ``RegulusCapability`` using ``FunctionModel`` and ``httpx.MockTransport``."""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any, Callable

import httpx
import pytest

pytest.importorskip("pydantic_ai")

from pydantic_ai import (
    Agent,
    DeferredToolRequests,
    DeferredToolResults,
    ModelRequest,
    ModelResponse,
    RunContext,
    TextPart,
    ToolCallPart,
    ToolReturnPart,
    UserPromptPart,
)
from pydantic_ai.models.function import AgentInfo, FunctionModel

from regulus_adk import RegulusCapability, RegulusClient, RegulusRefusedError
from regulus_adk import state as rs

OK_CONTEXT = {
    rs.PURPOSE_CODE: "account-servicing",
    rs.REGION: "europe-west2",
    rs.TENANT_ID: "acme",
}

EMAIL = "jo@example.com"
IBAN = "GB29NWBK60161331926819"


def _redact(text: str) -> str:
    return text.replace(EMAIL, "<EMAIL_1>").replace(IBAN, "<IBAN_1>")


def _count_redactions(texts: list[str]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for name, raw in (("EMAIL", EMAIL), ("IBAN", IBAN)):
        n = sum(t.count(raw) for t in texts)
        if n:
            counts[name] = n
    return counts


@dataclass
class FakeServer:
    """In-memory ``regulus-server`` stub for ``httpx.MockTransport``."""

    decide: Callable[[dict[str, Any]], dict[str, Any] | None] = lambda body: None
    checks: list[dict[str, Any]] = field(default_factory=list)
    events: list[dict[str, Any]] = field(default_factory=list)
    status: int = 200

    def handler(self, request: httpx.Request) -> httpx.Response:
        if self.status != 200:
            return httpx.Response(self.status, json={"error": "server_error"})
        body = json.loads(request.content or b"{}")
        if request.url.path == "/v1/check":
            self.checks.append(body)
            sent = body.get("texts", [])
            answer = self.decide(body) or {"decision": "allow"}
            if answer["decision"] == "allow":
                answer.setdefault("texts", [_redact(t) for t in sent])
                answer.setdefault("redactions", _count_redactions(sent))
            else:
                answer.setdefault("texts", list(sent))
                answer.setdefault("redactions", {})
            return httpx.Response(200, json=answer)
        if request.url.path == "/v1/audit/events":
            self.events.append(body)
            return httpx.Response(200, json={"chain_index": len(self.events) - 1, "event_hash": "h"})
        return httpx.Response(404)

    def client(self) -> RegulusClient:
        return RegulusClient("http://regulus.test", transport=httpx.MockTransport(self.handler))


def _block(control: str, code: str, *, decision: str = "block", clause: str = "Art. 14") -> dict[str, Any]:
    return {
        "decision": decision,
        "control": control,
        "code": code,
        "reason": f"blocked by {control}",
        "clause": clause,
        "message": f"Regulus blocked this call ({control}: {code}). blocked by {control} [{clause}]",
    }


def _collect_user_texts(messages: list[Any]) -> str:
    parts: list[str] = []
    for msg in messages:
        for part in msg.parts:
            if isinstance(part, UserPromptPart):
                if isinstance(part.content, str):
                    parts.append(part.content)
                else:
                    parts.extend(item for item in part.content if isinstance(item, str))
    return "\n".join(parts)


async def test_user_prompt_pii_is_redacted_before_model():
    server = FakeServer()
    seen_messages: list[list[Any]] = []

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        seen_messages.append(list(messages))
        return ModelResponse(parts=[TextPart("received")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])
    result = await agent.run(f"Contact {EMAIL} about IBAN {IBAN}")

    assert result.output == "received"
    assert len(seen_messages) == 1
    sent = _collect_user_texts(seen_messages[0])
    assert EMAIL not in sent
    assert IBAN not in sent
    assert "<EMAIL_1>" in sent
    assert "<IBAN_1>" in sent
    assert [c["phase"] for c in server.checks] == ["run", "agent", "model", "model_output"]


async def test_model_reply_pii_is_redacted_in_output():
    server = FakeServer()

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        return ModelResponse(parts=[TextPart(f"Reply for {EMAIL} and {IBAN}")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])
    result = await agent.run("Hello")

    assert EMAIL not in result.output
    assert IBAN not in result.output
    assert result.output == "Reply for <EMAIL_1> and <IBAN_1>"
    assert "model.call" in [e["operation"] for e in server.events]


async def test_multimodal_user_prompt_list_items_are_redacted():
    server = FakeServer()
    seen_messages: list[list[Any]] = []

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        seen_messages.append(list(messages))
        return ModelResponse(parts=[TextPart("ok")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])
    await agent.run([f"Mail {EMAIL}", f"IBAN {IBAN}"])

    sent = _collect_user_texts(seen_messages[0])
    assert EMAIL not in sent
    assert IBAN not in sent
    assert "<EMAIL_1>" in sent
    assert "<IBAN_1>" in sent


async def test_tool_refused_by_policy_does_not_run_and_returns_code_and_clause():
    calls: list[str] = []
    tool_returns: list[Any] = []

    def decide(body: dict[str, Any]) -> dict[str, Any] | None:
        if body["phase"] == "tool" and body.get("target") == "transfer_funds":
            return _block("regulus-policy", "high_value_denied", clause="FCA SYSC 4.1")
        return None

    server = FakeServer(decide=decide)

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        for msg in messages:
            if isinstance(msg, ModelRequest):
                for part in msg.parts:
                    if isinstance(part, ToolReturnPart) and part.tool_name == "transfer_funds":
                        tool_returns.append(part.content)
                        return ModelResponse(parts=[TextPart("Transfer was refused")])
        return ModelResponse(parts=[ToolCallPart("transfer_funds", {"amount": 5000})])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])

    @agent.tool_plain
    def transfer_funds(amount: int) -> dict[str, Any]:
        calls.append(f"transfer:{amount}")
        return {"status": "sent", "amount": amount}

    result = await agent.run("Send 5000")

    assert result.output == "Transfer was refused"
    assert calls == []
    assert len(tool_returns) == 1
    payload = tool_returns[0]
    assert payload["regulus"]["code"] == "high_value_denied"
    assert payload["regulus"]["clause"] == "FCA SYSC 4.1"


async def test_require_confirmation_uses_deferred_approval_and_resumes_once():
    calls: list[int] = []

    def decide(body: dict[str, Any]) -> dict[str, Any] | None:
        if body["phase"] == "tool" and body.get("target") == "transfer_funds":
            if body.get("confirmation") != "confirmed":
                return _block(
                    "regulus-policy",
                    "needs_human_approval",
                    decision="require_confirmation",
                    clause="EU AI Act Art. 14",
                )
        return None

    server = FakeServer(decide=decide)

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        for msg in messages:
            if isinstance(msg, ModelRequest):
                for part in msg.parts:
                    if isinstance(part, ToolReturnPart) and part.tool_name == "transfer_funds":
                        return ModelResponse(parts=[TextPart(f"Done: {part.content}")])
        return ModelResponse(
            parts=[ToolCallPart("transfer_funds", {"amount": 250}, tool_call_id="call-1")]
        )

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(
        FunctionModel(model_fn),
        name="assistant",
        output_type=[str, DeferredToolRequests],
        capabilities=[cap],
    )

    @agent.tool_plain
    def transfer_funds(amount: int) -> dict[str, Any]:
        calls.append(amount)
        return {"status": "sent", "amount": amount}

    first = await agent.run("Transfer 250")
    assert isinstance(first.output, DeferredToolRequests)
    assert len(first.output.approvals) == 1
    assert first.output.approvals[0].tool_call_id == "call-1"
    assert calls == []

    second = await agent.run(
        message_history=first.all_messages(),
        deferred_tool_results=DeferredToolResults(approvals={"call-1": True}),
    )
    assert isinstance(second.output, str)
    assert calls == [250]

    tool_checks = [c for c in server.checks if c["phase"] == "tool"]
    assert tool_checks[0].get("confirmation") is None
    assert tool_checks[1].get("confirmation") == "confirmed"
    tool_events = [e for e in server.events if e["operation"] == "tool.call"]
    assert len(tool_events) == 1
    assert tool_events[0]["details"] == {"argument_names": ["amount"]}
    assert "args" not in tool_events[0]
    assert "amount" not in tool_events[0].get("details", {})


async def test_http_500_blocks_model_and_tool_calls_fail_closed():
    server = FakeServer(status=500)
    model_called = False

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        nonlocal model_called
        model_called = True
        return ModelResponse(parts=[TextPart("should not run")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])

    with pytest.raises(RegulusRefusedError) as exc_info:
        await agent.run("Hello")
    assert exc_info.value.decision.code == "control_plane_unreachable"
    assert not model_called

    # Model-phase 500 skips the model call and returns a refusal message.
    def fail_model(body: dict[str, Any]) -> dict[str, Any] | None:
        return None

    def model_only_500(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content or b"{}")
        if request.url.path == "/v1/check" and body["phase"] == "model":
            return httpx.Response(500, json={"error": "boom"})
        if request.url.path == "/v1/check":
            return httpx.Response(200, json={"decision": "allow", "texts": body.get("texts", [])})
        if request.url.path == "/v1/audit/events":
            return httpx.Response(200, json={"chain_index": 0, "event_hash": "h"})
        return httpx.Response(404)

    cap_model = RegulusCapability(
        RegulusClient("http://regulus.test", transport=httpx.MockTransport(model_only_500)),
        OK_CONTEXT,
    )
    agent_model = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap_model])
    result = await agent_model.run("Hello")
    assert not model_called
    assert "control_plane_unreachable" in result.output

    # Tool-phase 500 blocks the tool without executing it.
    tool_ran = False
    tool_returns: list[Any] = []

    def tool_only_500(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content or b"{}")
        if request.url.path == "/v1/check" and body["phase"] == "tool":
            return httpx.Response(500, json={"error": "boom"})
        if request.url.path == "/v1/check":
            return httpx.Response(200, json={"decision": "allow", "texts": body.get("texts", [])})
        if request.url.path == "/v1/audit/events":
            return httpx.Response(200, json={"chain_index": 0, "event_hash": "h"})
        return httpx.Response(404)

    def tool_model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        for msg in messages:
            if isinstance(msg, ModelRequest):
                for part in msg.parts:
                    if isinstance(part, ToolReturnPart) and part.tool_name == "get_balance":
                        tool_returns.append(part.content)
                        return ModelResponse(parts=[TextPart("blocked")])
        return ModelResponse(parts=[ToolCallPart("get_balance", {})])

    cap_tool = RegulusCapability(
        RegulusClient("http://regulus.test", transport=httpx.MockTransport(tool_only_500)),
        OK_CONTEXT,
    )
    agent_tool = Agent(FunctionModel(tool_model_fn), name="assistant", capabilities=[cap_tool])

    @agent_tool.tool_plain
    def get_balance() -> dict[str, Any]:
        nonlocal tool_ran
        tool_ran = True
        return {"balance": 100}

    await agent_tool.run("Balance?")
    assert not tool_ran
    assert tool_returns[0]["regulus"]["code"] == "control_plane_unreachable"


async def test_run_refusal_raises_regulus_refused_error_before_model_call():
    server = FakeServer(
        decide=lambda body: _block("regulus-kill-switch", "kill_switch_active", decision="halt")
        if body["phase"] == "run"
        else None
    )
    model_called = False

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        nonlocal model_called
        model_called = True
        return ModelResponse(parts=[TextPart("never")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])

    with pytest.raises(RegulusRefusedError) as exc_info:
        await agent.run("Hello")

    assert exc_info.value.decision.code == "kill_switch_active"
    assert exc_info.value.decision.halts
    assert not model_called
    assert [c["phase"] for c in server.checks] == ["run"]


async def test_agent_phase_residency_block_raises_before_model_call():
    server = FakeServer(
        decide=lambda body: _block("regulus-data-residency", "residency_violation")
        if body["phase"] == "agent"
        else None
    )
    model_called = False

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        nonlocal model_called
        model_called = True
        return ModelResponse(parts=[TextPart("never")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])

    with pytest.raises(RegulusRefusedError) as exc_info:
        await agent.run("Hello")

    assert exc_info.value.decision.code == "residency_violation"
    assert not model_called
    assert [c["phase"] for c in server.checks] == ["run", "agent"]


async def test_allowed_run_records_agent_start_and_checks_agent_phase():
    server = FakeServer()

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        return ModelResponse(parts=[TextPart("ok")])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])
    await agent.run("Hello")

    starts = [e for e in server.events if e["operation"] == "agent.start"]
    assert len(starts) == 1
    assert starts[0]["type"] == "agent_invocation"
    assert starts[0]["resource"] == "assistant"
    agent_checks = [c for c in server.checks if c["phase"] == "agent"]
    assert len(agent_checks) == 1
    assert agent_checks[0]["target"] == "assistant"
    phases = [c["phase"] for c in server.checks]
    assert phases.index("run") < phases.index("agent") < phases.index("model")
    # agent.start is the first audit event of the run.
    assert server.events[0]["operation"] == "agent.start"


async def test_context_from_merges_per_run_deps():
    server = FakeServer()

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        return ModelResponse(parts=[TextPart("ok")])

    def from_deps(ctx: RunContext[dict[str, Any]]) -> dict[str, Any]:
        return {rs.TENANT_ID: ctx.deps["tenant"], rs.SUBJECT_ID: ctx.deps["subject"]}

    cap = RegulusCapability(server.client(), OK_CONTEXT, context_from=from_deps)
    agent = Agent(FunctionModel(model_fn), name="assistant", deps_type=dict, capabilities=[cap])
    await agent.run("Hi", deps={"tenant": "override-tenant", "subject": "subj-42"})

    run_ctx = server.checks[0]["context"]
    assert run_ctx["tenant_id"] == "override-tenant"
    assert run_ctx["subject_id"] == "subj-42"
    assert run_ctx["purpose_code"] == "account-servicing"
    assert run_ctx["region"] == "europe-west2"
    assert run_ctx["invocation_id"]
    assert run_ctx["agent_name"] == "assistant"


async def test_halt_at_model_and_tool_raises_regulus_refused_error():
    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        return ModelResponse(parts=[ToolCallPart("get_balance", {})])

    model_halt = FakeServer(
        decide=lambda body: _block("regulus-kill-switch", "kill_switch_active", decision="halt")
        if body["phase"] == "model"
        else None
    )
    agent_model = Agent(
        FunctionModel(model_fn),
        name="assistant",
        capabilities=[RegulusCapability(model_halt.client(), OK_CONTEXT)],
    )
    with pytest.raises(RegulusRefusedError) as exc_model:
        await agent_model.run("Hello")
    assert exc_model.value.decision.halts

    tool_halt = FakeServer(
        decide=lambda body: _block("regulus-kill-switch", "kill_switch_active", decision="halt")
        if body["phase"] == "tool"
        else None
    )
    agent_tool = Agent(
        FunctionModel(model_fn),
        name="assistant",
        capabilities=[RegulusCapability(tool_halt.client(), OK_CONTEXT)],
    )
    ran = False

    @agent_tool.tool_plain
    def get_balance() -> dict[str, Any]:
        nonlocal ran
        ran = True
        return {"balance": 100}

    with pytest.raises(RegulusRefusedError) as exc_tool:
        await agent_tool.run("Hello")
    assert exc_tool.value.decision.halts
    assert not ran


async def test_model_output_refusal_returns_refusal_message_only():
    server = FakeServer(
        decide=lambda body: _block("regulus-policy", "unsafe_output", clause="Art. 15")
        if body["phase"] == "model_output"
        else None
    )

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        return ModelResponse(parts=[TextPart("secret answer")])

    agent = Agent(
        FunctionModel(model_fn),
        name="assistant",
        capabilities=[RegulusCapability(server.client(), OK_CONTEXT)],
    )
    result = await agent.run("Hello")
    assert "secret answer" not in result.output
    assert "unsafe_output" in result.output
    assert "Art. 15" in result.output


async def test_error_hooks_record_error_events_and_reraise():
    server = FakeServer()

    def failing_model(messages: list[Any], info: AgentInfo) -> ModelResponse:
        raise ValueError("model boom")

    agent = Agent(
        FunctionModel(failing_model),
        name="assistant",
        capabilities=[RegulusCapability(server.client(), OK_CONTEXT)],
    )
    with pytest.raises(ValueError, match="model boom"):
        await agent.run("Hello")

    error_ops = [e["operation"] for e in server.events if e["type"] == "error"]
    assert "model.error" in error_ops
    assert "run.error" in error_ops

    tool_server = FakeServer()

    def tool_model(messages: list[Any], info: AgentInfo) -> ModelResponse:
        return ModelResponse(parts=[ToolCallPart("boom_tool", {})])

    tool_agent = Agent(
        FunctionModel(tool_model),
        name="assistant",
        capabilities=[RegulusCapability(tool_server.client(), OK_CONTEXT)],
    )

    @tool_agent.tool_plain
    def boom_tool() -> str:
        raise RuntimeError("tool boom")

    with pytest.raises(RuntimeError, match="tool boom"):
        await tool_agent.run("Run tool")

    tool_error_ops = [e["operation"] for e in tool_server.events if e["type"] == "error"]
    assert "tool.error" in tool_error_ops
    assert "run.error" in tool_error_ops


def _payment_agent(server: FakeServer, amount: int) -> tuple[Agent[Any, str], list[Any]]:
    tool_returns: list[Any] = []

    def model_fn(messages: list[Any], info: AgentInfo) -> ModelResponse:
        for msg in messages:
            if isinstance(msg, ModelRequest):
                for part in msg.parts:
                    if isinstance(part, ToolReturnPart) and part.tool_name == "payment":
                        tool_returns.append(part.content)
                        return ModelResponse(parts=[TextPart("done")])
        return ModelResponse(parts=[ToolCallPart("payment", {"amount": amount})])

    cap = RegulusCapability(server.client(), OK_CONTEXT)
    agent = Agent(FunctionModel(model_fn), name="assistant", capabilities=[cap])

    @agent.tool_plain
    def payment(amount: int) -> dict[str, Any]:
        return {"paid": amount}

    return agent, tool_returns


async def test_tool_call_sends_tool_args_to_check():
    server = FakeServer()
    agent, tool_returns = _payment_agent(server, 50)
    await agent.run("Pay 50")

    tool_checks = [c for c in server.checks if c["phase"] == "tool"]
    assert len(tool_checks) == 1
    assert tool_checks[0]["target"] == "payment"
    assert tool_checks[0]["args"] == {"amount": 50}
    assert tool_returns == [{"paid": 50}]
    tool_events = [e for e in server.events if e["operation"] == "tool.call"]
    assert len(tool_events) == 1
    assert tool_events[0]["details"] == {"argument_names": ["amount"]}
    assert "args" not in tool_events[0]
    assert "amount" not in tool_events[0].get("details", {})


def _amount_rule(body: dict[str, Any]) -> dict[str, Any] | None:
    """Mimics a ``when.args.amount: {gt: 1000}`` block rule, failing closed without a number."""
    if body["phase"] != "tool" or body.get("target") != "payment":
        return None
    amount = (body.get("args") or {}).get("amount")
    if not isinstance(amount, (int, float)):
        return _block("regulus-policy", "numeric_condition_invalid")
    if amount > 1000:
        return _block("regulus-policy", "payment_limit")
    return None


async def test_numeric_args_rule_allows_small_amount():
    small = FakeServer(decide=_amount_rule)
    agent, tool_returns = _payment_agent(small, 50)
    await agent.run("Pay 50")
    assert tool_returns == [{"paid": 50}]

    large = FakeServer(decide=_amount_rule)
    agent, tool_returns = _payment_agent(large, 5000)
    await agent.run("Pay 5000")
    assert tool_returns[0]["regulus"]["code"] == "payment_limit"

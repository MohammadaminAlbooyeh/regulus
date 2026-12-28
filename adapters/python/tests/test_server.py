"""Against a real ``regulus-server``. Skipped unless ``REGULUS_SERVER_URL`` is set.

Start the server with the profiles ``eu-ai-act,uk-gdpr,fca-sysc`` and a token, as in the README.
"""

from __future__ import annotations

import os

import pytest

from regulus_adk import RegulusClient
from regulus_adk import state as rs

from conftest import OK_STATE, call_tool, final_text, make_harness, text

pytestmark = [
    pytest.mark.server,
    pytest.mark.skipif(not os.environ.get("REGULUS_SERVER_URL"), reason="REGULUS_SERVER_URL is not set"),
]

CTX = {"app_name": "bank", "agent_name": "assistant", "tenant_id": "acme-it", "user_id": "u1",
       "session_id": "s1", "invocation_id": "inv-1", "purpose_code": "account-servicing",
       "region": "europe-west2"}


@pytest.fixture
async def client():
    c = RegulusClient()
    yield c
    await c.aclose()


async def test_health_lists_the_java_controls_in_order(client):
    health = await client.health()
    assert health["controls"][:7] == [
        "regulus-audit", "regulus-kill-switch", "regulus-identity-expiry", "regulus-data-residency",
        "regulus-policy", "regulus-model-risk", "regulus-privacy"]


async def test_the_java_redactor_and_policy_decide(client):
    d = await client.check("model", CTX, target="gemini-2.5-flash", texts=["NINO AB123456C, jo@example.com"])
    assert d.allowed and d.texts == ["NINO <NINO_1>, <EMAIL_1>"]
    assert d.audit["event_hash"]

    no_purpose = {k: v for k, v in CTX.items() if k != "purpose_code"}
    d = await client.check("model", no_purpose, target="gemini-2.5-flash", texts=["hi"])
    assert (d.decision, d.control, d.code) == ("block", "regulus-policy", "missing_purpose")

    d = await client.check("model", CTX, target="gemini-2.5-pro", texts=["hi"])
    assert (d.decision, d.control) == ("block", "regulus-model-risk"), "REGULATED is above the STANDARD ceiling"

    d = await client.check("tool", {**CTX, "identity_expires_at": rs.EPOCH}, target="get_balance")
    assert d.control == "regulus-identity-expiry" and not d.allowed


async def test_the_kill_switch_halts_and_needs_two_operators(client):
    scope = "tenant:acme-it"
    await client.activate_kill_switch(scope, "alice", "test")
    try:
        d = await client.check("run", CTX)
        assert (d.decision, d.code) == ("halt", "kill_switch_active")
    finally:
        await client.request_kill_switch_deactivation(scope, "alice")
        await client.confirm_kill_switch_deactivation(scope, "bob")
    assert (await client.check("run", CTX)).allowed


async def test_an_agent_run_end_to_end(client):
    h = make_harness([call_tool("get_balance", {}), text("Noted AB123456C")], client=client)
    events, _ = await h.run("My NINO is AB123456C, balance please", dict(OK_STATE))

    assert h.tools.balances == 1
    assert "AB123456C" not in h.llm.everything_sent()
    assert "<NINO_1>" in h.llm.everything_sent()
    assert final_text(events).endswith("Noted <NINO_1>")


async def test_pydantic_ai_agent_run_end_to_end(client):
    pytest.importorskip("pydantic_ai")
    from pydantic_ai import Agent
    from pydantic_ai.models.test import TestModel

    from regulus_adk import RegulusCapability

    calls: list[str] = []
    cap = RegulusCapability(client, dict(OK_STATE))
    agent = Agent(
        TestModel(call_tools=["lookup_account"], model_name="gemini-2.5-flash"),
        name="assistant",
        capabilities=[cap],
    )

    @agent.tool_plain
    def lookup_account(account_id: str = "acct-1") -> dict[str, str]:
        calls.append(account_id)
        return {"account_id": account_id, "status": "active"}

    result = await agent.run("Check account for AB123456C")
    assert result.output is not None
    assert calls == ["acct-1"]

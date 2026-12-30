"""An ADK Python agent governed by Regulus, offline: a stub model, no API keys.

Start the control plane first (from the repository root):

    ./gradlew :platform:server:regulus-server:shadowJar
    REGULUS_SERVER_TOKEN=dev-token java -jar platform/server/regulus-server/build/libs/regulus-server-*.jar \\
        serve --profiles eu-ai-act,uk-gdpr,fca-sysc --deployment-region europe-west2 \\
        --audit-file build/regulus-python-audit.jsonl

Then, with this package installed (``pip install -e 'adapters/python[adk]'``):

    REGULUS_SERVER_TOKEN=dev-token python adapters/python/examples/quickstart.py

It runs five turns and exits non-zero if any control did not behave as expected.
"""

from __future__ import annotations

import asyncio
import sys
from typing import AsyncGenerator

from google.adk.agents import LlmAgent
from google.adk.apps import App
from google.adk.models.base_llm import BaseLlm
from google.adk.models.llm_request import LlmRequest
from google.adk.models.llm_response import LlmResponse
from google.adk.runners import InMemoryRunner
from google.genai import types

from regulus_adk import RegulusClient, RegulusPlugin
from regulus_adk import state as rs

APP, USER, TENANT = "bank", "customer-1", "acme"


class StubModel(BaseLlm):
    """Stands in for Gemini. Asks for the balance tool when the user mentions a balance."""

    last_user_text: str = ""

    async def generate_content_async(
        self, llm_request: LlmRequest, stream: bool = False
    ) -> AsyncGenerator[LlmResponse, None]:
        last = llm_request.contents[-1]
        for part in last.parts or []:
            if part.function_response is not None:
                balance = (part.function_response.response or {}).get("balance")
                yield _say(f"Your balance is {balance}.")
                return
        user_text = " ".join(p.text for p in last.parts or [] if p.text)
        self.last_user_text = user_text
        if "balance" in user_text.lower():
            yield LlmResponse(content=types.Content(role="model", parts=[
                types.Part(function_call=types.FunctionCall(name="get_balance", args={}))]))
        else:
            yield _say(f"You said: {user_text}")


def _say(text: str) -> LlmResponse:
    return LlmResponse(content=types.Content(role="model", parts=[types.Part(text=text)]))


def get_balance() -> dict:
    """Returns the customer's account balance."""
    return {"balance": "1200 GBP"}


GOOD_STATE = {rs.PURPOSE_CODE: "account-servicing", rs.REGION: "europe-west2", rs.TENANT_ID: TENANT}


async def turn(runner: InMemoryRunner, title: str, message: str, state: dict) -> str:
    session = await runner.session_service.create_session(app_name=APP, user_id=USER, state=state)
    reply = []
    async for event in runner.run_async(
        user_id=USER, session_id=session.id,
        new_message=types.Content(role="user", parts=[types.Part(text=message)]),
    ):
        if event.content and event.author != "user":
            reply += [p.text for p in event.content.parts or [] if p.text]
    text = " ".join(reply)
    print(f"\n== {title}\nuser:  {message}\nagent: {text}")
    return text


async def main() -> int:
    client = RegulusClient()
    try:
        health = await client.health()
    except Exception as e:  # noqa: BLE001 - any failure here means the server is not running
        print(f"Cannot reach the Regulus control plane at {client.base_url} ({e}). Start it first; see the top of this file.")
        return 2
    print(f"Regulus control plane {health['version']} at {client.base_url}, profile {health['profile']}")
    print("Controls, in order: " + ", ".join(health["controls"]))

    model = StubModel(model="gemini-2.5-flash")
    agent = LlmAgent(name="assistant", model=model, instruction="You are a bank assistant.", tools=[get_balance])
    runner = InMemoryRunner(app=App(name=APP, root_agent=agent, plugins=[RegulusPlugin(client)]))
    failures = []

    def expect(ok: bool, what: str) -> None:
        print(("  ok:   " if ok else "  FAIL: ") + what)
        if not ok:
            failures.append(what)

    reply = await turn(runner, "1. PII is redacted before the model sees it",
                       "My NINO is AB123456C and my email is jo@example.com. What is my balance?", GOOD_STATE)
    print(f"model saw: {model.last_user_text}")
    expect("AB123456C" not in model.last_user_text and "<NINO_1>" in model.last_user_text, "NINO redacted")
    expect("<EMAIL_1>" in model.last_user_text, "email redacted")
    expect("1200 GBP" in reply, "the balance tool ran")

    reply = await turn(runner, "2. No purpose code: blocked under UK GDPR", "What is my balance?",
                       {k: v for k, v in GOOD_STATE.items() if k != rs.PURPOSE_CODE})
    expect("missing_purpose" in reply, "missing_purpose refusal")

    reply = await turn(runner, "3. Processing outside the residency allowlist", "Hello",
                       {**GOOD_STATE, rs.REGION: "us-central1"})
    expect("residency_violation" in reply, "residency_violation refusal")

    scope = f"tenant:{TENANT}"
    try:
        await client.activate_kill_switch(scope, "ops-alice", "suspected prompt injection")
    except Exception as e:  # noqa: BLE001
        print(f"\nCould not activate the kill switch ({e}). Start the server with REGULUS_SERVER_TOKEN set "
              "and export the same token here.")
        return 2
    reply = await turn(runner, f"4. Kill switch on {scope}", "What is my balance?", GOOD_STATE)
    expect("kill_switch_active" in reply, "kill switch stops the run")
    pending = await client.request_kill_switch_deactivation(scope, "ops-alice", "resolved")
    expect(pending["active"] and pending["pending_confirmation"], "lifting it needs a second operator")
    lifted = await client.confirm_kill_switch_deactivation(scope, "ops-bob")
    expect(not lifted["active"], "a second operator lifted it")

    reply = await turn(runner, "5. Back to normal", "Hello", GOOD_STATE)
    expect(reply == "You said: Hello", "normal reply")

    await runner.close()
    print("\nEvery decision above is on the server's hash-chained audit trail; "
          "check it with: regulus audit verify <audit file>")
    if failures:
        print(f"\n{len(failures)} check(s) failed")
        return 1
    print("\nAll checks passed.")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))

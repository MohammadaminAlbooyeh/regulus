# regulus-adk: Regulus for ADK Python

`regulus-adk` puts the Regulus controls into a [Google ADK for Python](https://github.com/google/adk-python)
agent (`google-adk` 2.x, Python 3.11 or later). It is one `BasePlugin`, `RegulusPlugin`, that
calls the Regulus control plane from the ADK callbacks.

The decisions are not re-implemented in Python. They come from `regulus-server`, which runs the
same Java plugins a Java `Runner` uses. Python agents therefore get the same policy and redaction
decisions, the same kill switch and the same hash-chained audit trail as Java agents. See
[ADR-013](../../docs/decisions/ADR-013-multi-language-adk-via-local-control-plane.md) for why.

> Status: alpha, not yet on PyPI. Install it from this repository.

## What it does

| ADK callback | Regulus controls (run by the server, in this order) |
|---|---|
| `before_run_callback` | kill switch. A refusal ends the run. |
| `before_agent_callback` | records `agent.start`, then kill switch and data residency |
| `before_model_callback` | kill switch, identity expiry, policy, model risk, then PII redaction of every text part of the request and of every string in the tool results going back to the model (function-call arguments are left alone) |
| `after_model_callback` | records `model.call`, then redacts PII in the reply |
| `before_tool_callback` | kill switch, identity expiry and policy (receives tool arguments sent to `/v1/check`, never written to the audit trail). A required confirmation uses ADK tool confirmation; the tool runs once a human confirms. |
| `after_tool_callback` | records `tool.call` with argument names only |
| `on_model_error_callback`, `on_tool_error_callback`, `on_run_error_callback` | record `model.error`, `tool.error` and `run.error` |

A refused model call becomes a model reply that says which control refused it and why, citing the
clause. A refused tool call becomes a tool result of the form
`{"error": "...", "regulus": {"decision", "control", "code", "reason", "clause"}}`, the same
shape as the Java plugins. A `halt` (the kill switch) also ends the invocation.

**It fails closed.** If the server cannot be reached, answers with an error, or sends something it
cannot read, every check is a block with code `control_plane_unreachable`. If an audit event
cannot be written, the plugin raises `RegulusUnavailableError` and the run stops.

## Quickstart (offline, no API keys)

From the repository root:

```bash
# 1. Build and start the control plane (Java 21).
./gradlew :platform:server:regulus-server:shadowJar
export REGULUS_SERVER_TOKEN=dev-token
java -jar platform/server/regulus-server/build/libs/regulus-server-*.jar serve \
    --profiles eu-ai-act,uk-gdpr,fca-sysc --deployment-region europe-west2 \
    --audit-file build/regulus-python-audit.jsonl &

# 2. Install the adapter and run the example agent (stub model, no keys).
python -m venv .venv && . .venv/bin/activate
pip install -e 'adapters/python[adk]'
python adapters/python/examples/quickstart.py

# 3. Check the audit chain the server wrote.
./gradlew :platform:cli:regulus-cli:shadowJar
java -jar platform/cli/regulus-cli/build/libs/regulus-cli-*.jar audit verify build/regulus-python-audit.jsonl
```

The example runs five turns: PII is redacted before the model sees it, a missing purpose code
is blocked under UK GDPR, a region outside the allowlist is refused, an active kill switch stops
the run (and lifting it needs a second operator), and a normal turn goes through. It exits
non-zero if any control does not behave as expected.

If port 8787 is taken, pass `--port` to the server and set `REGULUS_SERVER_URL` to match.

## Use it in your agent

```python
from google.adk.apps import App
from google.adk.runners import InMemoryRunner
from regulus_adk import RegulusPlugin, state

app = App(name="bank", root_agent=agent, plugins=[RegulusPlugin()])  # register it first
runner = InMemoryRunner(app=app)

session = await runner.session_service.create_session(
    app_name="bank", user_id="u1",
    state={
        state.PURPOSE_CODE: "account-servicing",
        state.REGION: "europe-west2",
        state.TENANT_ID: "acme",
        state.IDENTITY_EXPIRES_AT: "2026-12-31T23:59:59Z",
        state.ATTRIBUTE_PREFIX + "vulnerable_customer": "false",
    },
)
```

`RegulusPlugin()` reads `REGULUS_SERVER_URL` (default `http://127.0.0.1:8787`) and
`REGULUS_SERVER_TOKEN`. Pass `RegulusPlugin(RegulusClient(url, token=...))` to set them in code.
`REGULUS_SERVER_TIMEOUT` sets the per-request timeout in seconds (default `5.0`); it must be a
positive number, and an invalid value raises `ValueError` rather than silently falling back.
An explicit `RegulusClient(..., timeout=...)` overrides the variable; `RegulusPlugin(timeout=...)`
passes it straight through when the plugin builds its client. `RegulusClient` also works as an
async context manager (`async with RegulusClient() as client:`) and closes its HTTP client on exit.

The session-state keys are the same as the Java `RegulusState` keys:

| Key | Meaning |
|---|---|
| `regulus.purpose_code` | Purpose of processing; required by profiles with purpose binding (UK GDPR) |
| `regulus.subject_id` | The data subject the call is about |
| `regulus.tenant_id` | Tenant; also the kill-switch scope `tenant:<id>` |
| `regulus.region` | Where the call is processed, checked against the residency allowlist |
| `regulus.identity.expires_at` | Token expiry as a timezone-aware `datetime` or an ISO instant with seconds and an offset, e.g. `2030-01-01T05:30:00+05:30` or `2030-01-01T00:00:00Z`. The adapter sends UTC. An unparseable value counts as expired. |
| `regulus.attr.<name>` | Policy attributes, e.g. `regulus.attr.vulnerable_customer` |

## Behind an LLM gateway

If model calls go through a LiteLLM-compatible gateway, `regulus.region` does not say where a call
is processed, and one model name can stand for deployments in several regions. Give the plugin a
resolver and it reads the gateway's `GET /model/info` before each model call:

```python
import os
from regulus_adk import GatewayRegionResolver, RegulusPlugin

gateway = GatewayRegionResolver(
    "https://llm-gateway.internal",
    {"europe-west2", "eu-west-2", "uksouth"},   # the adapter's own allowlist, not the server's
    api_key=os.environ["LLM_GATEWAY_KEY"],
    ttl=60,                                      # seconds a /model/info response is reused
    overrides={"local-llama": "uksouth"},        # only for deployments of unknown region
)
plugin = RegulusPlugin(gateway=gateway)
```

- Every deployment behind the model name must be in an allowed region. `model_regions` narrows the
  set for a model.
- An unreadable gateway, an unlisted model or an unknown region blocks the call, and the reason
  names the deployment.
- Each decision is audited as `residency.gateway` with the model, regions, gateway URL and a
  SHA-256 of the response.
- It is checked as well as `regulus.region`, not instead of it. Without `gateway`, nothing changes.
- For ADK's `LiteLlm`, the `litellm_proxy/` or `openai/` prefix is removed to get the gateway's
  model name.

Not checked: that the agent's model really sends its calls through this gateway; router fallbacks
from one model name to another; and Bedrock cross-region inference profiles (`eu.`, `us.`,
`global.` model ids), which can process outside `aws_region_name`. Region names are matched
anywhere in an `api_base` host.

A gateway's request logs can hold a second copy of prompts and responses. Give them the same
residency and retention treatment as the audit trail, or turn message logging off.

## Use the client without ADK

`RegulusClient` needs only `httpx`; Google ADK and Pydantic AI are optional extras.
An app on another framework (or none) can install just the client and call the same
control plane:

```bash
pip install -e adapters/python              # client only
pip install -e 'adapters/python[adk]'       # client + RegulusPlugin for Google ADK
pip install -e 'adapters/python[pydantic-ai]' # client + RegulusCapability for Pydantic AI
```

## Pydantic AI

`RegulusCapability` brings the same `regulus-server` controls (kill switch, identity expiry,
policy checks, PII redaction, and the hash-chained audit trail) to a
[Pydantic AI](https://github.com/pydantic/pydantic-ai) `Agent` (`pydantic-ai-slim>=2.84,<3`).

```python
from pydantic_ai import Agent, DeferredToolRequests
from regulus_adk import RegulusCapability, RegulusClient, state

client = RegulusClient()
capability = RegulusCapability(
    client,
    {
        state.PURPOSE_CODE: "account-servicing",
        state.REGION: "europe-west2",
        state.TENANT_ID: "acme",
    },
    # Optional per-run context derived from RunContext.deps:
    # context_from=lambda ctx: {state.SUBJECT_ID: ctx.deps.subject_id},
)

agent = Agent(
    "openai:gpt-4o",
    name="assistant",
    output_type=[str, DeferredToolRequests],  # needed if policy can return require_confirmation
    capabilities=[capability],
)
```

| Pydantic AI hook | Regulus controls (run by the server) |
|---|---|
| `before_run` | checks phase `run`, then records `agent.start` and checks phase `agent` (kill switch and data residency) with the agent name as target; on refusal or halt at either phase, raises `RegulusRefusedError` |
| `before_model_request` | checks phase `model` over `UserPromptPart`, `SystemPromptPart`, and `TextPart` texts; replaces with redacted text, raises `SkipModelRequest` on block, or `RegulusRefusedError` on halt |
| `after_model_request` | records `model.call`, then checks phase `model_output` over response `TextPart`s and returns redacted text or a refusal-only response |
| `get_wrapper_toolset` | checks phase `tool` before executing each tool, sending the tool arguments to `/v1/check` as `args` (they are never audited); maps `require_confirmation` to `ApprovalRequired`, raises `RegulusRefusedError` on halt, returns `decision.as_tool_result()` on block, and records `tool.call` (argument names only) after allowed calls |
| `on_run_error`, `on_model_request_error`, `on_tool_execute_error` | record `run.error`, `model.error`, and `tool.error`, then re-raise |

`from regulus_adk import RegulusCapability` without the `pydantic-ai` extra raises an
`ImportError` naming `regulus-adk[pydantic-ai]`.

```python
from regulus_adk import RegulusClient

async with RegulusClient() as client:  # REGULUS_SERVER_URL / REGULUS_SERVER_TOKEN, as above
    decision = await client.check(
        "run",
        {"app_name": "bank", "agent_name": "assistant", "tenant_id": "acme", "user_id": "u1",
         "session_id": "s1", "invocation_id": "inv-1",
         "purpose_code": "account-servicing", "region": "europe-west2"},
    )
    if not decision.allowed:
        raise RuntimeError(decision.refusal_message())
```

`from regulus_adk import RegulusPlugin` without the `adk` extra raises an `ImportError`
naming the extra to install. The kill-switch calls below work the same client-only.

## Operating the kill switch

```python
from regulus_adk import RegulusClient

client = RegulusClient()
await client.activate_kill_switch("tenant:acme", "ops-alice", "suspected prompt injection")
await client.request_kill_switch_deactivation("tenant:acme", "ops-alice", "resolved")
await client.confirm_kill_switch_deactivation("tenant:acme", "ops-bob")  # a different operator
```

Scopes are `global`, `app:<app_name>`, `tenant:<tenant_id>` and `agent:<agent_name>`. The server
refuses kill-switch changes unless it was started with a token.

## Tests

```bash
pip install -e 'adapters/python[test]'
cd adapters/python && pytest
```

The unit tests run the plugin inside a real ADK `InMemoryRunner` against an in-memory fake of the
API. `tests/test_server.py` runs against a real server when `REGULUS_SERVER_URL` is set (start it
with the profiles and token from the quickstart); CI does this on every push.

## The API

The control plane is described by an OpenAPI 3.1 document, served at `/v1/openapi.yaml` and kept
in [`platform/server/regulus-server/src/main/resources/openapi.yaml`](../../platform/server/regulus-server/src/main/resources/openapi.yaml).
Adapters for other languages follow this package; see the language matrix in the main
[README](../../README.md#language-support).

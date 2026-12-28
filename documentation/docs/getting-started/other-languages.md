# Other ADK languages

Google ADK ships in Java, Python, Go and TypeScript. Regulus is written in Java, and the Java
plugins run directly in an ADK Java `Runner`. Agents in the other languages use the same
controls through **`regulus-server`**, a small local control plane, and a thin ADK plugin that
calls it. The decisions, the PII patterns, the kill switch and the hash-chained audit trail are
the same code in every language. The reasons are in
[ADR-013](https://github.com/esploro-group/regulus/blob/main/docs/decisions/ADR-013-multi-language-adk-via-local-control-plane.md).

## Language support

| ADK language | Version tested | How Regulus runs | Status |
|---|---|---|---|
| Java | `com.google.adk:google-adk` 2.0.0 (1.16.0 nightly) | In process: the plugins in `regulus-ai-adk-plugins`, registered by the Spring Boot starter or `RegulusPlugins` | Implemented, tested in CI |
| Python | `google-adk` 2.16.1 | `RegulusPlugin` in [`adapters/python`](https://github.com/esploro-group/regulus/tree/main/adapters/python), calling `regulus-server` | Implemented, tested in CI against a real server (alpha; not on PyPI) |
| Go | `google.golang.org/adk/v2` | Planned adapter calling `regulus-server` | Open: [#92](https://github.com/esploro-group/regulus/issues/92) |
| TypeScript | `@google/adk` | Planned adapter calling `regulus-server` | Open: [#93](https://github.com/esploro-group/regulus/issues/93) |

## Run the control plane

```bash
./gradlew :platform:server:regulus-server:shadowJar
export REGULUS_SERVER_TOKEN=dev-token
java -jar platform/server/regulus-server/build/libs/regulus-server-*.jar serve \
    --profiles eu-ai-act,uk-gdpr,fca-sysc \
    --deployment-region europe-west2 \
    --audit-file regulus-audit.jsonl
```

| Option | Default | Meaning |
|---|---|---|
| `--profiles` | required | Compliance profiles to compose |
| `--host`, `--port` | `127.0.0.1`, `8787` | Where to listen; loopback by default |
| `--token` | `$REGULUS_SERVER_TOKEN` | Bearer token for every request; without one, the kill switch cannot be changed over HTTP |
| `--audit-file` / `--audit-stdout` | `regulus-audit.jsonl` | Where the hash-chained audit trail goes; check it with `regulus audit verify` |
| `--allowed-regions`, `--deployment-region` | the profiles' allowlist | Data residency |
| `--tenant-tier`, `--model-tier id=TIER` | `STANDARD` | Model-risk ceiling and extra registry entries |
| `--kill-switch-store <file>` | in memory | JSON file that keeps kill-switch state across restarts. Without it a restart clears an active switch (the server warns at start). If the file cannot be read, the server refuses to start |
| `--no-kill-switch` | | Run without the kill switch |
| `--policy <file\|dir>` | none | Your own [policy rules](../advanced/policy-language.md) (repeatable). A directory loads every `*.yaml`/`*.yml` file under it in path order; `--policy` values load in the order given. Your rules are tried before the profiles' built-in rules and the first match decides, so order matters: a custom rule that matches first can turn a request the built-in rules would allow into a block or a confirmation. Each file is printed at start-up as `policy: <path> sha256=<digest>`, followed by one `policy-digest: <digest>` line for everything loaded (the SHA-256 of the files' SHA-256 values, one per line, in load order). Every audited decision records that digest as `details.policy_digest`, next to `profile`, so the hash chain shows which policy files made it. An invalid file, a missing path or a rule id used twice stops start-up with the parse error |

Run it next to the agent (a local process or a sidecar), not as a shared network service.

## The API

| Endpoint | Purpose |
|---|---|
| `POST /v1/check` | Run the controls for one step (`run`, `agent`, `model`, `tool`, `model_output`); returns `allow`, `block`, `require_confirmation` or `halt`, the refusal message, and redacted text |
| `POST /v1/audit/events` | Append what the agent did to the audit chain |
| `GET /v1/kill-switch/{scope}`, `POST .../activate`, `.../deactivate`, `.../confirm` | Read and change the kill switch; lifting it needs a second operator |
| `GET /v1/health`, `GET /v1/openapi.yaml` | Liveness, and the OpenAPI 3.1 document |

The full contract is
[`openapi.yaml`](https://github.com/esploro-group/regulus/blob/main/platform/server/regulus-server/src/main/resources/openapi.yaml).
Adapters must **fail closed**: if the server cannot be reached or answers with an error, the call
is blocked (`control_plane_unreachable`), and a failed audit write stops the run.

## Python

```bash
pip install -e 'adapters/python[adk]'  # from a clone; not on PyPI yet. Without [adk], only RegulusClient is installed.
```

```python
from google.adk.apps import App
from google.adk.runners import InMemoryRunner
from regulus_adk import RegulusPlugin, state

runner = InMemoryRunner(app=App(name="bank", root_agent=agent, plugins=[RegulusPlugin()]))
session = await runner.session_service.create_session(
    app_name="bank", user_id="u1",
    state={state.PURPOSE_CODE: "account-servicing", state.REGION: "europe-west2", state.TENANT_ID: "acme"},
)
```

`RegulusPlugin()` reads these settings to connect to the control plane:

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `REGULUS_SERVER_URL` | `http://127.0.0.1:8787` | Base URL of the Regulus server. |
| `REGULUS_SERVER_TOKEN` | Unset | Bearer token for the server. If unset, the client omits the `Authorization` header. |
| `REGULUS_SERVER_TIMEOUT` | `5.0` | Timeout per request in seconds. The value must be positive and finite or the client raises `ValueError`. |

Arguments passed to `RegulusClient(url, token=..., timeout=...)` override the corresponding environment variables.

The session-state keys are the same as in Java. An offline example agent (stub model, no API
keys) is in `adapters/python/examples/quickstart.py`; the
[adapter README](https://github.com/esploro-group/regulus/tree/main/adapters/python) shows how to
run it, the callback mapping and the kill-switch client.

The adapter talks to the server over the
[control-plane API](../reference/control-plane-api.md), whose machine-readable contract is
`platform/server/regulus-server/src/main/resources/openapi.yaml`. Adapters must fail closed:
if the server is unreachable or returns anything other than 200, treat the call as blocked.

### Pydantic AI

The same package also provides `RegulusCapability` for
[Pydantic AI](https://github.com/pydantic/pydantic-ai) (`pydantic-ai-slim>=2.84,<3`):

```bash
pip install -e 'adapters/python[pydantic-ai]'
```

```python
from pydantic_ai import Agent, DeferredToolRequests
from regulus_adk import RegulusCapability, RegulusClient, state

capability = RegulusCapability(
    RegulusClient(),
    {
        state.PURPOSE_CODE: "account-servicing",
        state.REGION: "europe-west2",
        state.TENANT_ID: "acme",
    },
    # Optional per-run values from RunContext.deps:
    # context_from=lambda ctx: {state.SUBJECT_ID: ctx.deps.subject_id},
)

agent = Agent(
    "openai:gpt-4o",
    name="assistant",
    output_type=[str, DeferredToolRequests],
    capabilities=[capability],
)
```

`RegulusCapability` checks `run`, `agent`, `model`, `model_output` and `tool` against the same
`regulus-server`, redacts PII in prompts and replies, maps `require_confirmation` to Pydantic AI's
`ApprovalRequired` / `DeferredToolRequests` flow, records `agent.start`, `model.call`, `tool.call`
(argument names only) and error events, and fails closed. See the
[adapter README](https://github.com/esploro-group/regulus/tree/main/adapters/python#pydantic-ai)
for the hook mapping.

## Go and TypeScript

Not built yet. [#92](https://github.com/esploro-group/regulus/issues/92) (Go) and
[#93](https://github.com/esploro-group/regulus/issues/93) (TypeScript) describe the work, with the
ADK plugin API for each language and the API contract; the Python adapter is the reference.
Contributions are welcome.

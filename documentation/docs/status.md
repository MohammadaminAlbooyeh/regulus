# Project status

Regulus is pre-1.0 and not yet published to Maven Central. Parts of these docs describe the
target design. This page says what the code does today (December 2026), so you can read the rest
of the site with that in mind. Open work is on the
[roadmap board](https://github.com/orgs/esploro-group/projects/1).

## Works today, with tests

- **Regulation profiles**: EU AI Act, GDPR, UK GDPR, DORA, NIS2, FCA SYSC, PRA SS1/23 and SS2/21,
  NHS DSPT, EHDS (`regulus-ai-compliance`). Clause citations are under domain review
  ([#14](https://github.com/esploro-group/regulus/issues/14),
  [#15](https://github.com/esploro-group/regulus/issues/15)).
- **Governance framework catalogues**: NIST AI RMF and the 600-1 GenAI Profile, ISO/IEC 42001,
  23894 and 23053, and the Statement of Applicability generator (`regulus-ai-governance`).
- **The ADK plugins, inside an ADK `Runner`** (`regulus-ai-adk-plugins`): policy, privacy,
  audit, kill switch, model risk, data residency and the identity-expiry guard implement ADK
  callbacks. Built against ADK Java 2.0.0; a nightly job also builds and tests against the
  newest 1.x (1.16.0) and the newest release. `RegulusControlsInRunnerTest` runs each control
  in a real `Runner`: a policy deny stops a tool, PII is redacted before the model, audit events
  are hash-chained and verify, the kill switch stops the agent, an unregistered model is refused,
  and residency is enforced. See [Plugins](plugins/index.md) for the order and how a
  block is reported.
- **Spring Boot starter**: builds the plugins from `application.yaml` and registers them with
  an ADK `Runner` for the application's agent. `examples/adk-quickstart` is a working agent
  that runs offline.
- **Other ADK languages**: `regulus-server` serves the same controls over a local HTTP API
  (OpenAPI 3.1), and `adapters/python` is a `google-adk` 2.x plugin that calls it and fails
  closed. CI runs the Python tests and an example agent against a real server. See
  [Other ADK languages](getting-started/other-languages.md).
- **Tamper-evident audit chain**: `HashChainAuditChain` seals events with a SHA-256 hash chain,
  and `regulus audit verify <chain.jsonl>` checks a chain offline.
- **Identity**: the canonical `Identity` model, the OIDC adapter and `OidcSecurityContextFilter`,
  and identity-gated dual control in `regulus-ai-kill-switch`.
- **Signed cross-org A2A calls**: `HttpMessageSignatureSigner` signs and verifies RFC 9421 HTTP
  Message Signatures with Ed25519 keys from a `KeyProvider`, covering the method, target URI,
  body digest, tenant, correlation id, identity adapter and a caller `Identity` snapshot, with
  nonce and timestamp replay protection. A `KeyBindingPolicy` limits the tenants each key may assert.
- **ADK services**: the session, memory and artifact service wrappers check data residency at
  construction; `RegulusRetentionEventCompactor`; `RegulusComplianceBaseComputer`.
- **GRC adapters**: ServiceNow IRM, OneTrust, MetricStream, webhook, Kafka, stdout. Unit tests
  cover construction and the stdout and webhook paths, not live vendor APIs.
- **Tooling**: the CLI (`regulus init`, `regulus doctor`, `regulus audit verify`) and the Gradle
  plugin tasks.

## Not wired up yet

- **Gaps in the plugins.** The kill-switch plugin uses `KillSwitchStore` dual control (two
  different operator names), not the identity-gated dual control in `regulus-ai-kill-switch`
  ([#87](https://github.com/esploro-group/regulus/issues/87)). Profile-driven
  retention is not applied to the audit events.
- **Go and TypeScript adapters** for `regulus-server`
  ([#92](https://github.com/esploro-group/regulus/issues/92), [#93](https://github.com/esploro-group/regulus/issues/93)).
- **Per-event audit signatures.** The chain records a key id but never signs. Tracked in
  [#23](https://github.com/esploro-group/regulus/issues/23).
- **The scaffolded `/chat` endpoint** is a stub that echoes the request. It does not call a
  model, and the scaffold defines no ADK agent yet; see `examples/adk-quickstart` for one.

## Not published yet

- Maven Central (`group.esploro:*`), the Gradle Plugin Portal (`group.esploro.compliance`), the
  GHCR demo image, and the Python adapter on PyPI. Build from source and use `./gradlew publishToMavenLocal`; see
  [Install the CLI](getting-started/install-cli.md) and
  [#6](https://github.com/esploro-group/regulus/issues/6).
- The released CLI jar (v0.2.1) predates the move to `group.esploro`. Projects it scaffolds depend
  on `com.neullabs` coordinates that were never published and will not build.
- This docs site is not deployed yet ([#11](https://github.com/esploro-group/regulus/issues/11));
  read it on GitHub or build it locally with `mkdocs serve` in `documentation/`.

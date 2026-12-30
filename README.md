# Regulus

[![Java 21](https://img.shields.io/badge/Java-21-orange)](https://openjdk.org/projects/jdk/21/)
[![ADK 2.0.0](https://img.shields.io/badge/Google%20ADK-2.0.0-blue)](https://github.com/google/adk-java)
[![ADK Python](https://img.shields.io/badge/ADK%20Python-2.x%20via%20regulus--server-blue)](adapters/python/README.md)
[![CI](https://github.com/esploro-group/regulus/actions/workflows/ci.yml/badge.svg)](https://github.com/esploro-group/regulus/actions/workflows/ci.yml)
[![Docs](https://img.shields.io/badge/docs-in%20repo-blueviolet)](documentation/docs/index.md)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

# Where Google ADK ends, regulated builds begin.

Regulus is a Java 21 compliance layer for Google's Agent Development Kit (ADK): regulation
profiles, governance framework catalogues, a tamper-evident audit trail, GRC evidence adapters,
and ADK plugins for policy, privacy, audit, kill switch, model risk and data residency. The
plugins run inside an ADK Java `Runner`; ADK Python agents get the same controls through a local
control plane ([language support](#language-support)).

**[Docs](documentation/docs/index.md)** · **[Project status](documentation/docs/status.md)** · **[Roadmap board](https://github.com/orgs/esploro-group/projects/1)** · **[Discussions](https://github.com/esploro-group/regulus/discussions)**

The docs are Markdown under [`documentation/docs/`](documentation/docs/) and render on GitHub.
The hosted docs site is not deployed yet ([#11](https://github.com/esploro-group/regulus/issues/11)).

---

## Status (December 2026)

Regulus is pre-1.0 and not yet published to Maven Central. Some of what the design describes is
built and tested; some is not built yet. Please read this before evaluating it.

**Works today, with tests**

- 10 regulation profiles (EU AI Act, GDPR, UK GDPR, DORA, NIS2, FCA SYSC, PRA SS1/23 and SS2/21,
  NHS DSPT, EHDS) and 6 governance framework catalogues with a Statement of Applicability generator.
  Clause citations are under domain review ([#14](https://github.com/esploro-group/regulus/issues/14),
  [#15](https://github.com/esploro-group/regulus/issues/15)).
- **The ADK plugins run inside an ADK `Runner`** (ADK Java 2.0.0; the newest 1.x is also tested
  nightly). `RegulusControlsInRunnerTest` shows each control firing in a real `Runner`: a policy
  deny stops a tool, PII is redacted before the model sees it, audit events are hash-chained and
  verify, the kill switch stops the agent, an unregistered model is refused, and residency is
  enforced. The Spring Boot starter registers the plugins with a `Runner`, and
  [`examples/adk-quickstart`](examples/adk-quickstart/README.md) is an agent that runs offline.
- **ADK Python**: `regulus-server` serves the same controls over a local HTTP API, and
  [`adapters/python`](adapters/python/README.md) is a `google-adk` 2.x plugin that calls it and
  fails closed. CI runs its tests and an example agent against a real server.
- SHA-256 hash-chained audit events and the offline verifier `regulus audit verify`.
- Canonical `Identity` model, OIDC adapter and identity-gated dual control in the kill-switch module.
- ADK service wrappers that check data residency at construction, the retention event compactor,
  and `RegulusComplianceBaseComputer`.
- GRC evidence adapters (ServiceNow IRM, OneTrust, MetricStream, webhook, Kafka, stdout). Unit
  tests cover construction and the stdout and webhook paths, not live vendor APIs.
- The CLI (`regulus init`, `regulus doctor`, `regulus audit verify`) and the Gradle plugin tasks.

**Not wired up yet**

- **Gaps in the plugins.** The kill-switch plugin's dual control checks two different operator
  names, not the identity-gated dual control in the kill-switch module ([#87](https://github.com/esploro-group/regulus/issues/87)); models
  missing from the registry get the least restrictive tier ([#86](https://github.com/esploro-group/regulus/issues/86)).
- **ADK TypeScript adapter** ([#93](https://github.com/esploro-group/regulus/issues/93)).
- RFC 9421 signing for cross-org A2A calls: `HttpMessageSignatureSigner.sign()` and `verify()`
  throw ([#22](https://github.com/esploro-group/regulus/issues/22)).
- Per-event signatures on the audit chain: the chain records a key id but does not sign
  ([#23](https://github.com/esploro-group/regulus/issues/23)).

**Not published yet**

- Maven Central (`group.esploro:*`), the Gradle Plugin Portal (`group.esploro.compliance`), a
  GHCR demo image, and the Python adapter on PyPI. Until the first release, build from source (below). See
  [#6](https://github.com/esploro-group/regulus/issues/6) and [RELEASING.md](RELEASING.md).

## Roadmap

Planned work is grouped into [milestones](https://github.com/esploro-group/regulus/milestones) and
tracked on the [roadmap board](https://github.com/orgs/esploro-group/projects/1).

- **[0.3: controls that run inside ADK](https://github.com/esploro-group/regulus/milestone/1).**
  Done: the controls run through real ADK callbacks
  ([#4](https://github.com/esploro-group/regulus/issues/4); design in
  [Discussions #19](https://github.com/esploro-group/regulus/discussions/19)) on ADK 2.0 with
  nightly tracking ([#9](https://github.com/esploro-group/regulus/issues/9),
  [#10](https://github.com/esploro-group/regulus/issues/10)), and ADK Python is supported through
  `regulus-server`. Still open: a scaffold quickstart that works from published artefacts
  ([#6](https://github.com/esploro-group/regulus/issues/6)), signed cross-org A2A calls
  ([#22](https://github.com/esploro-group/regulus/issues/22)), and the TypeScript adapter
  ([#93](https://github.com/esploro-group/regulus/issues/93)).
- **[0.4: an audit trail and evidence you can rely on](https://github.com/esploro-group/regulus/milestone/2).**
  A durable, append-only audit chain ([#31](https://github.com/esploro-group/regulus/issues/31)) with per-event signatures
  ([#23](https://github.com/esploro-group/regulus/issues/23)), regulation profiles as versioned
  data with sources ([#32](https://github.com/esploro-group/regulus/issues/32)), reliable delivery to GRC tools ([#33](https://github.com/esploro-group/regulus/issues/33)), OpenTelemetry GenAI
  conventions ([#34](https://github.com/esploro-group/regulus/issues/34)), an evidence pack for auditors ([#35](https://github.com/esploro-group/regulus/issues/35)) and measured per-call overhead
  ([#36](https://github.com/esploro-group/regulus/issues/36)).
- **[Later](https://github.com/esploro-group/regulus/milestone/3).** A policy language behind
  `PolicyDecider` ([#37](https://github.com/esploro-group/regulus/issues/37)) and identity adapters for service callers ([#38](https://github.com/esploro-group/regulus/issues/38)).

Issues labelled
[`roadmap`](https://github.com/esploro-group/regulus/issues?q=is%3Aissue+is%3Aopen+label%3Aroadmap)
are larger pieces that are good to own end to end. Each lists design questions to settle in
[Discussions](https://github.com/esploro-group/regulus/discussions/categories/ideas) before coding.

## Quickstart: build from source

You need JDK 21 and git. No local JDK? Every Gradle command below also runs in Docker; see
[AGENTS.md](AGENTS.md).

```bash
# 1. Build Regulus, run the tests (as CI does) and install the modules into ~/.m2
git clone https://github.com/esploro-group/regulus.git
cd regulus
./gradlew --no-daemon build -x :platform:core:regulus-ai-persistence:test
./gradlew publishToMavenLocal

# 2. See all the controls work end to end (offline, no API key needed)
./gradlew :examples:adk-quickstart:bootRun
java -jar platform/cli/regulus-cli/build/libs/regulus-cli-0.2.0-SNAPSHOT.jar \
    audit verify examples/adk-quickstart/build/regulus-audit.jsonl
```

Step 2 runs an ADK agent with the Regulus plugins in its `Runner` on a stub model. It shows PII
redacted before the model sees it, a call without a purpose code blocked under UK GDPR, a call
outside the residency allowlist refused, the kill switch stopping the agent and two operators
lifting it, and the 13-event hash chain verifying. For Python, see
[`adapters/python`](adapters/python/README.md).

To scaffold your own project (the CLI bundles a working Gradle wrapper, so no local Gradle is
needed):

```bash
# 3. Run the CLI you just built and scaffold a project
java -jar platform/cli/regulus-cli/build/libs/regulus-cli-0.2.0-SNAPSHOT.jar --help
java -jar platform/cli/regulus-cli/build/libs/regulus-cli-0.2.0-SNAPSHOT.jar init my-agent \
    --dir .. \
    --profiles=eu-ai-act,uk-gdpr,fca-sysc \
    --frameworks=nist-ai-rmf,iso-42001 \
    --grc-adapter=stdout

# 4. Run the scaffold
cd ../my-agent && ./gradlew bootRun
```

The scaffold resolves Regulus from `mavenLocal()`, which is why step 1 publishes there.

What you will see today: the app starts on port 8080, and the logs show the earlier Spring-path
components (policy guards, privacy filter chain, kill-switch interceptor, audit logger) being
created. `POST /chat` is a stub that echoes the request; it does not call a model, and the
scaffold does not define an ADK agent yet. It is a starting point, not a working compliant agent.

The released CLI (`install.sh`, v0.2.1) predates the move to `group.esploro`: it scaffolds
`com.neullabs` coordinates that were never published, so a project it creates will not build.
Use the CLI built from source until the next release.

## The gap, in one paragraph

ADK ships a capable AI agent runtime. **It doesn't ship the audit trail
your auditor demands, the retention schedule your DPO signs off on, the
kill switch your runbook exercises, the model-risk tier your second line
assesses, or the framework-mapped evidence your GRC tool catalogues.**
Writing those properly takes real engineering time. Writing them
badly is worse than not doing it at all — a bad audit trail is a
discoverable artefact in an enforcement action. Regulus aims to be the bridge.

[**→ Why Regulus** — the full version of this story](documentation/docs/why-regulus.md)

## Before / after

Plain ADK — works, but produces no audit trail:

```java
@SpringBootApplication
public class App {
    public static void main(String[] args) { SpringApplication.run(App.class, args); }
    LlmAgent rootAgent() {
        return LlmAgent.builder().name("greeter").model("gemini-2.5-flash").build();
    }
}
```

ADK + Regulus — the same agent, with policy, privacy, audit, kill switch, model risk and
residency. Add the starter, make the agent a bean, and use the `Runner` the starter builds with
the Regulus plugins registered:

```java
@SpringBootApplication
public class App {
    public static void main(String[] args) { SpringApplication.run(App.class, args); }
    @Bean BaseAgent rootAgent() {
        return LlmAgent.builder().name("greeter").model("gemini-2.5-flash").build();
    }
}
```

```yaml
regulus:
  compliance:
    profiles: [eu-ai-act, uk-gdpr, fca-sysc]
  adk:
    session-service: { kind: in-memory, location: europe-west2 }
    audit: { sink: jsonl, file: regulus-audit.jsonl }
    residency: { allowed-regions: [europe-west2] }
    kill-switch: { enabled: true, dual-control: true }
    model-risk:  { tenant-tier: STANDARD }
```

Each call's purpose code, tenant, region and token expiry go in ADK session state (`RegulusState`).
Without Spring, `RegulusPlugins.builder(profile).build().asList()` gives the plugins to pass to
`Runner.builder().plugins(...)`.

[**→ Show me — the diff** with audit-event sample](documentation/docs/show-me.md)

## What the auditor should see

The target shape of one audit event:

```json
{
  "event_id": "01J6X4ABCDEFG",
  "occurred_at": "2026-05-14T11:23:09.123Z",
  "actor": "user:42",
  "tenant_id": "acme-bank",
  "jurisdiction": "EU_UK",
  "identity_adapter": "oidc",
  "smf_holder": "SMF24:Jane Smith",
  "action": "model-call",
  "result": "allow",
  "model_id": "gemini-2.5-flash",
  "regulation_clause": "UK GDPR Art. 25",
  "framework_control_id": "A.7.3",
  "ai_act_risk_tier": "limited",
  "consumer_duty_outcome": "support",
  "redactions": ["NINO_1"],
  "chain_index": 1284,
  "prev_event_hash": "9f3e…",
  "event_hash": "1c87…"
}
```

The idea is one event that carries the regulation citation, the ISO 42001 control id, the SMF
attribution, the redactions and the outcome, plus the tenant, the jurisdiction, the identity
adapter that authenticated the caller, and the hash chain that makes the trail tamper-evident.

Today the plugins write a smaller event for every agent start, model call, tool call and control
decision: the control, the reason code, the clause, the profile, the tenant, the region,
redaction counts and the hash chain. The SMF attribution, the framework control id and the AI
Act risk tier are not on it yet. `regulus audit verify` checks the chain offline.

## What is in the box

- **Canonical identity plane** — one `Principal` + `Claims` shape; OIDC adapter included, SAML / mTLS / service-account JWT via the `IdentityAdapter` SPI.
- **6 ADK `BasePlugin` classes** — policy, privacy, audit, kill switch, model risk, residency, plus `RegulusIdentityExpiryGuard`, running in ADK callbacks in a fixed order ([how a block is reported](documentation/docs/plugins/index.md#order-and-how-a-block-is-reported)).
- **Control plane for other ADK languages** — `regulus-server` serves the same controls and audit chain over a local HTTP API (OpenAPI 3.1); [`adapters/python`](adapters/python/README.md) is the ADK Python plugin.
- **ADK service extensions** — Vertex + Firestore sessions/memory, GCS artifact, retention compactor, computer-use, plus an A2A envelope. RFC 9421 signing for cross-org calls is in progress ([#22](https://github.com/esploro-group/regulus/issues/22)).
- **Opt-in audit integrity** — SHA-256 hash chain over every event and an offline verifier (`regulus audit verify <chain.jsonl>`). Per-event signatures are in progress ([#23](https://github.com/esploro-group/regulus/issues/23)).
- **10 regulation profiles** — EU AI Act, GDPR, UK GDPR, DORA, NIS2, FCA SYSC, PRA SS1/23 + SS2/21, NHS DSPT, EHDS.
- **6 governance frameworks** — NIST AI RMF + 600-1 GenAI Profile + a stub for the planned NIST Agent Interoperability Profile (categories from the concept note only), ISO/IEC 42001 (with SoA generator), ISO/IEC 23894, ISO/IEC 23053.
- **GRC adapters** — ServiceNow IRM, OneTrust AI Governance, MetricStream, generic HMAC-signed webhook, Kafka, stdout.
- **CLI + Gradle plugin** — scaffold, doctor, compliance scan, coverage matrix, audit verify.

Full mapping (regulation × framework × control × ADK hook) at the
[coverage matrix](documentation/docs/compliance/coverage-matrix.md). The ADK hook column
describes the design; see the status above.

## Designed for regulated enterprises

These are the design goals. Where a piece is not built yet, it says so.

- **Enterprise SSO.** Your IdP — Okta, Auth0, Keycloak,
  ADFS, an in-house mTLS scheme — plugs in as an `IdentityAdapter` that
  mints a canonical `Identity`. OIDC ships in the box; SAML and
  mTLS adapters are yours to write against the SPI. Regulus refuses to be your IdP — it
  consumes the result.
- **Multi-tenant + multi-jurisdiction by design.** `tenantId` and
  `jurisdiction` are first-class claims on the identity model and the
  audit schema, so EU-only, UK-only and EU+UK composite tenants can share
  a deployment.
- **Tamper-evident audit trail.** Opt-in `regulus.ai.observability.audit.integrity.enabled=true`
  switches on a SHA-256 hash chain. Auditors verify the chain offline
  against a copy of the log; mutation, reorder, or gaps fail
  verification.
- **Signed cross-org A2A calls (in progress).** The design signs outbound
  JSON-RPC envelopes with RFC 9421 HTTP Message Signatures over method,
  target URI, body digest, tenant id and correlation id, with nonce +
  timestamp replay protection. The SPI is in place; the signer is not
  implemented yet ([#22](https://github.com/esploro-group/regulus/issues/22)).
- **Identity-backed dual control.** Kill-switch activation and
  approval gate on `Identity` roles (`regulus.killswitch.requester /
  .approver / .emergency`), with approver-distinctness enforced on
  `Principal.id` so two distinct subjects are required — not two
  distinct typed names. This lives in the kill-switch module; the ADK
  kill-switch plugin does not call it yet ([#87](https://github.com/esploro-group/regulus/issues/87)).
- **Security model + threat model.** What Regulus defends
  against, what it doesn't, and where the trust boundaries are:
  [Security architecture](documentation/docs/advanced/security-architecture.md).

## Choose your path

| You are… | Start here |
|---|---|
| **An engineer** new to Regulus | [Project status](documentation/docs/status.md) → [Why Regulus](documentation/docs/why-regulus.md) → [Install the CLI](documentation/docs/getting-started/install-cli.md) |
| **A contributor** | [CONTRIBUTING.md](CONTRIBUTING.md) → [AGENTS.md](AGENTS.md) → [good first issues](https://github.com/esploro-group/regulus/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22) |
| **A security architect / enterprise IT** | [Security model](documentation/docs/concepts/security-model.md) → [Security architecture](documentation/docs/advanced/security-architecture.md) → [Production hardening](documentation/docs/advanced/production-hardening.md) |
| **A governance leader** (CISO / CAIO / CRO / 2L / 3L) | [Governance overview](documentation/docs/governance/index.md) → [Three Lines of Defence](documentation/docs/governance/three-lines/index.md) → [GRC integration](documentation/docs/governance/grc/index.md) |
| **Preparing for ISO 42001 certification** | [ISO/IEC 42001](documentation/docs/governance/frameworks/iso-42001.md) → [Audit walkthrough](documentation/docs/compliance/audit-walkthrough.md) → [Program operating model](documentation/docs/governance/program-operating-model.md) |
| **New to regulatory vocabulary** | [What is regtech?](documentation/docs/concepts/regtech-intro.md) → [What is AI governance?](documentation/docs/concepts/ai-governance-intro.md) → [Glossary](documentation/docs/concepts/glossary.md) |

## How it plugs into ADK

Each Regulus control is a `com.google.adk.plugins.BasePlugin`, built on ADK's extension contract
rather than Spring AOP or bytecode rewriting.

| ADK seam | Regulus implementation | Today |
|---|---|---|
| Inbound HTTP / Spring SecurityContext | `OidcSecurityContextFilter` → `IdentityAdapter` → `IdentityHolder` (canonical Identity bound before any callback fires) | Implemented |
| `beforeRunCallback` | `RegulusKillSwitchPlugin`, `RegulusIdentityExpiryGuard` | Implemented |
| `beforeAgentCallback` | `RegulusAuditPlugin` (records the start), `RegulusKillSwitchPlugin`, `RegulusDataResidencyPlugin` | Implemented |
| `beforeModelCallback` | `RegulusKillSwitchPlugin`, `RegulusIdentityExpiryGuard`, `RegulusPolicyPlugin`, `RegulusModelRiskPlugin`, `RegulusPrivacyPlugin` (mutating, last) | Implemented |
| `afterModelCallback` | `RegulusAuditPlugin` (hash-chained), `RegulusPrivacyPlugin` (re-redact) | Implemented |
| `beforeToolCallback` | `RegulusKillSwitchPlugin`, `RegulusIdentityExpiryGuard`, `RegulusPolicyPlugin`, `RegulusModelRiskPlugin` (code executors) | Implemented |
| `afterToolCallback`, error callbacks | `RegulusAuditPlugin` | Implemented |
| `ToolConfirmation` | Vulnerable-customer and Art. 22 confirmations (`RegulusPolicyPlugin`) | Implemented; identity-gated kill-switch dual control not yet ([#87](https://github.com/esploro-group/regulus/issues/87)) |
| `EventCompactor` | `RegulusRetentionEventCompactor` (regulation-aware retention) | Implemented |
| `SessionService` / `MemoryService` / `ArtifactService` | `Regulus*` variants with residency at construction | Implemented |
| A2A `RemoteA2AAgent` / `AgentExecutor` | `regulus-ai-adk-a2a` envelope with `A2ARequestSigner` (RFC 9421) for cross-org calls | Envelope implemented; signing not yet ([#22](https://github.com/esploro-group/regulus/issues/22)) |
| `BaseComputer` | `RegulusComplianceBaseComputer` | Implemented |

`ToolConfirmation` is Google's HITL primitive. Regulus uses exactly that mechanism when a policy
needs a human: same shape, no special-case API for users to learn.

## Language support

Regulus is written in Java. Agents in other ADK languages use the same controls through
`regulus-server`, a local control plane, and a thin plugin that fails closed
([ADR-013](docs/decisions/ADR-013-multi-language-adk-via-local-control-plane.md)), so every
language gets the same decisions and one audit chain.

| ADK language | Version tested | How | Status |
|---|---|---|---|
| Java | `com.google.adk:google-adk` 2.0.0 (newest 1.x nightly) | In process: `regulus-ai-adk-plugins` | Implemented |
| Python | `google-adk` 2.16.1 | [`adapters/python`](adapters/python/README.md) → `regulus-server` | Implemented (alpha; not on PyPI) |
| Go | `google.golang.org/adk/v2` v2.10.0 (Go 1.26.12) | [`adapters/go`](adapters/go/README.md) → `regulus-server` | Implemented (alpha; not yet published as a tagged module) |
| TypeScript | `@google/adk` | adapter → `regulus-server` | Open: [#93](https://github.com/esploro-group/regulus/issues/93) |

See [Other ADK languages](documentation/docs/getting-started/other-languages.md) to run the
server and the Python and Go examples.

## Distribution

- **GitHub Releases** — `regulus-cli.jar` (latest: v0.2.1). That jar predates the move to
  `group.esploro`, and the projects it scaffolds do not build (see Quickstart above).
- **Maven Central** — `group.esploro:*`. Not published yet; see [RELEASING.md](RELEASING.md) and
  [#6](https://github.com/esploro-group/regulus/issues/6). Use `./gradlew publishToMavenLocal` meanwhile.
- **Gradle Plugin Portal** — `group.esploro.compliance`. Not published yet. Until it is, use the
  CLI built from source rather than the plugin's `initRegulusAgent` task.
- **GitHub Container Registry** — `ghcr.io/esploro-group/regulus-adk-demo`. Not published yet.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) and [AGENTS.md](AGENTS.md). Open work is on the
[roadmap board](https://github.com/orgs/esploro-group/projects/1); small, self-contained tasks are
labelled [`good first issue`](https://github.com/esploro-group/regulus/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22).
New controls ship as `BasePlugin` implementations; compliance docs follow the
[regtech-explainer template](docs/decisions/ADR-009-regtech-as-product-docs.md).

## Further reading

[*Governed by Design*](https://github.com/esploro-group/governed-by-design) is an open book series from Esploro Group Press on building compliant AI agents in financial services. These chapters discuss the problems this project addresses:

- *Architecture & Strategy*, Chapter 8: [Resilience and Kill Switch Architecture](https://esploro-group.github.io/governed-by-design/architecture/arc-8/)
- *Architecture & Strategy*, Chapter 11: [Observability Architecture](https://esploro-group.github.io/governed-by-design/architecture/arc-11/)
- *Implementation & Operations*, Chapter 16: [Observability Implementation](https://esploro-group.github.io/governed-by-design/implementation/imp-16/)

The book's [tools page](https://esploro-group.github.io/governed-by-design/tools/) lists this project next to open-source alternatives.

<!-- contributors:start -->
## Contributors

Thank you to everyone who has contributed:

<a href="https://github.com/alvarotechdev" title="alvarotechdev"><img src="https://github.com/alvarotechdev.png?size=96" width="48" height="48" alt="alvarotechdev"></a> <a href="https://github.com/BernardoCarvajal" title="BernardoCarvajal"><img src="https://github.com/BernardoCarvajal.png?size=96" width="48" height="48" alt="BernardoCarvajal"></a> <a href="https://github.com/kindragos" title="kindragos"><img src="https://github.com/kindragos.png?size=96" width="48" height="48" alt="kindragos"></a> <a href="https://github.com/raeedawer" title="raeedawer"><img src="https://github.com/raeedawer.png?size=96" width="48" height="48" alt="raeedawer"></a> <a href="https://github.com/jay23606" title="jay23606"><img src="https://github.com/jay23606.png?size=96" width="48" height="48" alt="jay23606"></a> <a href="https://github.com/MarioZhang420" title="MarioZhang420"><img src="https://github.com/MarioZhang420.png?size=96" width="48" height="48" alt="MarioZhang420"></a> <a href="https://github.com/jayoss152" title="jayoss152"><img src="https://github.com/jayoss152.png?size=96" width="48" height="48" alt="jayoss152"></a> <a href="https://github.com/Aschenbath" title="Aschenbath"><img src="https://github.com/Aschenbath.png?size=96" width="48" height="48" alt="Aschenbath"></a> <a href="https://github.com/Moaz-Khur" title="Moaz-Khur"><img src="https://github.com/Moaz-Khur.png?size=96" width="48" height="48" alt="Moaz-Khur"></a> <a href="https://github.com/khushitheunicorn" title="khushitheunicorn"><img src="https://github.com/khushitheunicorn.png?size=96" width="48" height="48" alt="khushitheunicorn"></a> <a href="https://github.com/Vasundhara117" title="Vasundhara117"><img src="https://github.com/Vasundhara117.png?size=96" width="48" height="48" alt="Vasundhara117"></a> <a href="https://github.com/rasul-musayev" title="rasul-musayev"><img src="https://github.com/rasul-musayev.png?size=96" width="48" height="48" alt="rasul-musayev"></a> <a href="https://github.com/mahdi-taghi" title="mahdi-taghi"><img src="https://github.com/mahdi-taghi.png?size=96" width="48" height="48" alt="mahdi-taghi"></a> <a href="https://github.com/suirindo" title="suirindo"><img src="https://github.com/suirindo.png?size=96" width="48" height="48" alt="suirindo"></a> <a href="https://github.com/NeonKern3l" title="NeonKern3l"><img src="https://github.com/NeonKern3l.png?size=96" width="48" height="48" alt="NeonKern3l"></a> <a href="https://github.com/aatif-hash" title="aatif-hash"><img src="https://github.com/aatif-hash.png?size=96" width="48" height="48" alt="aatif-hash"></a> <a href="https://github.com/Rainly0926" title="Rainly0926"><img src="https://github.com/Rainly0926.png?size=96" width="48" height="48" alt="Rainly0926"></a> <a href="https://github.com/2k5shubham" title="2k5shubham"><img src="https://github.com/2k5shubham.png?size=96" width="48" height="48" alt="2k5shubham"></a> <a href="https://github.com/kunaltaydetayde7552-ship-it" title="kunaltaydetayde7552-ship-it"><img src="https://github.com/kunaltaydetayde7552-ship-it.png?size=96" width="48" height="48" alt="kunaltaydetayde7552-ship-it"></a><a href="https://github.com/IranVilacas" title="IranVilacas"><img src="https://github.com/IranVilacas.png?size=96" width="48" height="48" alt="IranVilacas"></a><a href="https://github.com/zt90nqm" title="zt90nqm"><img src="https://github.com/zt90nqm.png?size=96" width="48" height="48" alt="zt90nqm"></a><a href="https://github.com/ADAMAMZAR" title="ADAMAMZAR"><img src="https://github.com/ADAMAMZAR.png?size=96" width="48" height="48" alt="ADAMAMZAR"></a><a href="https://github.com/SaltGardenia" title="SaltGardenia"><img src="https://github.com/SaltGardenia.png?size=96" width="48" height="48" alt="SaltGardenia"></a><a href="https://github.com/GoodBoy20" title="GoodBoy20"><img src="https://github.com/GoodBoy20.png?size=96" width="48" height="48" alt="GoodBoy20"></a><a href="https://github.com/vidde7" title="vidde7"><img src="https://github.com/vidde7.png?size=96" width="48" height="48" alt="vidde7"></a><a href="https://github.com/dleontev" title="dleontev"><img src="https://github.com/dleontev.png?size=96" width="48" height="48" alt="dleontev"></a><a href="https://github.com/mehmtciftci" title="mehmtciftci"><img src="https://github.com/mehmtciftci.png?size=96" width="48" height="48" alt="mehmtciftci"></a><a href="https://github.com/whqxc" title="whqxc"><img src="https://github.com/whqxc.png?size=96" width="48" height="48" alt="whqxc"></a><a href="https://github.com/minutechreview" title="minutechreview"><img src="https://github.com/minutechreview.png?size=96" width="48" height="48" alt="minutechreview"></a><a href="https://github.com/pawanshrivas7" title="pawanshrivas7"><img src="https://github.com/pawanshrivas7.png?size=96" width="48" height="48" alt="pawanshrivas7"></a><a href="https://github.com/jefrin2007" title="jefrin2007"><img src="https://github.com/jefrin2007.png?size=96" width="48" height="48" alt="jefrin2007"></a><a href="https://github.com/likhith4444" title="likhith4444"><img src="https://github.com/likhith4444.png?size=96" width="48" height="48" alt="likhith4444"></a><a href="https://github.com/Siddardha-CH" title="Siddardha-CH"><img src="https://github.com/Siddardha-CH.png?size=96" width="48" height="48" alt="Siddardha-CH"></a><a href="https://github.com/Shitanshu686" title="Shitanshu686"><img src="https://github.com/Shitanshu686.png?size=96" width="48" height="48" alt="Shitanshu686"></a><a href="https://github.com/ayush12102004" title="ayush12102004"><img src="https://github.com/ayush12102004.png?size=96" width="48" height="48" alt="ayush12102004"></a><a href="https://github.com/syb87001" title="syb87001"><img src="https://github.com/syb87001.png?size=96" width="48" height="48" alt="syb87001"></a><a href="https://github.com/DarkCreative" title="DarkCreative"><img src="https://github.com/DarkCreative.png?size=96" width="48" height="48" alt="DarkCreative"></a><a href="https://github.com/Ayazdarjada" title="Ayazdarjada"><img src="https://github.com/Ayazdarjada.png?size=96" width="48" height="48" alt="Ayazdarjada"></a><a href="https://github.com/MhDTam" title="MhDTam"><img src="https://github.com/MhDTam.png?size=96" width="48" height="48" alt="MhDTam"></a><a href="https://github.com/soubhagya-behera" title="soubhagya-behera"><img src="https://github.com/soubhagya-behera.png?size=96" width="48" height="48" alt="soubhagya-behera"></a><a href="https://github.com/rojhaturek" title="rojhaturek"><img src="https://github.com/rojhaturek.png?size=96" width="48" height="48" alt="rojhaturek"></a><a href="https://github.com/MohammadaminAlbooyeh" title="MohammadaminAlbooyeh"><img src="https://github.com/MohammadaminAlbooyeh.png?size=96" width="48" height="48" alt="MohammadaminAlbooyeh"></a><a href="https://github.com/viftode4" title="viftode4"><img src="https://github.com/viftode4.png?size=96" width="48" height="48" alt="viftode4"></a> <a href="https://github.com/zjh2008" title="zjh2008"><img src="https://github.com/zjh2008.png?size=96" width="48" height="48" alt="zjh2008"></a><a href="https://github.com/kekee0724" title="kekee0724"><img src="https://github.com/kekee0724.png?size=96" width="48" height="48" alt="kekee0724"></a><a href="https://github.com/samirsahoo" title="samirsahoo"><img src="https://github.com/samirsahoo.png?size=96" width="48" height="48" alt="samirsahoo"></a><a href="https://github.com/zigma51" title="zigma51"><img src="https://github.com/zigma51.png?size=96" width="48" height="48" alt="zigma51"></a><a href="https://github.com/turfin-logic" title="turfin-logic"><img src="https://github.com/turfin-logic.png?size=96" width="48" height="48" alt="turfin-logic"></a><a href="https://github.com/Chandankr2004" title="Chandankr2004"><img src="https://github.com/Chandankr2004.png?size=96" width="48" height="48" alt="Chandankr2004"></a><a href="https://github.com/Desert-Fox-Rommel" title="Desert-Fox-Rommel"><img src="https://github.com/Desert-Fox-Rommel.png?size=96" width="48" height="48" alt="Desert-Fox-Rommel"></a><a href="https://github.com/humoge7502" title="humoge7502"><img src="https://github.com/humoge7502.png?size=96" width="48" height="48" alt="humoge7502"></a><a href="https://github.com/Rishigit222" title="Rishigit222"><img src="https://github.com/Rishigit222.png?size=96" width="48" height="48" alt="Rishigit222"></a><a href="https://github.com/aishahcodes" title="aishahcodes"><img src="https://github.com/aishahcodes.png?size=96" width="48" height="48" alt="aishahcodes"></a>

Want to join them? Pick a [good first issue](https://github.com/esploro-group/regulus/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22+no%3Aassignee), comment to claim it, and see [CONTRIBUTING.md](CONTRIBUTING.md).
Your merged work also counts toward **[Esploro talent](https://github.com/esploro-group/talent)**, the hub where organisations find and hire people who have shipped esploro-group projects.
<!-- contributors:end -->

## License

[MIT](LICENSE)

---

Built to ADK's official extension contract. Not endorsed by Google.

## Part of Esploro

Regulus is built by [Esploro](https://www.esploro.group), which does evidence-first investment
research and open-sources the tools it builds to do it.

| Project | What it does |
|---|---|
| [closegate](https://github.com/esploro-group/closegate) | The policy chokepoint for finance AI agents: one policy gate with segregation of duties, materiality rules, human sign-off and an append-only audit log. MCP server included. |
| [bondfoundry](https://github.com/esploro-group/bondfoundry) | An AI assistant for the buy-side fixed-income desk: bond pricing and risk, FIX order checks, and policy-gated MCP tools mapped to the FINOS AI Governance Framework v2.0. |
| [sigc](https://github.com/esploro-group/sigc) | The quant's compiler: write an alpha idea in a small signal language, then backtest it and run it in production on the same Rust runtime. |
| [regllm](https://github.com/esploro-group/regllm) | Turns regulation text into cited training and test data for fine-tuning services, and scores a tuned model's answers. A score can go into the validation evidence for a fine-tuned model in the model registry; it does not train or host models. |

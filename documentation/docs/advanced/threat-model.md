# Threat model

A structured STRIDE model for the reference deployment as it works today: the
control plane (`regulus-server` or the ADK plugins in a `Runner`), the adapters
that call it, the audit sink, and the kill switch. Each threat maps to the
control that answers it, with its real status; open gaps are tracked in linked
follow-up issues rather than described here.

For the design contract that these controls implement, see
[Security architecture](security-architecture.md). For what data the system
holds and for how long, see [Data handling](../concepts/data-handling.md). For
the operational hardening checklist (TLS, secrets, RBAC at the cloud layer),
see [Production hardening](production-hardening.md).

## Scope

The modelled deployment is the one the repo documents and ships:

- **Control plane.** Either the ADK plugins running inside an ADK `Runner`
  (`regulus-ai-adk-plugins`), or `regulus-server` serving the same controls
  over a local HTTP API with a bearer token
  (`platform/server/regulus-server`).
- **Adapters.** The in-process ADK plugins; the Python `google-adk` plugin
  (`adapters/python`); the Go ADK plugin and fail-closed client
  (`adapters/go`); the LangChain4j redaction guardrails
  (`regulus-ai-langchain4j`).
- **Audit sink.** The JSON-lines file sink (`JsonlAuditSink`), the Kafka sink,
  the PostgreSQL sink behind `audit_events`
  (`platform/core/regulus-ai-persistence`), and the GRC adapters.
- **Kill switch.** `RegulusKillSwitchPlugin` with a `KillSwitchStore`
  (in-memory or `FileKillSwitchStore`), including dual-control activation and
  deactivation.

Everything outside these components — the cloud IAM layer, the JVM host, the
IdP, the model provider — is a trust boundary this page names but does not
model. See [What is out of scope](#out-of-scope).

## Data-flow diagram

```mermaid
flowchart LR
    Caller([Agent caller])
    IdP([External IdP])
    Agent[ADK agent JVM]
    Plugins[Regulus plugins]
    Server[regulus-server]
    PyAd[Python adapter]
    GoAd[Go adapter]
    Sink[(Audit sink: JSONL / Kafka / PostgreSQL / GRC)]
    KS[(Kill-switch store: memory / file)]
    Registry[(Model registry)]

    Caller -- "1 JWT (OIDC)" --> Agent
    Caller -. validated via JWKS .-> IdP
    Agent -- "2 in-process IdentityHolder" --> Plugins
    PyAd -- "3 HTTP POST /v1/check + bearer" --> Server
    GoAd -- "3 HTTP POST /v1/check + bearer" --> Server
    Server -- "4 in-process" --> Plugins
    Plugins -- "5 sealed audit events" --> Sink
    Plugins -- "6 activate/confirm" --> KS
    Server -- "7 tier lookup" --> Registry
```

## Trust boundaries

1. **Caller → ADK agent JVM.** The caller authenticates to the IdP; Spring
   Security validates the JWT and the `IdentityAdapter` (reference: OIDC)
   mints the canonical `Identity` into `IdentityHolder`. Verification failure
   returns 401 before any control runs.
2. **Agent JVM → plugins.** In-process. Plugin code is part of the trusted
   base; `CallContext` values come from the ADK session state mapped by
   `RegulusState` and from `IdentityHolder`.
3. **Adapter → `regulus-server`.** Network boundary on loopback by default
   (the server binds `127.0.0.1`). Every request carries
   `Authorization: Bearer <token>`; adapters fail closed when the server is
   unreachable, slow, or returns anything unexpected.
4. **Control plane → audit sink.** Egress to a file, a Kafka topic, a
   PostgreSQL table or a GRC system. Events are sealed into a hash chain
   (`SealedAuditEvent`) before they leave the process.
5. **Operator → kill switch.** A state-changing call must be confirmed by a
   second, distinct operator. The store persists active switches and pending
   deactivations across restarts.

## STRIDE per trust boundary

Statuses: **implemented** (covered by tests today), **partial** (control
exists but a documented part is missing; issue linked), **planned** (not
built; issue linked).

### Boundary 1 — caller → agent JVM

| Threat | How it applies | Control | Status |
|---|---|---|---|
| Spoofing | A caller claims another user's identity. | The IdP-issued JWT is the only trusted artefact; `OidcSecurityContextFilter` + `IdentityAdapter` mint the `Identity`; failure short-circuits with 401. | Implemented |
| Tampering | The token is altered in transit. | Signature, expiry, audience and issuer are validated by Spring Security against the IdP's JWKS. | Implemented |
| Repudiation | The caller denies having invoked the agent. | The audit plugin records each invocation with the caller's `user_id` into the sealed chain. | Implemented |
| Information disclosure | The prompt or response leaks PII. | The privacy plugin redacts `texts` against the built-in pattern catalogue before the model sees them. | Implemented |
| Denial of service | A flood of calls exhausts the agent. | Not addressed in-process; own at the cloud edge. | Out of scope (see below) |
| Elevation of privilege | A caller reaches controls above their role. | Controls read only the minted `Claims`; the kill-switch plugin gates state changes on dual control. | Partial — the plugin's dual control checks operator names, not authenticated identities ([#87](https://github.com/esploro-group/regulus/issues/87)) |

### Boundary 2 — agent JVM → plugins

| Threat | How it applies | Control | Status |
|---|---|---|---|
| Spoofing | A callback runs without a caller identity. | The identity-expiry guard runs first in the chain and rejects a call whose `identity_expires_at` (session state) or `IdentityHolder` token has expired; an absent identity is permitted for internal callers by design. | Implemented |
| Tampering | Session-state context values are rewritten between callbacks. | `RegulusState` maps documented keys from the ADK session; unexpected values fail the check rather than being guessed. | Implemented |
| Repudiation | A plugin decision is disputed. | Every non-allow decision is recorded on the hash chain with the decision code and clause. | Implemented |
| Information disclosure | PII flows into the model, tool results or session state. | Redaction covers `texts` in the `model` and `model_output` phases; the `tool` phase runs policy but not redaction. | Partial — a redaction-only phase for tool arguments and results is proposed in [#411](https://github.com/esploro-group/regulus/issues/411), and stored records are covered by [#416](https://github.com/esploro-group/regulus/issues/416) |
| Denial of service | A plugin stalls the run. | Plugins decide in-process with no network calls; an unreachable audit sink does not block the request. | Implemented |
| Elevation of privilege | An unregistered or over-tier model is invoked. | The model-risk plugin refuses an unregistered model (fail closed) and blocks a tier above the tenant ceiling; code executors are high-risk by default. | Implemented |

### Boundary 3 — adapter → `regulus-server`

| Threat | How it applies | Control | Status |
|---|---|---|---|
| Spoofing | A caller without the token calls the server. | Every request needs `Authorization: Bearer <token>`, compared in constant time; the kill-switch state-changing endpoints are refused unless a token is configured. | Implemented |
| Tampering | A redirect or proxy rewrites the exchange. | The Go client does not follow 307/308 redirects (`http.ErrUseLastResponse`), reads at most `MaxDecisionBody + 1` bytes, and rejects trailing data, empty bodies and unknown decisions. | Implemented |
| Repudiation | The server (or its operator) denies having decided. | Each non-allow check writes one audit event recording the decision, context metadata and policy digest — never the tool arguments or transcript text. | Implemented |
| Information disclosure | The token or decision text leaks through logs or errors. | Adapters never log the bearer token (tested in Go: `TestTokenNeverLogged`), refuse with fixed short labels, and never echo the server URL, transport error or response body in refusals. | Implemented |
| Denial of service | The server is down, slow or returns garbage. | Adapters fail closed: every check phase maps failure to a refusal, with a per-request timeout (`REGULUS_SERVER_TIMEOUT`, default 5 s in Go); an audit write failure ends the invocation. | Implemented |
| Elevation of privilege | A forged refusal or decision misleads the agent. | Decisions are parsed strictly (null `texts`/`redactions` rejected; unknown fields rejected); the `"regulus"` refusal marker itself can be faked by the model — a documented, honest limit. | Partial — documented in the Go README; no server-side fix is proposed |

### Boundary 4 — control plane → audit sink

| Threat | How it applies | Control | Status |
|---|---|---|---|
| Spoofing | Events from another writer are mixed in. | Each writer appends to its own `chainId`; verification names the chain that broke. | Implemented |
| Tampering | An in-process actor edits past events. | `HashChainAuditChain` seals every event with `SHA-256(prev_hash | canonical_json(event))`; `regulus audit verify` fails on mutation, reordering or gaps, and an empty export is reported, never passed. | Implemented (hash chain); per-event signatures are planned in [#23](https://github.com/esploro-group/regulus/issues/23) |
| Repudiation | A writer denies having produced an event. | `chainIndex` is contiguous per `chainId`, and a restarted writer resumes from the last durable position, so provenance of each event is reconstructable. | Implemented |
| Information disclosure | The audit store itself leaks personal data. | The event body records decisions, counts and metadata — not prompt text — but persisted columns such as `user_id`, `source_ip` and `user_agent` are personal data; retention is configured per profile. | Partial — profile-driven retention is not yet applied to persisted events; see the data-handling page and [#17](https://github.com/esploro-group/regulus/issues/17) |
| Denial of service | A sink outage blocks requests. | Sinks never stall the request path; failures surface offline through `regulus audit verify` and monitoring alarms. | Implemented |
| Elevation of privilege | An unauthorised actor writes to the sink. | Sink access is the storage layer's (Kafka/PostgreSQL) authorization; Regulus does not re-implement it. | Out of scope (see below) |

### Boundary 5 — operator → kill switch

| Threat | How it applies | Control | Status |
|---|---|---|---|
| Spoofing | One operator confirms as another. | Activation and deactivation require two distinct operator names; the server records kill-switch callers as the shared bearer token (`KILL_SWITCH_CALLER`). | Partial — names are not authenticated identities; identity-gated dual control exists but is not wired into the plugin ([#87](https://github.com/esploro-group/regulus/issues/87)) |
| Tampering | The persisted switch state is edited. | `FileKillSwitchStore` persists a versioned state file that is reloaded on start; an active switch cannot be silently forgotten by a restart. The file itself is host-trust. | Implemented (persistence); host compromise is out of scope |
| Repudiation | An operator denies activating or approving. | Every state change and rejected confirmation is audited (`KILL_SWITCH_ACTIVATED`, `KILL_SWITCH_DEACTIVATE_REQUESTED`, `KILL_SWITCH_CONFIRM_REJECTED`, `KILL_SWITCH_UNAUTHORISED`). | Implemented |
| Information disclosure | Switch reasons leak sensitive detail. | The activation reason is operator-supplied free text stored with the switch and in the audit event; nothing else is recorded. | Implemented — operators should not put secrets in the reason field |
| Denial of service | The switch is used to stall the whole agent. | By design: an active switch stops the agent; re-enabling needs the same dual control. | Implemented (intentional) |
| Elevation of privilege | A caller flips the switch without any token. | The server refuses kill-switch state changes unless it was started with a token. | Implemented |

## Follow-up issues

Open gaps are tracked outside this page:

- [#87](https://github.com/esploro-group/regulus/issues/87) — kill-switch dual control uses operator names, not authenticated identities.
- [#23](https://github.com/esploro-group/regulus/issues/23) — per-event audit signatures (the chain records a key id but never signs).
- [#22](https://github.com/esploro-group/regulus/issues/22) — RFC 9421 signing for cross-org A2A calls (`HttpMessageSignatureSigner` throws today).
- [#411](https://github.com/esploro-group/regulus/issues/411) — a redaction-only phase for tool arguments and results.
- [#416](https://github.com/esploro-group/regulus/issues/416) — redaction for stored call transcripts (second caller for the #411 phase).
- [#17](https://github.com/esploro-group/regulus/issues/17) — retention and erasure research (GDPR erasure vs long regulatory retention).

## Out of scope

The same boundary as [Security architecture → Out of
scope](security-architecture.md#out-of-scope): cloud IAM misconfiguration,
host compromise, supply-chain attacks, insiders with legitimate database
access, OS/kernel CVEs, side channels, and DDoS/availability. The loopback
binding and the bearer token protect the control plane on a single host;
cross-host transport security is the network layer's job — see
[Production hardening](production-hardening.md).

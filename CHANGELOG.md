# Changelog

All notable changes to Regulus land here. Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
versioning follows [SemVer](https://semver.org/spec/v2.0.0.html). Until `1.0.0`, the
API may change between minor versions.

## [Unreleased]

### Added

- **Breaking:** A2A verification keys are bound to the tenants they may assert.
  `HttpMessageSignatureSigner` now requires a `KeyBindingPolicy`, and `verify()` rejects a key with
  no binding or a tenant (or, if restricted, identity adapter) outside it. `KeyBinding.anyTenant()`
  is the explicit opt-in for all tenants (#134).
- **RFC 9421 signing and verification for cross-org A2A calls.** `HttpMessageSignatureSigner`
  now implements `sign()` and `verify()` with Ed25519 keys from a `KeyProvider` (JCA
  `PrivateKey`/`PublicKey` handles via the new `Ed25519` helper in `regulus-ai-identity`). The
  signature base covers `@method`, `@target-uri`, `content-digest`, `regulus-tenant`,
  `regulus-correlation-id`, `regulus-identity-adapter` and a base64url `regulus-identity` snapshot
  of the caller's `Identity`, so the verifier rebuilds the caller's principal, claims and
  provenance. `sign()` emits `Signature-Input`, `Signature` and the covered `Regulus-*` headers;
  `verify()` checks the Ed25519 signature, rebuilds the `Identity`, validates the body against
  `Content-Digest`, rejects timestamps outside the replay window and nonces seen within it, and
  returns the caller's `Identity` for `IdentityHolder`. Tested with an RFC 9421 Appendix B.2.6
  Ed25519 test vector and round-trip/tamper/replay cases (#22).
- Audit events record how the caller was authenticated: `metadata.identity_adapter` and `metadata.principal_type`, read from the new ADK session-state keys `regulus.identity.adapter` and `regulus.principal_type` (`RegulusState.IDENTITY_ADAPTER`, `RegulusState.PRINCIPAL_TYPE`). The ADK policy context exposes them under the same names `PolicyContextBridge` already uses. `principal_type` accepts `HUMAN`, `SERVICE` or `AGENT` in any case (stored upper-cased) and treats anything else as unknown. Both keys are omitted when unknown, so older audit records are unchanged and still verify (#142).
- Docs: a STRIDE threat model for the reference deployment and a data-handling page, with real control statuses and linked gaps (#71).
- CI: a `dependency-scan` job scans the resolved runtime classpath of every shipped module with OSV-Scanner (`./gradlew osvLockfile` writes it to `build/osv/`), fails on a high or critical finding, and uploads the findings as the `osv-scan-report` artefact. Suppressions live only in `config/osv-scanner.toml`, each with a reason and an `effectiveUntil` date (#63).
- Gradle dependency verification: `gradle/verification-metadata.xml` holds SHA-256 checksums for every artefact the build resolves, so a tampered or swapped jar fails the build. `CONTRIBUTING.md` explains how to refresh it after a dependency bump (#63).
- Docs: registering an autoxgb model in regulus and choosing its risk tier (#220).
- Go ADK adapter (`adapters/go`): `regulusadk.NewPlugin` enforces the Regulus controls through ADK Go lifecycle callbacks against `regulus-server`, with fail-closed checks, session-state mapping, an offline example agent, a `go-adapter` CI job and audit-chain verification (#92)
- One shared catalogue for built-in PII patterns (`PiiCatalogue` in `regulus-ai-privacy`), used by the ADK privacy plugin, `PiiPatternFilter` and the LangChain4j guardrails: HMRC NIM39110 NINO rules, consistent sort-code separators, case-insensitive NINO/postcode, IBAN MOD 97-10, NHS modulus-11 and Luhn card checks now agree across components (#47).
- Python adapter: `regulus_adk.pydantic_ai.RegulusCapability`, a Pydantic AI capability that sends each run, model request, model response and tool call to regulus-server for PII redaction, policy, the kill switch and the audit chain, mapping `require_confirmation` onto Pydantic AI's deferred tool approval and failing closed (optional `pydantic-ai` extra) (#340)
- `GatewayRegionResolver` in `regulus-ai-policy` reads a LiteLLM-compatible gateway's `/model/info` and works out which regions each model name can be routed to. A model passes only if every deployment behind it is in an allowed region. It is not yet consulted by the ADK or Python paths (part of #265).
- With `regulus.ai.safety.data-residency.gateway.url` set, `DataResidencyEnforcer.checkModel(modelName)` checks a gateway model before you call it and writes each decision to the audit trail. The safety starter now depends on `regulus-ai-observability` (part of #265).
- The Python adapter can check gateway model regions: pass `RegulusPlugin(gateway=GatewayRegionResolver(...))` and a model call is blocked unless every deployment behind the model name is in an allowed region. Each decision is audited (part of #265).
- Add request correlation IDs to the ADK Spring Boot starter. Validate inbound
  `X-Request-Id` and `traceparent` headers, generate a UUID when needed, return
  the ID in the response and propagate it to the MDC and audit events while
  preserving existing invocation IDs (#69).

- regulus-ai-langchain4j: LangChain4j input and output guardrails that apply regulus PII redaction to user messages and model answers (#277)
- Policy language and `/v1/check`: a `tool` check accepts an optional `args` object, exposed to rules as `when.args.<name>` (nested arguments use dotted names, e.g. `args.order.total`). Numeric conditions `gt`, `gte`, `lt`, `lte` and `between` compare with `BigDecimal`; a missing or non-numeric argument fails closed with `block` and code `numeric_condition_invalid` (the reason names the argument but never its value). Argument values are never written to the audit log. The ADK policy plugin passes the tool callback's arguments automatically (#258).
- Kill-switch changes are sealed onto the audit chain: `KILL_SWITCH_ACTIVATED`, `KILL_SWITCH_DEACTIVATE_REQUESTED`, `KILL_SWITCH_DEACTIVATED` and `KILL_SWITCH_CONFIRM_REJECTED` (outcome `BLOCKED`), with scope, operator, reason and caller. The `regulus-server` kill-switch responses, including the `409` for a refused confirmation, now carry the event's `audit` reference. In Java, use `RegulusControlPlane.activateKillSwitch`, `requestKillSwitchDeactivation` and `confirmKillSwitchDeactivation` to get the same events (#257).
- With `--policy`, `regulus-server` prints a combined `policy-digest` at start-up and records it as `details.policy_digest` on every audited decision, next to `profile`, so the hash chain covers which policy files made each decision. Java users can set the same field with `RegulusPlugins.Builder.policyDigest(...)` or `new AuditTrail(sink, policyDigest)` (#259).
- `regulus-server serve --policy <file|dir>` (repeatable) loads your own policy-language rules, using the same loader as `regulus policy test`. They are tried before the profiles' built-in rules, so they can block a `/v1/check` the profiles allow or require confirmation for it. Each loaded file is printed at start-up with its SHA-256, and an invalid file, a missing path or a duplicate rule id stops start-up with exit code 2 and the parse error (#259).
- Evidence import: `BondfoundryAuditImporter` reads bondfoundry's audit export into `GrcEvidenceEnvelope` records,
  keeping its FINOS AIGF control ids (one envelope per control). It re-checks bondfoundry's per-tenant hash chain first
  and refuses the whole file, naming the line and row, if any row does not verify (#215).
- Add [opt-in JMH benchmarks](platform/benchmarks/README.md) for audit chain append, redaction and policy evaluation (#36).
- **API keys are stored as hashes, scoped and attributable.** `regulus.ai.security.api-key.keys` takes entries with an `id`, the key's `sha256` digest, `scopes` and an optional `expires-at`; the presented key is hashed and compared in constant time, expired keys are rejected, and a key without the scope a path needs (`scope-rules`, defaults `mcp:invoke`, `a2a:invoke`, `admin`) gets 403. The key id, never the key, is set in the MDC (`authSubject`, `apiKeyId`), and `AuditLogger` fills it into audit events that name no user (`userId`, `metadata.apiKeyId`). An `ApiKeyResolver` bean can replace the default store. The rate limiter buckets API-key callers by key id. **Deprecated:** the plaintext `valid-keys` list still works (ids `legacy-<n>`, `admin` scope) and logs a warning at start-up; move each key to a `keys` entry with its SHA-256 digest (#67).
- Model registry: `RegllmEvalReader` reads a `regllm eval --json` report into per-task and `overall` `ValidationCheck`s, with optional decimal thresholds and the raw report kept under `results.get("regllm")`; it never sets the overall validation status (#255).
- Evidence import: `RegulogProofImporter` reads regulog proof records into `GrcEvidenceEnvelope` records (#216).
- Evidence import: `RegulogProofImporter` reads mpl `mpl.interaction` records into evidence and, given a sealed audit chain export, links each verified record to the `TOOL_EXECUTION` event carrying its `record_sha256`. A record whose hash does not verify, an unverified chain, a missing link and an ambiguous link each become a finding on the envelope instead of an error or a dropped record (#412).
- Evidence import: `ClosegateEcsImporter` reads closegate's audit export (ECS JSON Lines) into `GrcEvidenceEnvelope` records (#214).
- **Breaking for plugin users:** the Python adapter's `google-adk` dependency is now the optional `adk` extra
  (`pip install 'regulus-adk[adk]'`); installing without it gives `RegulusClient` alone
  (only `httpx`), and `RegulusPlugin` is imported lazily, raising an `ImportError` that
  names the extra when ADK is absent (#260).
- **Rejected audit events can be dead-lettered without storing their payload.**
  A rejected audit event is now logged at `ERROR` naming the field and its limit and
  notified to every registered `RejectionHandler`; auto-configuration registers any
  `RejectionHandler` bean on the `AuditLogger`. The new `DatabaseRejectionHandler` writes
  rejected events to `audit_dead_letters`, created by migration
  `V004__create_audit_dead_letters.sql`, storing only identifiers, the failed check
  (`error_class`, `error_message`) and `event_hash`, the SHA-256 of the canonical event
  JSON, never the event contents (#46).
- **Dead-lettered audit events are counted and logged.**
  `DatabaseRejectionHandler` increments the `regulus.audit.dead_lettered` counter for each event
  saved to `audit_dead_letters`, only after the `INSERT` succeeds; the metric is enabled by
  passing a `MeterRegistry` to `DatabaseRejectionHandler` (the two-argument constructor still
  works and does not count). Each dead-lettered event also logs a `WARN` with its `eventId`
  and reason (#46).
- `regulus-server serve --kill-switch-store <file>` keeps kill-switch state in a JSON file (`FileKillSwitchStore`, written atomically), so an active switch and a pending deactivation request survive a restart and lifting the switch still needs a second operator. An unreadable store stops the server from starting; the start-up line names the store, and the server warns when the state is in memory only (#256).
- The privacy plugin now redacts PII in tool results before they go back to the model: every string value in a `functionResponse` part, nested maps and lists included, with the same token numbering as the text parts and the counts on the same `decision.model` audit event. Function-call arguments are left alone. The Python adapter does the same through `POST /v1/check` (#94).

- Kill-switch scopes are validated client-side before any request is sent: `global` or `app:`/`tenant:`/`agent:` with a non-blank name, with a `ValueError` naming the accepted forms instead of a confusing 404/400 from the server (#187).
- Model inventory: `AutoxgbInventoryReader` reads an autoxgb inventory record into a `ModelRegistryEntry` (#218).
- `regulus-server serve --model-inventory <file>` registers models from autoxgb inventory records; the tier still comes from `--model-tier` (#219).
- **Durable audit hash chain in Postgres.** Audit integrity is now persisted and verifiable
  from storage. `SealedAuditEvent` carries `chainId` and each writer (process or replica)
  appends its own chain; `HashChainAuditChain` resumes from the last committed `ChainHead`
  after a restart (`ChainHeadStore`, implemented by `DatabaseAuditSink` from `audit_events`)
  instead of restarting at genesis and colliding across replicas, and
  `regulus.ai.observability.audit.integrity.chain-id` makes the chain id stable across
  restarts. `DatabaseAuditSink.writeSealed` stores the chain identity, position, previous
  and event hashes, signature columns and the canonical event JSON that was hashed (`id` is
  now the event's `eventId`), and is scoped by `tenant_id` and `jurisdiction`; migration
  `V003__audit_events_chain.sql` adds the columns, a unique `(chain_id, chain_index)`
  constraint, a completeness check and an append-only trigger rejecting `UPDATE` and
  `DELETE` on `audit_events`. `KafkaAuditSink.writeSealed` publishes the sealed wrapper
  as the record value, repeats chain fields as headers and keys by `chainId` so a chain
  stays in one partition. `regulus audit verify` now also accepts `--jdbc-url` /
  `--db-user` / `--db-password` (`REGULUS_DB_PASSWORD`) / `--chain-id` to verify the
  chain straight from `audit_events`, and groups JSONL lines by chain id so a file may
  hold several chains. See `docs/decisions/ADR-015-durable-audit-chain.md` (#31).
- **A policy language for Regulus guards.** New module `regulus-ai-policy-language` (pure
  Java, SnakeYAML only) defines a small strict YAML policy format (`apiVersion:
  regulus.esploro.io/v1`, `kind: PolicySet`, ordered `spec.rules`) whose rules match a call's
  tenant, jurisdiction, purpose, target (`model`/`tool` by kind and id), identity claims and
  attributes, and decide `allow`, `block` or `require_confirmation` with a code, reason and
  cited regulation clause. Conditions accept a value, a list (any-of) or `{absent: true}`;
  the first matching rule decides and no match allows; unknown keys, duplicate YAML keys,
  duplicate rule ids and missing required fields fail with the document location. The three
  built-in guards (`purpose-binding`, `automated-decisions-safeguards`,
  `vulnerable-customer-handling`) are now shipped rules (`policies/builtin-policy.yaml`) bound
  to the active profile's clause per mechanism, and `PolicyDecider.fromPolicySet(PolicySet)`
  evaluates any set against a `PolicyContext` (`PolicyDecision.RequireConfirmation` now
  carries the clause citation; `PolicyContextBridge` exposes `regulus.principal_type` and
  `regulus.claims.<name>`). The CLI gains `regulus policy test <rules> <fixtures>` (per-fixture
  PASS/FAIL, exit 0 pass / 1 fail / 2 invalid input) and the Gradle task
  `regulusPolicyCompile` validates every declared `policySources` path, failing the build with
  the file and problem. See `docs/decisions/ADR-014-policy-language.md` (#37).
- **Reliable GRC evidence delivery.** `regulus-ai-grc-adapters` gains a delivery layer between the
  governance plugin and the adapters: `ReliableEvidenceDelivery` writes each envelope to a durable
  file outbox (`FileEvidenceOutbox`, fsynced temp file + atomic move) before the first attempt and
  removes it only after the receiver answers 2xx; an entry with an attempt in progress is skipped
  by other threads and an attempt re-checks `EvidenceOutbox.isPending` before sending, so neither
  an overlapping drain tick nor a drain working from a stale listing can send the same evidence
  twice; transient failures (transport error, 429, 5xx) are retried with
  exponential backoff capped per `RetryPolicy`, honouring `Retry-After`; permanent failures (other
  4xx) or entries that reach the cap move to a dead-letter state. The four HTTP adapters now throw
  a typed `GrcDeliveryException` (status, `Retry-After`, retry verdict) instead of one opaque
  exception, through a shared `VendorHttp` exchange. In the Spring Boot ADK starter,
  `regulus.grc.outbox-dir` wraps every configured adapter in reliable delivery and a drain thread,
  and the dead-letter handler raises a `grc-evidence-dead-lettered` audit event on the `AuditSink`
  (`GrcDeadLetterAudit`). The vendor adapters are marked experimental in the GRC docs until their
  endpoints are verified against live tenants; WireMock contract tests cover success, 400/401, 429
  and 5xx for each (#33).
- **GRC adapters send an `Idempotency-Key`.** Each HTTP adapter sends the envelope's `eventId` as
  an `Idempotency-Key` header on the shared `VendorHttp` exchange. A GRC receiver that supports
  idempotency keys collapses an at-least-once re-delivery on its own; a vendor that ignores
  unknown headers is unaffected, and the docs keep the de-duplicate-on-`eventId` guidance for
  those receivers (#116).
- **The Regulus controls run inside ADK.** Policy, privacy, audit, kill switch, model risk, data
  residency and the identity-expiry guard implement ADK callbacks (#4). `RegulusPlugins` builds
  them in a fixed order (audit, kill switch, identity expiry, residency, policy, model risk,
  privacy); each control records its decision on the audit plugin, so blocked calls are audited.
  A block is a refusal the model or user sees, citing the clause; a required confirmation on a
  tool uses ADK `ToolConfirmation`; the kill switch also ends the invocation. Callers pass their
  purpose code, tenant, region, token expiry and policy attributes in ADK session state
  (`RegulusState`). `RegulusControlsInRunnerTest` runs every control in a real `Runner`.
- Audit events are sealed on the SHA-256 hash chain as they are written; the new `jsonl` sink
  (`AuditSink.jsonl`, `regulus.adk.audit.sink: jsonl`) writes a file `regulus audit verify` checks.
  Calls to models missing from the registry are recorded (`model_unregistered`).
- The Spring Boot starter creates an ADK `Runner` with the plugins registered when the application
  defines a `BaseAgent` bean and no `Runner`; the session service's `location` is the deployment
  region, and a location outside the residency allowlist stops start-up.
- `examples/adk-quickstart` is a working agent that runs offline with a stub model.
- `regulus-server` (`platform/server/regulus-server`): the controls and the audit chain over a
  local HTTP API (OpenAPI 3.1), for ADK agents in other languages. Built as a fat jar; not
  published. See ADR-013.
- `adapters/python` (`regulus-adk`): a `google-adk` 2.x plugin that calls `regulus-server` and
  fails closed, with an offline example agent. Not on PyPI yet.
- GRC and API-key secrets are masked as `******` in `/actuator/configprops` and `/actuator/env`
  whatever the endpoint's `show-values` setting, and never appear in logs or exception messages.
  The masking is a `SanitizingFunction` in each Spring Boot starter, keyed on the property name
  so it covers values supplied as environment variables or mounted files
  (`spring.config.import=configtree:`). The secret properties and the three supported sources
  (mounted files, environment variables, a Spring Cloud secret manager) are listed under
  [Secrets](documentation/docs/reference/configuration.md#secrets) (#66).
- A runnable `examples/audit-chain/` with a valid hash-chained audit trail and a tampered copy, so `regulus audit verify` can be tried without writing Java; a test checks both files and the example is linked from the CLI reference (#30).
- Successful control checks can optionally be recorded as hash-chained `ALLOWED` audit events.
  Disabled by default; enable with `--audit-allows` on `serve` or
  `RegulusPlugins.Builder.auditAllows(true)` (#263).
- `KillSwitchStore.status(scope)` reports who activated a kill switch, why and when (`KillSwitchStatus`). `InMemoryKillSwitchStore` and `FileKillSwitchStore` fill it in, and the file store now records the activation time in its state file; files saved before this still open and report an unknown time (#87).
- Kill-switch operator authorisation: `RegulusPlugins.Builder.killSwitchOperators((operator, scope) -> boolean)` decides who may activate, request the lifting of, or confirm the lifting of a scope (the default allows everyone). A refused change is not applied and is sealed on the audit chain as the new `KILL_SWITCH_UNAUTHORISED` event (outcome `BLOCKED`). In Java it throws `RegulusControlPlane.KillSwitchNotAuthorised`; `/v1/kill-switch/...` answers `403` with the event's `audit` reference and never repeats the operator (#87).
- The audit chain's canonical form and hash are written down in `reference/audit-chain.md`: field order, string, number and timestamp encoding, and the four ways today's bytes differ from RFC 8785. Test vectors (`audit-chain/vectors.json`) are checked by `AuditChainVectorsTest` (#261).
- `tools/verify.py` is a reference verifier for the audit chain in Python, standard library only. It rebuilds each event's canonical bytes from the written form and checks the chain, with the same exit codes as `regulus audit verify`. CI runs it on the chain the server writes and on an edited copy, which it must reject (#261).

### Changed

- Guava, which Google ADK brings in through `google-auth-library`, is raised from `33.5.0-jre` to `33.7.2-jre` by a constraint in the Regulus BOM, which fixes CVE-2026-102554. Its OSV baseline entry is removed (#427).
- Jackson 3 (`tools.jackson`), which Google ADK brings in through the MCP SDK, is raised from `3.0.3` to `3.1.7`: the Regulus BOM constrains `jackson-core`, `jackson-databind` and `jackson-dataformat-yaml`, with the floor set once as `jackson3MinVersion` in `gradle.properties`. Modules that use the Spring dependency-management plugin now resolve `jackson-annotations` `2.21` instead of the Spring Boot BOM's `2.17.1`, which Jackson 3 cannot load, so ADK MCP toolsets (`McpToolset`, `McpTool`) work in Regulus modules. A new `jackson3Floor` task, part of `./gradlew check`, fails if any shipped module resolves a lower Jackson 3 or `jackson-annotations`. The two OSV baseline entries for Jackson 3 alone are removed (#426).
- **Breaking for callers using LangChain4j types directly:** `regulus-ai-llm` and the Regulus BOM now use LangChain4j `1.25.0` instead of `0.35.0` (beta-line BOM artifacts such as `langchain4j-spring-boot-starter`, `langchain4j-vertex-ai-gemini` and `langchain4j-embeddings` use `1.25.0-beta35`), so `regulus-ai-llm` and `regulus-ai-langchain4j` can share one classpath. The `LlmClient` API itself is unchanged, but code that relied on transitive LangChain4j types must migrate `ChatLanguageModel` → `ChatModel`, `StreamingChatLanguageModel` → `StreamingChatModel`, `Response<AiMessage>` → `ChatResponse` (`aiMessage()`), `StreamingResponseHandler<AiMessage>` → `StreamingChatResponseHandler` (`onPartialResponse`, `onCompleteResponse`), and `dev.langchain4j.model.vertexai.*` → `dev.langchain4j.model.vertexai.gemini.*`. Token counts are now nullable `Integer`s and are treated as zero when absent (#366).
- Reduce redaction latency and allocation by reusing the PII filter buffer, skipping unnecessary email searches in ADK and precompiling the account number date check (#350).
- The JSON-lines audit sink (`AuditSink.jsonl`, `regulus-server --audit-file`) continues the existing hash chain
  after a restart instead of renaming the file and starting a new chain at the genesis hash, so
  `regulus audit verify` checks the whole history as one chain and a removed segment no longer goes unnoticed.
  If the file's last line is cut off or is not a sealed event, the sink refuses to open rather than starting
  a new chain over it (#262).
- `regulus-ai-observability` no longer puts Spring on the runtime classpath of non-Spring consumers (#236).
- `regulus-ai-observability` no longer leaks Spring Boot, Actuator and AOP to consumers as `api` dependencies; they are now `implementation` details, so a plain Google ADK app using only the audit and tiering pieces stays framework-free (#88).
- **`regulus audit verify --db-password` now prompts interactively without echoing.** Passing
  `--db-password` with no value reads the password from the terminal without echoing (or from
  stdin when no console is attached) so it does not leak into shell history, process listings
  or CI logs. `REGULUS_DB_PASSWORD` remains the recommended non-interactive option for scripts
  and CI (#176).
- **Unregistered models are now blocked.** A model missing from the registry is refused with code
  `model_unregistered` (fail closed) instead of being allowed at the least restrictive tier; the
  refusal is still written to the audit trail. `#86`.
- Google ADK (Java) moves from 1.2.0 to 2.0.0. The version is set once, as `adkVersion` in
  `gradle.properties`, and the BOM, the examples, the CLI scaffold (`--adk-version` default) and
  the Gradle plugin's `adkVersion` default all read it. The `Plugin` callback signatures Regulus
  uses are the same in 1.16.0 and 2.0.0; 1.16.0 already has `onRunErrorCallback`, the only
  addition since 1.2.0 (#10).
- The nightly ADK job reads versions from `maven-metadata.xml` instead of the search index (which
  still reported 1.4.0), and builds and tests against the newest 1.x and the newest release (#9).
- Workflows use the Node 24 majors of `checkout`, `setup-java`, `cache`, `setup-python` and
  `github-script`.

### Removed

- **Unused persistence audit retention setting.** `regulus.ai.persistence.audit.retention-days`
  (default 365) never deleted or archived anything, and with `audit_events` now append-only
  it could not be enforced by deleting rows. The property is removed; the
  [durable audit chain guide](documentation/docs/advanced/durable-audit-chain.md#retention)
  describes how to retain and retire audit data by archiving whole chains and treating
  retention periods as storage partitions (#171).
- **Built-in guard precedence follows the rule file.** When several built-in guards match one
  call, the first rule in `policies/builtin-policy.yaml` now decides, not the order of the
  profile's controls. A call missing its purpose code is therefore blocked with
  `missing_purpose` even when it is also flagged `vulnerable_customer` under a profile that
  lists vulnerable-customer handling first; it previously got `require_confirmation` (#37).
- **Empty pipeline DSL stubs.** `platform/dsl/regulus-ai-dsl-yaml` and
  `platform/dsl/regulus-ai-dsl-kotlin` declared parsers without an implementation; they are
  removed from the build, the BOM and the docs, and `documentation/docs/advanced/dsl-configuration.md`
  is replaced by `advanced/policy-language.md`, which documents the policy language that is
  actually implemented (#37).
- **Breaking:** the deprecated `group.esploro.regulus.adk.plugins.PolicyContext` record and
  `PolicyContextBridge.toAdkPlugin(...)`. `PolicyDecider.decide(...)` and `DefaultPolicyEngine`
  now take `group.esploro.regulus.policy.model.PolicyContext`; the target of a call is carried in
  the `PolicyDecider.TARGET_KIND` and `PolicyDecider.TARGET_ID` attributes. Build the context
  from an `Identity` with `PolicyContextBridge.toPolicyModel(...)`. `regulus-ai-identity-bridge`
  no longer depends on `regulus-ai-adk-plugins` (#13).
- Every module declares `junit-platform-launcher` as `testRuntimeOnly`, clearing the Gradle 9
  deprecation about implicit test-framework loading (#13).

### Fixed
- `regulus audit verify` reports a chain file line that is just `null` as `failed to parse line N: not a sealed audit event`, instead of as an I/O error (#401).
- Python adapter: the quickstart example's install line names the `[adk]` extra that the example needs (#398).
- `regulus doctor` reports a project file that is not valid UTF-8 as a failed check and exits 1, instead of printing a stack trace (#403).

- `regulus-server` answers `400 bad_request` for a kill-switch scope other than `global`, `app:<name>`, `tenant:<name>` or `agent:<name>`, instead of storing and auditing a switch such as `Global` or `tenant-acme` that never stops a call (#394).
- Python adapter: the Pydantic AI capability now sends the `agent` phase check and records `agent.start` in `before_run`, matching the ADK plugin.
- Python adapter: the Pydantic AI capability now sends tool arguments to `/v1/check` as `args`, so `when.args.<name>` rules evaluate Pydantic AI tool calls instead of failing closed with `numeric_condition_invalid`. The `tool.call` audit event still records argument names only.
- `regulus-adk` (Python): `RegulusClient.check()` accepts a keyword-only `args` mapping and `before_tool_callback` forwards `tool_args` to `/v1/check`, so rules matching `when.args.<name>` evaluate Python tool calls properly while `after_tool_callback` continues to audit argument names only (#395).
- `RateLimiter` keeps the time a partial token has earned when it refills, so a client sending slightly faster than the limit gets the configured rate instead of far fewer requests and extra HTTP 429s from `RateLimitFilter` (#371).
- **`regulus policy test` no longer silently converts unquoted fixture values.** Identifier fields and claim values reject unquoted YAML 1.1 booleans and numbers with a quoting hint, as the policy loader does since #172, so `NO` no longer becomes `false` and `010` no longer becomes `8`. Attributes accept only `true`/`false` and reject numbers with a leading zero (#377).
- `InMemoryModelRegistry` lower-cases the name with `Locale.ROOT` when generating a model ID, so `CREDIT RISK` no longer becomes `cred-t-r-sk-...` on a Turkish-locale JVM (#370).

- `TOKEN` redaction upper-cases the field type with `Locale.ROOT`, so `[TOKEN:EMAIL]` no longer becomes `[TOKEN:EMAİL]` on a Turkish-locale JVM (#369).
- `CostCalculator` and `TokenCounter` match model names with `Locale.ROOT`, so `GPT-4o-MINI` is priced on a Turkish-locale JVM; `calculate` rejects a null `TokenUsage` and negative token counts with `IllegalArgumentException` instead of pricing them silently (#334).
- `ResilientLlmClient` matches retryable error messages against a `Locale.ROOT` lower-cased copy, so `TIMEOUT`, `CONNECTION` and `RATE LIMIT` errors are still retried on a Turkish-locale JVM (#368).
- `FileEvidenceOutbox.pending()`/`deadLetters()` no longer throw when an entry is delivered or dead-lettered concurrently with the listing; the vanished entry is silently skipped (#313).
- `regulus.ai.llm.resilience.preset` is matched with `Locale.ROOT`, so `FINANCIAL` or `High-Throughput` work on a Turkish-locale JVM, and an unknown preset now logs a warning instead of silently using the default settings (#346).
- `McpPromptManager.executePrompt` reports a missing required argument when the arguments are `null` or the value is `null`, instead of failing with a `NullPointerException` (#296).
- `iso20022_validate` lower-cases the message type with `Locale.ROOT`, so `PAIN.001` and `PAIN.002` are recognised under a Turkish default locale.
Quickstart now leads with the offline ADK demo plus `audit verify`, and `regulus init` materialises a complete Gradle wrapper (scripts, jar and properties) so the scaffold runs with only JDK 21 — no local Gradle or wrapper copy needed (#339).
- `PolicyContextHolder.getContext()` no longer binds a context to the thread when none is set: it returns a new empty context, `hasContext()` stays false, and values set on that object are not seen by later calls on the same thread. Bind a context with `withContext`, or with `setContext` and `clear()` in a `finally` block.
- `ResidencyPolicy` copies `allowedRegions` into an unmodifiable set and rejects a null set, a null region or a null `crossBorderTransfer`, so changing the set passed in, or the set returned by `allowedRegions()`, cannot change a policy, including a composed one.
- The privacy auto-configuration reads `regulus.ai.privacy.redact[].replacement` with `Locale.ROOT`, so a lower-case value such as `fixed` parses the same under any default locale; a missing value means `MASK`.
- Docs: the custom policy guards page now shows the real `PolicyGuard` interface (`evaluate` returning `PolicyResult`, higher `getPriority()` first) instead of a reactive API that does not exist, and its business-hours example is compiled by a test.
- `PolicyEnforcer.enforceAny` reports a policy name that is not registered as an `UNKNOWN_POLICY` violation, like `enforce`, and a call without any names as `NO_POLICIES`, instead of denying with an empty list of violations (#345).
- The A2A server and streaming controllers report task status with `Locale.ROOT`, so a server on a Turkish-locale JVM sends `running`, `pending` and `failed` instead of `runnıng`, `pendıng` and `faıled` (#344).
- Quickstart `build` now succeeds on machines without Docker: `AuditVerifyDatabaseTest` is skipped when Docker is unavailable via `@Testcontainers(disabledWithoutDocker = true)`, and still runs in CI where Docker is present (#338).
- `LlmRouter` with the `ROUND_ROBIN` strategy no longer throws `ArrayIndexOutOfBoundsException` once its call counter wraps past `Integer.MAX_VALUE` (#292).
- `EventCompactionPolicy` rejects null or negative retention windows and a summary retention shorter than full retention, and its Javadoc now says summary retention is counted from the event (#322).
- GRC adapters: a custom `fieldMappings` entry for `complianceProfileId` or `regulationClause` now reaches the vendor row instead of being dropped (#321).
- `ComplianceProfiles.byId` and `GovernanceFrameworks.byId` reject a null id with an `IllegalArgumentException` instead of a `NullPointerException`, and list the known ids in sorted order (#320).
- `PrivacyFilterChain.filter` no longer throws a `NullPointerException` when the metadata has no collection timestamp (the key is omitted from the result metadata, matching `retentionExpiry`), and rejects null metadata with a clear message before any filter runs (#319).
- Compliance profiles: `CompositeComplianceProfile` (and `ComplianceProfiles.compose`) now rejects with an `IllegalArgumentException` a composition whose residency-restricted profiles share no allowed region, naming each profile's regions. Previously the empty intersection was returned as an empty allowlist, which means unrestricted. Profiles with an empty allowlist still do not narrow the result, and every composition of the ten shipped profiles is unchanged.
- Governance starter: `@Governed` attributes now take effect. Each `requireLei` / `requirePurposeCode` / `requireConsent` flag that is on demands the matching attribute (non-blank LEI, non-blank purpose code, consent granted and not withdrawn) and a call without it is a violation; built-in guards whose flag is off are ignored; `policies()` are enforced by name and an unregistered name is a violation. The context comes from a `PolicyContext` argument, else `PolicyContextHolder`, else an empty context, so a call with no context fails the checks it demands instead of running against a placeholder. Violations block in enforce mode and are audited in audit-only mode.

- Kill switch: `KillSwitchManager.refreshState()` now resets the global switch to inactive and removes scoped switches that are no longer present in the state provider, while keeping the current state when loading fails (#312).

- Model performance alerts now show the previous recorded status. Recoveries are audited and repeated readings of the same status no longer create duplicate alerts (#310).

- Model registry: missing deployment or performance details no longer prevent audit entries, and invalid registrations and missing performance statuses are rejected before saving (#311).

- `InMemoryModelRegistry.getAuditHistory` now returns an unmodifiable snapshot copy (`List.copyOf`) so callers cannot mutate the internal audit trail (#309).

- **Build and CI:** `regulus-ai-bom` now constrains every published library (`regulus-ai-llm`, `regulus-ai-model-registry`, `regulus-ai-persistence`), with a comment explaining the Gradle plugin exclusion; CI publishes to `mavenLocal()`, checks for empty container artefacts, and compiles a project scaffolded by the freshly built CLI (#6).
- `HttpA2aClient` reports a `rejected` or unrecognised A2A task status as `FAILED` instead of `PENDING`, so callers no longer poll a finished task forever (#295).
- `JsonPathRedactionFilter` applies rules whose paths contain array index (`[0]`) or `[*]` segments, including nested combinations such as `$.accounts[*].holders[*].iban`, and rejects paths it cannot parse when it is constructed instead of matching nothing.
- `PurposeCodePolicyGuard` upper-cases purpose codes with `Locale.ROOT`, so lower-case codes such as `legitimate_interest` are no longer rejected under a Turkish default locale.
- `RiskScoringTool` upper-cases sender and receiver country codes with `Locale.ROOT`, so lower-case codes such as `ir` (high-risk) and `im` (medium-risk) are still scored under a Turkish default locale (#287).
- The ADK privacy plugin redacts an NHS Number whose digit groups are separated by a tab or
  newline, not only by spaces.
- `RateLimiter` rejects a zero or negative `requestsPerSecond` or `burstCapacity` at construction with a named parameter, instead of throwing `/ by zero` from `getResetTime` or blocking every client (#282).
- `RuleBasedPromptInjectionDetector` no longer flags words containing "dan" (such as "guidance") as a DAN jailbreak, and matches case-insensitively without the default locale, so upper-case injections are caught under a Turkish locale (#281).
- `LeiPolicyGuard` verifies the ISO 7064 MOD 97-10 check digits of an LEI in addition to its shape, so a mistyped LEI is denied as `INVALID_LEI_FORMAT` (#275).
- `TokenCounter` uses jtokkit `countTokensOrdinary` in `countTokens` and `countChatTokens`, so prompts mentioning special-token strings such as `<|endoftext|>` are counted as ordinary text instead of throwing (#274).
- `RetryPolicy` rejects a `NaN` multiplier (which made every retry after the first wait zero time) and null backoff durations at construction with a named parameter (#273).
- `PiiPatternFilter` applies the BIC country-code check and the compact-date check already used by the ADK privacy plugin, so ordinary capitalised words and `yyyyMMdd` dates are no longer redacted (#110, #111, #269).
- scripts/check_relative_links.py tracks the opening fence character and length, so a four-backtick fence containing a three-backtick line no longer flips the checker into skipping real links that follow it (#270).
- iso20022_validate checks BICs in <BICFI> elements, so current pacs.008 and pain.001 messages no longer skip BIC validation (#249).
- scripts/check_relative_links.py checks links with single-quoted or parenthesised titles and reference-style link definitions (#233).
- risk_score rejects a negative amount instead of scoring it as low risk (#250).
- The relative-link checker no longer reports Markdown links written inside inline code as broken (#244).
- The Java adapter reads an identity expiry stored as a ZonedDateTime or OffsetDateTime as that instant instead of treating it as expired, matching the Python adapter (#242).
- The Python adapter's `RegulusClient` rejects a base URL with a non-numeric or out-of-range port when it is created, naming `base_url` or `REGULUS_SERVER_URL`, instead of failing later (#239).
- scripts/check_relative_links.py skips hidden folders such as .venv, and node_modules and build output, so it passes locally after the Python adapter quickstart (#232).
- Python adapter: an unknown decision value from the server fails closed as control_plane_unreachable instead of a refusal with no control or code (#234).
- The Spring filter and ADK plugin now check the country-specific length and checksum before redacting an IBAN. Words after the IBAN are kept (#53).
- The policy language now rejects unquoted YAML 1.1 booleans and numbers in identifier fields (`tenant`, `jurisdiction`, `purpose`, `target.kind`, `target.id`, claim values) with a message naming the location and the exact spelling, e.g. `rules[0].when.jurisdiction: NO was read as a boolean; quote it ("NO")`. `jurisdiction: NO` no longer silently becomes `false` (and `[SE, NO]` no longer becomes `[SE, false]`). Attributes still accept `true`/`false` but reject other YAML boolean spellings (`yes`, `no`, `on`, `off`) and numbers with a leading zero (`010`). Attribute numbers are canonicalised to the adapters' spelling (`1.50` / `1e3` / `+5` / `1_000` become `1.5` / `1000.0` / `5` / `1000`) so policy values keep matching (#172).
- check_relative_links.py skips links inside ~~~ fenced code blocks, not only backtick fences (#213).
- check_relative_links.py resolves links that start with / against the repository root, not the filesystem root (#212).
- `regulus init` rejects invalid `--package` values with exit code 2 before creating project files (#190).
- `regulus audit verify` now uses picocli's `out` and `err` writers for all command output. The "no events found" message is written to stderr instead of stdout, allowing output to be captured correctly in tests and keeping error messages separate from normal output (#209).
- **Audit events are validated before sealing.** An event the database would reject (such as one missing a required field or with a value longer than its column) was previously sealed into the hash chain before validation, leaving a gap in the chain when the write failed. `AuditLogger` now rejects invalid events before sealing, checking the required fields and the field lengths defined in `AuditLimits` without truncating values. The rejected event is logged with its event id for now (#46).
- **`DatabaseAuditSink.getFailedCount()` counts only events that are lost.**
  Events re-queued after a transient database failure (connection, timeout or lock) are no
  longer counted as failed. The count now covers events rejected permanently, events dropped
  because the queue was full when re-queueing, and events still queued when `close()` returns;
  the last two are also logged at `WARN` with their number (#46).
- The Python adapter's `RegulusClient` rejects a base URL that is not `http://` or `https://` when it is created, instead of blocking every call as "control plane unreachable" (#208).
- The Python adapter's `RegulusClient.record()` and kill-switch methods raise `RegulusUnavailableError` when the server answers 200 with JSON that is not an object, as `health()` already does (#205).
- `regulus policy test` rejects two fixtures with the same name in one file, so every PASS/FAIL line names exactly one fixture (#204).
- `regulus doctor` now writes every line through picocli's `out` writer, so the output can be captured in tests and redirected by the Gradle task (#200).
- The Python adapter's `Decision.from_json()` now raises `TypeError` when `decision` is not a string, when `control`, `code`, `reason`, `clause`, or `message` is neither a string nor `None`, or when `audit` is neither a mapping nor `None` (so `check()` fails closed), and `RegulusClient.health()` now raises `RegulusUnavailableError` (`Could not read health: unexpected response`) when `/v1/health` returns valid JSON that is not an object (#198).
- `regulus init` now writes messages through picocli's `out`/`err` writers (and `Scaffold.create(req, out, err)`, falling back to `System.out`/`System.err` when called directly) instead of printing directly to global streams (#195).
- The Python adapter now converts plain context fields (`regulus.purpose_code`,
  `regulus.subject_id`, `regulus.tenant_id`, and `regulus.region`) with the same scalar
  formatting as policy attributes (`bool` as `"true"` / `"false"` and `float` via Java's
  `Double.toString` spelling) instead of `str()`, matching Java's `RegulusState` (#168).
- `regulus init` now rejects agent names that are blank, `.` or `..`, or contain characters outside `[A-Za-z0-9._-]` (such as `/`, `\` or `:`), exiting 2 without creating files instead of resolving paths outside `--dir` (#194).
- Both adapters now drop non-scalar policy attributes (anything other than string, boolean,
  integer, float, or `Decimal` / Java `Number`, such as lists, dicts/maps, and datetimes) with
  a warning naming the key and its type, instead of sending adapter-specific `str()` /
  `String.valueOf()` spellings that do not match across Python and Java (#178).
- `regulus audit verify` now names the first broken event (`chainIndex` and reason: index gap, chain-id mismatch, previous-hash mismatch or event-hash mismatch) instead of a bare "chain integrity broken", via the new `HashChainAuditChain.firstFailure()`. An empty or whitespace-only file, or a database with no events, now reports `no events found` and exits 2 instead of reporting `OK (0 events)` (#25).
- The Python adapter now rejects explicit timeout values that are zero, negative, non-finite, boolean, or non-numeric, matching the existing environment-variable validation (#165).
- The Python adapter's kill-switch calls now raise `RegulusUnavailableError` naming the action and scope, such as `Could not activate kill switch app:bank: unreadable response`, when the server answers 200 with a body that is not JSON, instead of a bare `json.JSONDecodeError`. HTTP error statuses still raise `httpx.HTTPStatusError` (#182).

- The Python adapter's `RegulusPlugin.after_model_callback()` now calls `_end_invocation()`
  when a `model_output` check returns a `halt` decision (kill switch), matching
  `before_model_callback` and the Java plugins so the invocation ends instead of continuing to
  subsequent tools or turns (#163).
- The Python adapter now treats compact dates, space-separated timestamps and times without
  seconds in `regulus.identity.expires_at` as expired, matching Java. It sends valid expiries
  in UTC and preserves up to nine fractional digits in timestamp strings (#160).
- The Python adapter's `RegulusClient.record()` raises `RegulusUnavailableError` when the control
  plane answers 200 with a body that is not JSON, such as a proxy error page or a truncated
  response, instead of letting `json.JSONDecodeError` escape. `health()` does the same for an
  unreadable 200 answer (#158).
- Both adapters drop a policy attribute whose name is blank (`regulus.attr.` or
  `regulus.attr. `) instead of sending an empty or blank attribute name to the server (#152).
- The Python adapter sends a `bool` policy attribute as `"true"` / `"false"`, as Java does, instead of
  Python's `"True"` / `"False"`. Before, a Python agent that set `vulnerable_customer` or
  `automated_legal_effect` to `True` lost those controls, because the policy engine compares against
  `"true"`. Blank attribute values are now dropped, as in Java (#145).
- The starter no longer fails to start when no `GovernanceFramework` bean is defined.
- The CLI and generated projects use the Regulus version from the CLI JAR manifest (#7).

- The `eu-ai-act` profile keeps raw audit events for 184 days, up from 180, so that it covers the six-calendar-month minimum in Art. 19(1) and Art. 26(6) of Regulation (EU) 2024/1689 (#27).

- `iso20022_validate` now checks IBAN country-specific lengths
  and MOD 97-10 check digits, fixing false positives and rejection
  of valid 32- and 33-character IBANs (#40).
- `risk_score` and `iso20022_validate` now accept numeric and boolean
  strings where applicable and report invalid arguments by name and
  expected type instead of exposing Java cast errors (#45).
- `risk_score` and `iso20022_validate` treat explicit JSON `null` as a
  missing argument, so optional fields use their defaults instead of
  producing type errors. Null required fields report the same required-argument
  errors as missing fields, and other invalid types remain rejected (#56).
- The `card-number` PII rule only redacts numbers that pass the Luhn check, so
  epoch-millisecond timestamps and long references are no longer masked as
  cards (#52).
- `InMemoryModelRegistry.getLatestVersion` and `getVersionsByName` now order versions numerically, so `1.10.0` is newer than `1.9.0` (#293).
- `GovernanceInterceptor` removes the correlation id it created from the MDC when the governed method returns or throws, so a later request on the same thread no longer reuses it. A correlation id that was already set is left alone (#314).
- `Claims.hasRole` and `Claims.hasPurpose` return `false` for a null argument instead of throwing, and a null entry in a claims set or map is rejected with a message that names the field (#333).
- `RedactionResult` treats null redacted fields or metadata as empty and keeps unmodifiable copies, so a custom privacy filter can no longer make `PrivacyFilterChain` throw a `NullPointerException` (#335).
- ADK plugins: the `decision` written to the audit trail and to tool refusals is lower-cased with `Locale.ROOT`, so a confirmation decision is recorded as `require_confirmation` under a Turkish default locale too (#332).

### Changed

- **Moved to Esploro.** The repository is now `esploro-group/regulus`. The Maven
  groupId, Java packages and Gradle plugin id move from `com.neullabs` to
  `group.esploro` (for example `group.esploro.regulus.compliance.ComplianceProfiles`
  and plugin id `group.esploro.compliance`). Nothing had been published under
  `com.neullabs`, so no artefact coordinates change for users of the v0.2.1 CLI jar.
  Docs move to `docs.esploro.group/regulus/` and the site to `regulus.esploro.group`
  (neither is live yet; see #11).

### Fixed

- `regulus doctor` also accepts `src/main/resources/application.yml` (Spring Boot reads both
  extensions) and names the file it found; `application.yaml` still wins when both exist.

### Documentation

- README and docs now state what works today and what does not: the ADK plugins do
  not yet override ADK callbacks (#4), RFC 9421 A2A signing (#22) and per-event
  audit signatures (#23) are not implemented, and nothing is on Maven Central yet.
  New `documentation/docs/status.md` page; the quickstart now uses the build-from-source
  and `publishToMavenLocal` route (#5, #6).
- README, `install.sh`, the CLI and the scaffold template link to the docs on GitHub
  until the docs site is deployed (#11).

## [0.2.1] — 2026-05-26

Patch release fixing two CI-breakers discovered after the `v0.2.0` merge.

### Fixed

- `risk_score` reports invalid currency codes and missing FX rates instead of treating unrecognised amounts as GBP (#43).
- **CLI audit verify** — `SealedAuditEvent` contains `Optional<String>` for the
  per-event signature slot; Jackson needs `jackson-datatype-jdk8` to
  (de)serialize it. Added the dependency to `regulus-cli` and
  `regulus-ai-observability`, and registered `Jdk8Module` in
  `AuditVerifyCommand` and its test.
- **OIDC starter test compilation** — `OidcIdentityEndToEndTest` called
  `assertThat(Object).contains(...)` on a map value; AssertJ has no such
  overload. Cast the value to `String` before the chain.

## [0.2.0] — 2026-05-23

The **enterprise security plane** release. Regulus now ships a canonical
identity model that OIDC, SAML, mTLS, and service-account JWTs plug into
as adapters; tamper-evident audit chains with an offline verifier; RFC
9421 HTTP Message Signing for cross-org A2A calls; and identity-backed
dual control. One substrate, regulator-shaped from the inbound JWT all
the way to the GRC sink.

### Added — Canonical identity plane

- **`regulus-ai-identity`** — new leaf module (zero Spring, zero AOP)
  with the canonical primitive every internal path consumes:
  - `Principal(id, displayName, type {HUMAN, SERVICE, AGENT})`
  - `Claims(tenantId, jurisdiction, purposeCodes, roles, lawfulBases, extensions)`
  - `Identity(principal, claims, Provenance(adapterId, mintedAt, tokenExpiry, tokenIssuer))`
  - `IdentityAdapter` SPI + `RequestContext` + `AuthenticationException`
  - `IdentityHolder` thread-local for request-scoped propagation
  - `KeyProvider` + `SigningKey` / `VerificationKey` sealed handles
    (shared with A2A signing and audit integrity)
- **`regulus-ai-identity-bridge`** — `PolicyContextBridge` derives both
  legacy `PolicyContext` shapes (`policy.model` + `adk.plugins`) from an
  `Identity`. Single chokepoint so the rest of the codebase reads one
  source of truth.
- **`regulus-ai-identity-oidc-spring-boot-starter`** — reference OIDC
  adapter. Maps Spring Security `JwtAuthenticationToken` → `Identity`
  (`sub`, `regulus.tenant` w/ `tid` fallback, `regulus.jurisdiction`,
  `regulus.purpose`, `regulus.lawful_basis`, `scope` ∪ `roles` ∪
  `realm_access.roles`, pass-through extensions). `OidcSecurityContextFilter`
  binds the Identity to `IdentityHolder` per request. Spring Security is
  `compileOnly` — non-OIDC tenants don't pay for it.

### Added — A2A request signing (RFC 9421)

- **`com.neullabs.regulus.adk.a2a.signing`** package: `A2ARequestSigner`
  SPI, `A2AEnvelope`, `SignedEnvelope`, `VerifiedCaller`,
  `SignatureException`.
- **`HttpMessageSignatureSigner`** — RFC 9421 skeleton with Ed25519
  over canonicalised `@method`, `@target-uri`, `content-digest`,
  `regulus-tenant`, `regulus-correlation-id`, `regulus-identity-adapter`.
  Replay protection: nonce + 5-minute timestamp window (configurable).
  The actual canonicalisation/sign body is the next milestone — the SPI
  contract is locked.
- `RegulusRemoteA2AAgent` and `RegulusAgentExecutor` now take
  `Optional<A2ARequestSigner>` instead of an unimplemented boolean
  `signRequests` flag. The inbound verification filter places the
  verified caller's `Identity` into `IdentityHolder` before any policy
  guard runs.

### Added — Opt-in audit integrity

- **`audit.integrity`** package in `regulus-ai-observability`:
  `AuditChain` SPI, `SealedAuditEvent(event, chainIndex,
  previousEventHash, eventHash, signature, keyId)`, default
  `HashChainAuditChain` (SHA-256 over canonical JSON with sorted map
  keys; thread-safe atomic-ref to the previous hash). Per-event
  signature slot ready for the `KeyProvider` integration.
- `AuditLogger` accepts an optional `AuditChain`; when present, every
  event is sealed before sink fan-out. `AuditSink` gains a default
  `writeSealed(SealedAuditEvent)` so existing sinks keep working
  unchanged. The default logging sink writes the sealed wrapper so the
  log line itself is the verifiable record.
- `ObservabilityProperties.AuditConfig.IntegrityConfig` —
  `regulus.ai.observability.audit.integrity.enabled` and `keyId`.
- Auto-configuration registers the `AuditChain` bean when the flag is
  set and wires it into the existing `AuditLogger` bean.

### Added — Identity-backed kill-switch authorization

- **`killswitch.authz`** package: `KillSwitchAuthorizer` SPI +
  `RoleBasedKillSwitchAuthorizer` with canonical default roles
  (`regulus.killswitch.requester`, `.approver`, `.emergency`) and
  constructor for tenant-configurable names.
- `DualControlKillSwitch` gains `Identity` overloads for
  `requestGlobalActivation` and `approve`. Approver-distinctness is now
  enforced on `Principal.id`, not on opaque strings — same human under
  two typed display names cannot defeat 4-eyes. The String overloads
  remain functional but are `@Deprecated`.

### Added — Token expiry enforcement

- **`RegulusIdentityExpiryGuard`** — ADK `BasePlugin` (BeforeModel),
  registered first in the chain. Reads `IdentityHolder`; returns
  `PolicyDecision.Block` with code `regulus.identity.token_expired` when
  `Provenance.tokenExpiry` is past. Absent-Identity is permitted so
  non-policy callers (audit-log enrichment reading historical Identity)
  are not broken. Injectable `Clock` for tests.

### Added — CLI: `regulus audit verify`

- `regulus audit verify <chain.jsonl>` — auditor-facing offline
  verifier. Parses a JSONL file of `SealedAuditEvent` records and
  validates contiguous chain indexes, predecessor hashes, and
  recomputed event hashes. Exit codes: `0` intact, `1` tampered, `2`
  I/O / parse error. Pulls in `regulus-ai-observability` with Spring
  transitives excluded to keep the shadow jar small.

### Added — Documentation

- **`concepts/security-model.md`** — narrative-first entrance ramp on
  Regulus' canonical identity primitive, adapter pattern, trust
  boundaries, and what Regulus refuses to do. Cites GDPR Art. 5(1)(b),
  Art. 30, EU AI Act Art. 12 for the regulatory anchor.
- **`advanced/security-architecture.md`** — full threat model, identity
  contract with field-by-field regulatory-anchor table, `IdentityAdapter`
  SPI walkthrough with SAML adapter example, OIDC claim-mapping table,
  Mermaid trust-boundary diagram (Caller → Spring Boot → ADK runtime →
  Plugins → {External IdP, GRC sinks, Remote A2A}), A2A signing scheme,
  audit integrity construction, kill-switch authorization, failure-modes
  table, out-of-scope list.
- New top-level **Advanced** nav section in `mkdocs.yml` (also rescues
  four previously-orphaned `advanced/*.md` files: custom-policy-guards,
  custom-privacy-filters, dsl-configuration, production-hardening).
- Cross-references added on `concepts/audit-trails.md`,
  `concepts/dual-control.md`, `concepts/controller-processor-deployer.md`,
  `concepts/index.md`, `advanced/production-hardening.md`,
  `guides/integration/a2a-protocol.md`, `compliance/eu/eu-ai-act.md`
  (Art. 12 + Art. 15).

### Added — Enterprise messaging across the funnel

- **README** auditor JSON sample now shows `tenant_id`, `jurisdiction`,
  `identity_adapter`, `chain_index`, `prev_event_hash`, `event_hash`.
  New "Built for regulated enterprises" section covers SSO out-of-the-box,
  multi-tenant + multi-jurisdiction, tamper-evident audit, signed
  cross-org A2A, identity-backed dual control, threat-model link. ADK
  seam table gains the inbound HTTP / Spring SecurityContext row and the
  `RegulusIdentityExpiryGuard`. "Choose your path" gains a
  security-architect / enterprise-IT row.
- **`why-regulus.md`** leads its "What Google ADK leaves to you" list
  with the enterprise identity plane; A2A bullet mentions RFC 9421.
- **`show-me.md`** explains the JWT → Identity → PolicyContext flow on
  the inbound side and surfaces the new audit-event fields.
- **`docs/index.md`** cost-table adds three new lines (SSO → identity
  model, audit chain + offline verifier, RFC 9421 A2A signing) and the
  enterprise-IT audience row.

### Changed

- **Breaking — A2A constructors.** `RegulusRemoteA2AAgent` and
  `RegulusAgentExecutor` now take `Optional<A2ARequestSigner>` (or
  the no-signer convenience constructor) instead of the previous
  unimplemented `boolean signRequests` flag. Migration: replace
  `new RegulusRemoteA2AAgent(endpoint, sink, false)` with
  `new RegulusRemoteA2AAgent(endpoint, sink)`; replace `..., true`
  with `..., signer` where `signer` is your `A2ARequestSigner`.
- **`Jurisdiction` enum moved.** `com.neullabs.regulus.compliance.Jurisdiction`
  has been migrated to `com.neullabs.regulus.identity.Jurisdiction`.
  All ten shipped compliance profiles + `CompositeComplianceProfile`
  + `ComplianceProfile.jurisdiction()` updated. The compliance module
  now depends on `regulus-ai-identity`. Callers using the old import
  must update; no other behavioural change.
- **`com.neullabs.regulus.adk.plugins.PolicyContext` is now `@Deprecated`.**
  New code should build a `com.neullabs.regulus.policy.model.PolicyContext`
  from an `Identity` via `PolicyContextBridge`. The deprecated record
  remains functional through 0.2.x.

### Tests

- 33 new test methods across 9 test files: identity holder + expiry
  + claim-copy defensive, bridge mapping (both PolicyContext shapes),
  A2A signer stub round-trip, audit chain append/tamper/reorder/empty,
  kill-switch role gating + custom role names, expiry-guard
  absent/live/null-expiry/expired paths, OIDC claim mapping with
  missing-claim rejection + realm_access merge + extensions
  pass-through, CLI `audit verify` exit codes, end-to-end JWT →
  Identity → PolicyContext.

### Known limitations

- `HttpMessageSignatureSigner.sign()` / `.verify()` throw
  `UnsupportedOperationException` / `SignatureException` until the
  next milestone — the SPI surface and replay-protection plumbing are
  stable; the canonicalisation + Ed25519 body lands separately.
- Per-event audit signature population through `KeyProvider` is wired
  but not finalised. The chain's hash integrity is complete and
  verifiable today; per-event signatures are the next step.
- `RegulusIdentityExpiryGuard` is not yet auto-wired into
  `RegulusAdkAutoConfiguration` alongside the other plugins —
  callers must register it explicitly until the broader plugin
  auto-config refresh.
- A full Spring Boot integration test with an embedded OAuth2
  resource server is on the next-milestone list; the included
  end-to-end test exercises the JWT → Identity → PolicyContext path
  without booting a Spring context.

## [0.1.0] — 2026-05-14

First complete public release. Where Google ADK ends, regulated builds begin.

### Added — ADK extension surface

- **6 ADK `BasePlugin`s** in `platform/core/regulus-ai-adk-plugins`:
  `RegulusPolicyPlugin`, `RegulusPrivacyPlugin`, `RegulusAuditPlugin`,
  `RegulusKillSwitchPlugin`, `RegulusModelRiskPlugin`, `RegulusDataResidencyPlugin`.
- **6 ADK service extensions** in `platform/core/regulus-ai-adk-services`:
  `RegulusVertexAiSessionService`, `RegulusFirestoreSessionService`,
  `RegulusFirestoreMemoryService`, `RegulusGcsArtifactService`,
  `RegulusRetentionEventCompactor`, `RegulusComplianceBaseComputer`.
- **A2A envelope** (`regulus-ai-adk-a2a`): `RegulusAgentExecutor` wraps inbound
  JSON-RPC; `RegulusRemoteA2AAgent` wraps outbound. HMAC-signed cross-org variant.
- **Optional Spring Boot starter** (`regulus-ai-adk-spring-boot-starter`)
  auto-wires the plugin suite from `regulus.adk.*` YAML.

### Added — Compliance regulations

10 shipped `ComplianceProfile`s in `regulus-ai-compliance`, each with
retention windows, residency policy, and audit schema derived from the
regulation: `eu-ai-act`, `gdpr`, `uk-gdpr`, `dora`, `nis2`, `fca-sysc`,
`pra-ss1-23`, `pra-ss2-21`, `nhs-dspt`, `ehds`.
`CompositeComplianceProfile` picks the *stricter* setting when profiles
disagree (longest retention, smallest residency allowlist intersection,
strongest immutability).

### Added — Governance frameworks

`platform/core/regulus-ai-governance` introduces `GovernanceFramework` as a
distinct concept from `ComplianceProfile` (voluntary vs mandatory). Six
shipped implementations:

- `NistAiRmfFramework` — AI RMF 1.0 (GOVERN/MAP/MEASURE/MANAGE).
- `NistAiRmfGenAiProfile` — AI 600-1 GenAI Profile (12 GAI risks).
- `NistAiRmfAgentInteropProfile` — provisional, Q4 2026 planned NIST profile.
- `Iso42001Framework` — AIMS with Annex A inventory + `StatementOfApplicability` generator.
- `Iso23894Framework` — AI risk management.
- `Iso23053Framework` — AI/ML system framework.

`GovernanceProgramState` tracks per-control implementation status and
produces gap analyses; `StatementOfApplicability` generates the artefact
ISO 42001 certification requires.

### Added — GRC integration

`platform/core/regulus-ai-grc-adapters` introduces `GrcEvidenceAdapter` and a
canonical `GrcEvidenceEnvelope`. Six adapters:

- `ServiceNowIrmAdapter` — control-evidence table with OAuth2 or basic auth.
- `OneTrustAiGovernanceAdapter` — AI Governance module evidence intake.
- `MetricStreamAdapter` — tenant-bound mini-app intake.
- `WebhookAdapter` — generic HMAC-SHA256 signed JSON.
- `StdoutAdapter` — development.
- `KafkaAdapter` — placeholder for the Spring Kafka-backed implementation.

Each vendor adapter exposes `fieldMappings` for tenant-customised schemas.
`AdapterHealthCheck` is fail-loud at startup (consistent with ADR-008).

New ADK plugin `RegulusGovernanceEvidencePlugin` fans audit events into
configured adapters per framework binding.

### Added — CLI + Gradle plugin

- **`regulus-cli`** (`platform/cli/regulus-cli`): Picocli-based fat jar.
  `regulus init <name>` scaffolds a working ADK + Regulus project in 12
  files. `regulus doctor` sanity-checks an existing project.
- **Gradle plugin `com.neullabs.compliance`** with:
  `regulusComplianceScan` (fails build if no profile declared),
  `regulusPolicyCompile`, `regulusComplianceMatrix` (renders the matrix),
  `regulusAdkDoctor`, `initRegulusAgent` (wraps the CLI's `Scaffold`).

### Added — Documentation

~55 MkDocs pages anchored on the regtech-explainer template (ADR-009):

- 4 funnel pages: `Why Regulus`, `Show me — the diff`, `Install the CLI`,
  CLI reference.
- 11 Concepts pages (regtech intro, AI governance intro, GRC intro,
  frameworks-vs-regulations, EU/UK landscape, controller/processor/deployer,
  risk tiers, audit trails, data residency, dual control, glossary).
- 10 regulation pages (5 EU + 5 UK), each with the 12-section template and
  a Framework Mapping callout linking to NIST/ISO control IDs.
- 6 plugin pages + 7 service pages.
- 14 Governance section pages (frameworks, three-lines-of-defence, GRC
  adapters, evidence schema, program operating model).
- Coverage matrix with NIST AI RMF + ISO 42001 columns; auto-generated
  from `ComplianceProfile.controls()` + `GovernanceFramework.bindings()`.
- 3 codelab-shaped example READMEs.
- 12 ADRs (5 from launch + 7 added in 0.1.0).

### Added — Distribution

- Root `build.gradle.kts` wires `gradle-nexus-publish-plugin` 2.0.0 + per-
  module `maven-publish` + `signing`.
- `gradle.properties` declares the version property; `regulusVersion`
  override via CI.
- `.github/workflows/release.yml` runs Sonatype OSSRH publish, Gradle
  Plugin Portal publish, and Jib push to GHCR on `v*` tag.
- `install.sh` at repo root: curl-piped installer for the CLI fat jar.
  `curl -fsSL https://raw.githubusercontent.com/esploro-group/regulus/main/install.sh | sh`

### Repository conventions

- License: MIT.
- Domains: docs at `docs.neullabs.com`, marketing at `regulus.neullabs.com`,
  installer served natively from `raw.githubusercontent.com`.
- ADRs: 12 in `docs/decisions/`; ADR-006 supersedes ADR-004 (LangChain4j
  demoted to alternative runtime, not removed).
- Editorial standard: ADR-009 fixes the 12-section regtech-explainer
  template for every compliance / plugin / framework page.

### Tests

~40 smoke test classes added across the new modules — construction
correctness, binding integrity, residency validation, scaffold output,
HMAC signing, kill-switch dual-control. JUnit 5 + AssertJ; ADK runtime
required only for the plugin classes themselves (CI exercises them
against the real ADK jar).

### CI + release plumbing

- `.github/workflows/ci.yml` builds + tests on every PR and `main` push.
- `.github/workflows/release.yml` split into Tier 1 (always — GitHub
  Release + CLI jar) and Tier 3 (gated on secrets — Sonatype + Plugin
  Portal). Tier 2 (GHCR) is `continue-on-error` until the first-push
  package permissions are wired.
- `.github/workflows/nightly-adk.yml` resolves latest ADK 1.x at 03:17
  UTC daily, builds against it, files an `adk-drift` issue on
  regression.
- `regulus.adkVersion` Gradle property (default `1.2.0`) honoured by
  the BOM and example builds; `-PadkVersion=...` overrides for the
  nightly job.

### Known limitations

- ADK 1.2.0 must be resolvable from Maven Central for `./gradlew build`
  to succeed on a fresh checkout. The nightly workflow surfaces drift.
- The `RegulusGovernanceEvidencePlugin`'s adapter dispatch path is unit-
  covered for serialisation + HMAC; not exercised against live vendor
  sandboxes. Field-mapping defaults reflect documented surfaces; tenant
  schemas vary.
- The NIST AI RMF Agent Interoperability Profile (`nist-ai-rmf-agent-interop`)
  uses provisional control IDs from NIST's April 2026 concept note. Final
  IDs land when NIST publishes (target Q4 2026).
- Maven Central publication requires Sonatype OSSRH namespace verification
  for `com.neullabs` — a one-time admin task tracked outside this release.
- `docs.neullabs.com` and `regulus.neullabs.com` DNS not yet live. Manual
  jar download path documented in `getting-started/install-cli.md` works
  meanwhile.

### Migration

Greenfield release. Users coming from the LangChain4j-only path (the
demoted `regulus-ai-llm` module): see
[Reference → Migration from LangChain4j](https://docs.neullabs.com/reference/migration-langchain4j/).

[Unreleased]: https://github.com/esploro-group/regulus/compare/v0.2.1...HEAD
[0.2.1]: https://github.com/esploro-group/regulus/releases/tag/v0.2.1
[0.2.0]: https://github.com/esploro-group/regulus/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/esploro-group/regulus/releases/tag/v0.1.0

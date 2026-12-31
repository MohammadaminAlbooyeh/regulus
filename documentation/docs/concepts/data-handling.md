# Data handling

What data Regulus touches, where it is held, how long it is kept, and which
fields can hold personal data — checked against the code paths named in each
section. For how the system is attacked and defended, see the
[Threat model](../advanced/threat-model.md).

## Summary table

| Data category | Where it is held | How long it is kept | What gets redacted | Fields that can hold personal data |
|---|---|---|---|---|
| Prompts and model responses (`texts`) | In memory for the duration of one check; never persisted by Regulus | Not retained | PII patterns below, in the `model` and `model_output` phases | Whatever the caller sends |
| Tool arguments and tool results | In memory; the `tool` phase does not accept `texts` | Not retained | Nothing yet ([#411](https://github.com/esploro-group/regulus/issues/411), [#416](https://github.com/esploro-group/regulus/issues/416)) | Tool arguments themselves |
| Redacted PII output | Replaces `texts` in the check reply; redaction counts go to the audit event | Not retained | Source of the counts | None — only pattern counts |
| Identity claims (`Identity`, `Claims`) | `IdentityHolder` (ThreadLocal) in the agent JVM; selected fields on the audit event | Life of the request; the audit copy follows audit retention (below) | Not redacted | `Principal.id`, `Principal.displayName`, `Claims.extensions`, audit `user_id` |
| Call context (`CallContext`) | Session state mapped by `RegulusState`; copied into the audit event | ADK session lifetime; the audit copy follows audit retention | Not redacted | `app_name`, `agent_name`, `session_id`, `invocation_id`, identity fields, attributes |
| Audit events | JSONL file, Kafka topic, PostgreSQL `audit_events`, or a GRC system | Retention policy below | Not redacted — the event records decisions and counts, not text | See [Audit event fields](#audit-event-fields) |
| Kill-switch state | In memory, or a JSON state file (`FileKillSwitchStore`) | Until deactivated; the file survives restarts | Not redacted | `activatedBy` / requesting operator names, activation reason |
| Model registry entries | In memory (`ModelRegistry`), loaded from flags or an autoxgb inventory JSON | Process lifetime | Not redacted | `accountable_owner`, `approver` (from the inventory's ownership fields) |
| Server credentials | `REGULUS_SERVER_TOKEN` environment variable | Process lifetime | Never logged (tested: `TestTokenNeverLogged`) | The token itself |
| GRC evidence | Outbound to ServiceNow IRM, OneTrust, MetricStream, a webhook, Kafka or stdout | Owned by the receiving system | Whatever the audit event carries | Inherits audit-event fields |

## Where each category lives

### Prompts and model responses

`POST /v1/check` accepts `texts` only in the `model` and `model_output`
phases. The server redacts them through the privacy plugin
(`Redactor` / `PiiPatternFilter` in `regulus-ai-privacy`), returns the
redacted strings in the same order and length, and records only the per-pattern
redaction counts. The plain text is never written to a file, topic or table by
Regulus itself; the caller's own storage of prompts and responses is outside
this page.

### Audit events

Every non-allow control decision is sealed into a `SealedAuditEvent` hash
chain and delivered to the configured sinks:

- `JsonlAuditSink` — a JSON-lines file (the default `regulus-audit.jsonl`),
  verified offline with `regulus audit verify`.
- `KafkaAuditSink` — an append-only topic (compaction off), retention set per
  active profile; see the [audit retention runbook](../operations/audit-retention-runbook.md).
- `DatabaseAuditSink` — the `audit_events` table
  (`platform/core/regulus-ai-persistence/src/main/resources/db/migration/V001__create_audit_events.sql`),
  append-only by trigger.
- GRC adapters — ServiceNow IRM, OneTrust, MetricStream, webhook, Kafka,
  stdout; unit-tested paths, not live vendor APIs.

### Kill-switch state

`RegulusKillSwitchPlugin` keeps state in a `KillSwitchStore`. Without a store
file the state is in memory and a restart clears every switch (the server
prints a warning). With `--kill-switch-store <file>` the JSON state file
records, per scope: whether the switch is active, the activating operator, the
activation reason, timestamps, and a pending deactivation request with its
requesting operator. Confirming operator must differ from the requester.

### Model registry

`ModelRegistry` entries live in memory. `--model-inventory <file>` loads an
autoxgb inventory record through `AutoxgbInventoryReader`, which copies the
record's `accountable_owner` and `approver` into the entry's ownership fields
and keeps the raw inventory JSON under `metadata.autoxgb`. Those two fields
are names supplied by the institution.

## Redaction

The built-in pattern catalogue (`PiiCatalogue` in `regulus-ai-privacy`) is the
single source used by the ADK privacy plugin, `PiiPatternFilter` and the
LangChain4j guardrails:

| Pattern | Field type | Validator | Mask |
|---|---|---|---|
| `iban` | BANK_ACCOUNT | IBAN MOD 97-10 | `[IBAN:redacted]` |
| `uk-nino` | NATIONAL_ID | HMRC NIM39110 rules | `[NINO:redacted]` |
| `uk-sort-code` | BANK_IDENTIFIER | — | `[SORT:**-**-**]` |
| `uk-account-number` | BANK_ACCOUNT | UK account number convention | `[ACCT:********]` |
| `card-number` | PAYMENT_CARD | Luhn | `[CARD:****-****-****-****]` |
| `nhs-number` | NATIONAL_ID | modulus-11 | `[NHS_NUMBER:redacted]` |
| `uk-phone` | PHONE | — | `[PHONE:redacted]` |
| `email` | EMAIL | — | `[EMAIL:redacted]` |
| `uk-postcode` | ADDRESS | — | `[POST:redacted]` |
| `dob-dmy` | DATE_OF_BIRTH | — | `[DOB:**/**/****]` |
| `bic-swift` | BANK_IDENTIFIER | BIC format | `[BIC:redacted]` |

Redaction applies to `texts` in the `model` and `model_output` phases. The
`tool` phase runs policy but does not redact; a redaction-only phase for tool
arguments and results is proposed in
[#411](https://github.com/esploro-group/regulus/issues/411), and stored
records (for example call transcripts) are the subject of
[#416](https://github.com/esploro-group/regulus/issues/416).

## Audit event fields

The audit event body (`AuditEvent` in `regulus-ai-observability`) carries:
`eventId`, `type`, `timestamp`, `correlationId`, `userId`, `agentId`,
`operation`, `resource`, `outcome`, `message`, `details`, `metadata`. The
decision body records the decision, context metadata and policy digest — never
tool arguments or transcript text.

The PostgreSQL table adds storage-oriented columns. Those that can hold
personal data:

| Column | Personal-data risk |
|---|---|
| `user_id` | The caller's user id |
| `agent_id`, `model_id`, `tool_name` | Identifiers; personal only if the deployment names agents after people |
| `input_summary`, `output_summary` | Summary text — deployment-controlled; keep summaries free of raw prompts |
| `metadata_json` | Free-form metadata — deployment-controlled |
| `source_ip` | An IP address, personal data in many deployments |
| `user_agent` | Client user-agent string |
| `lei`, `purpose_code` | Organisational identifiers, not personal |

The server path records kill-switch callers under the fixed label
`shared_bearer_token` rather than an individual name
(`ControlPlaneHttpServer.KILL_SWITCH_CALLER`).

## Retention

Retention windows are configured per profile as
`EventCompactionPolicy(fullEventRetention, summaryRetention, erasureSupported)`
in `platform/core/regulus-ai-compliance`; the composite profile takes the
longest window across active profiles. `RegulusRetentionEventCompactor` drops
events past the summary window and summarises events past the raw window; the
[runbook](../operations/audit-retention-runbook.md) describes operating it.

| Profile | Full event retention | Summary retention | Subject erasure |
|---|---|---|---|
| (no profile — `unconstrained`) | 90 days | 365 days | Yes |
| EU AI Act | 184 days | 5 years | Yes |
| GDPR | 1 year | 2 years | Yes |
| UK GDPR | 1 year | 2 years | Yes |
| NIS2 | 2 years | 5 years | Yes |
| DORA | 5 years | 7 years | Yes |
| FCA SYSC | 5 years | 7 years | No |
| PRA SS1/23 | 5 years | 7 years | No |
| PRA SS2/21 | 5 years | 7 years | No |
| NHS DSPT | 8 years | 25 years | No |
| EHDS | 10 years | 30 years | Yes |

Known gap: profile-driven retention is applied by the compactor, not yet to
events already persisted in `audit_events`; see
[#17](https://github.com/esploro-group/regulus/issues/17) for the retention
and erasure research question.

## Logging

Regulus's own components log operational lines (sink registration, provider
names, server startup) rather than user data. One component logs transaction
data at `INFO` today: `RiskScoringTool` records the transaction id, amount and
currency of each scored transaction
(`platform/starters/regulus-ai-agents-spring-boot-starter/.../tools/RiskScoringTool.java`).
Treat that log stream as containing transaction metadata until it is lowered
to debug or removed; see the follow-up issue on INFO-level transaction logging.

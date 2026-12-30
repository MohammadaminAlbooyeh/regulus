# Control-plane API (`v1`)

The Regulus control plane is an HTTP API for running the Java Regulus
controls from an ADK agent in **any language**. `regulus-server serve` runs
the kill switch, identity-expiry check, data-residency check, policy engine,
model-risk tiering, PII redaction and the hash-chained audit trail behind
this API. Language adapters (for example
[Python](../getting-started/other-languages.md)) call it from their ADK
plugin callbacks, so every language gets the same decisions and one audit
chain.

The machine-readable contract is the OpenAPI 3.1 document at
`platform/server/regulus-server/src/main/resources/openapi.yaml`, also served
by the running server at `GET /v1/openapi.yaml`. This page is a human-readable
summary of that document; the OpenAPI file is authoritative.

## Contents

- [Base URL and authentication](#base-url-and-authentication)
- [Fail-closed rule for adapters](#fail-closed-rule-for-adapters)
- [Endpoints](#endpoints)
- [`CallContext`](#callcontext)
- [Calling from a service that is not an ADK agent](#calling-from-a-service-that-is-not-an-adk-agent)
- [Error codes](#error-codes)

## Base URL and authentication

Default base URL: `http://127.0.0.1:8787`.

All JSON uses `snake_case`. When a token is configured (`--token` or
`REGULUS_SERVER_TOKEN`), every endpoint except `/v1/health` and
`/v1/openapi.yaml` requires:

```
Authorization: Bearer <token>
```

## Fail-closed rule for adapters

**Adapters must fail closed.** If the server cannot be reached, or answers
with anything other than `200`, treat the call as blocked. A `200` response
does not itself mean the call is allowed — inspect `decision` in the body
(see below). Network errors, timeouts, `4xx`/`5xx` and malformed bodies all
mean "do not run the model/tool".

## Endpoints

### `GET /v1/health`

Liveness and the controls the server runs, in order. No authentication.

Returns `200` with `Health`:

| Field | Type | Meaning |
|---|---|---|
| `status` | string | Always `"ok"` when the server is up. |
| `version` | string | Server version. |
| `profile` | string | The composed compliance profile id. |
| `controls` | string[] | Control names, in the order they run. |

### `GET /v1/openapi.yaml`

This document, as `application/yaml`. No authentication.

### `POST /v1/check`

Run the controls for one step of an agent run. This is the primary endpoint.
The first control that does not allow the call wins, and the decision is
recorded on the audit chain.

Request body (`CheckRequest`):

| Field | Type | Required | Meaning |
|---|---|---|---|
| `phase` | enum | yes | One of `run`, `agent`, `model`, `tool`, `model_output`. |
| `context` | `CallContext` | yes | Who is calling and why (see below). |
| `target` | string | no | Model id (`model`, `model_output`), tool name (`tool`) or agent name (`agent`). |
| `texts` | string[] | no | Text parts to redact (`model`, `model_output`). |
| `confirmation` | enum | no | `none` (default), `confirmed` or `declined`; for `tool`, the human's answer to an earlier `require_confirmation`. |

Controls run per phase:

| Phase | Controls |
|---|---|
| `run` | kill switch |
| `agent` | kill switch, data residency |
| `model` | kill switch, identity expiry, policy, model risk, PII redaction of `texts` |
| `tool` | kill switch, identity expiry, policy (with confirmation) |
| `model_output` | PII redaction of `texts` |

For `model` and `model_output`, send every text part in `texts`; when the
decision is `allow`, replace the parts with the returned `texts` (same order
and length).

Response `200` with `CheckResponse`:

| Field | Type | Meaning |
|---|---|---|
| `decision` | enum | `allow`, `block`, `require_confirmation` or `halt`. |
| `control` | string | The control that decided, e.g. `regulus-policy`. |
| `code` | string | Stable reason code, e.g. `missing_purpose`. |
| `reason`, `clause`, `message` | string | Human-readable reason, regulation clause, and refusal text to show the model/user when not allowed. |
| `texts` | string[] | Redacted text parts (when applicable). |
| `redactions` | object | Redaction counts by pattern name. |
| `audit` | `AuditRef` | Where the decision sits on the audit chain. |

Decision semantics:

- `allow` — proceed; for text phases, use the returned `texts`.
- `block` — refuse this call and carry on with the run.
- `require_confirmation` — ask a human via ADK tool confirmation, then call
  `/v1/check` again with `confirmation: confirmed` or `declined`.
- `halt` — refuse and end the invocation.

### `POST /v1/audit/events`

Append something the agent did (agent start, model call, tool call, error) to
the audit chain. Request body (`AuditEventRequest`): `type` (enum, required),
`operation` (string, required, e.g. `model.call`), optional `context`,
`resource`, `outcome` (`success`/`failure`/`blocked`/`partial`, default
`success`), `message` and `details` (arbitrary object). Returns `200` with
an `AuditRef`.

`AuditRef` locates the event on the chain:

| Field | Type | Meaning |
|---|---|---|
| `chain_index` | integer | Zero-based position. |
| `event_hash` | string | This event's SHA-256 hash. |
| `prev_event_hash` | string | Previous event's hash. |

### Kill switch: `/v1/kill-switch/{scope}` and sub-paths

`scope` is `global`, `app:<app_name>`, `tenant:<tenant_id>` or
`agent:<agent_name>` (URL-encode the colon if your client needs to). Case and
spaces matter: anything else, such as `Global` or `tenant-acme`, is a `400`
`bad_request`, and nothing is stored or recorded.

| Method + path | Purpose | Success body |
|---|---|---|
| `GET /v1/kill-switch/{scope}` | Whether the switch is active. | `KillSwitchState` |
| `POST /v1/kill-switch/{scope}/activate` | Stop every agent run in the scope. One operator is enough. | `KillSwitchState` (`active: true`) |
| `POST /v1/kill-switch/{scope}/deactivate` | Ask to lift the switch. | `KillSwitchState`; `pending_confirmation` says whether a second operator is needed |
| `POST /v1/kill-switch/{scope}/confirm` | Confirm a pending deactivation by a **different** operator. | `KillSwitchState` (`active: false`) |

The operator endpoints take an `Operator` body: `operator` (string,
required) and optional `reason`. `KillSwitchState` has `scope` (string),
`active` (boolean) and `pending_confirmation` (boolean). Deactivation is
dual-controlled — the confirming operator must differ from the requester.

Every change is sealed onto the audit chain, and the response's `audit` field
is its `AuditRef`, as for `/v1/check`. A refused confirmation returns `409`
with `error`, `message` and `audit`, because the refusal is recorded too.

By default every operator may change every scope. In Java, `RegulusPlugins.Builder.killSwitchOperators`
takes an `(operator, scope) -> boolean` hook. When it says no for an activate, a deactivate or a
confirm, nothing changes and the server returns `403` with `error` (`forbidden`), a generic `message`
and `audit`. The response never repeats the operator; the audit event's `details` records it. In
Java the same refusal is a `RegulusControlPlane.KillSwitchNotAuthorised`. The `regulus-server`
command line does not set a hook, so it allows every operator.

| Action | Event `type` | `outcome` |
|---|---|---|
| activate | `KILL_SWITCH_ACTIVATED` | `SUCCESS` |
| deactivate, waiting for a second operator | `KILL_SWITCH_DEACTIVATE_REQUESTED` | `PARTIAL` |
| deactivate that a single-control store applies at once | `KILL_SWITCH_DEACTIVATED` | `SUCCESS` |
| confirm | `KILL_SWITCH_DEACTIVATED` | `SUCCESS` |
| confirm refused (the requester, or nothing pending) | `KILL_SWITCH_CONFIRM_REJECTED` | `BLOCKED` |
| any of the above refused by the operator hook | `KILL_SWITCH_UNAUTHORISED` | `BLOCKED` |

The event's `operation` is `kill_switch.activate`, `kill_switch.deactivate`
or `kill_switch.confirm`, and its `resource` is the scope. `details` holds
`scope`, `operator`, `reason` (when given) and `caller`. The server has one
shared token, so `caller` is the label `shared_bearer_token`, not an identity;
the token itself is never recorded. In Java, the same changes go through
`RegulusControlPlane.activateKillSwitch`, `requestKillSwitchDeactivation` and
`confirmKillSwitchDeactivation`, which record the same events.

## `CallContext`

`CallContext` carries who is calling and why. Adapters fill it from the ADK
session and session state (the `regulus.*` keys), exactly as the Java plugins
do. Every field is optional. `identity_expires_at` is an ISO 8601 date-time and
`attributes` is a map of strings; the rest are plain strings:

| Field | Source |
|---|---|
| `app_name`, `agent_name`, `user_id`, `session_id`, `invocation_id` | ADK session |
| `tenant_id` | Session / identity |
| `purpose_code` | Session state `regulus.purpose_code` |
| `subject_id` | Session state `regulus.subject_id` |
| `region` | Session state `regulus.region` |
| `identity_expires_at` | Session state `regulus.identity.expires_at` (date-time). Send `1970-01-01T00:00:00Z` if it cannot be parsed, so the call fails closed. |
| `attributes` | Session state under `regulus.attr.`, without the prefix |

## Calling from a service that is not an ADK agent

A service that stores or exports records (for example
[voicegate](https://github.com/esploro-group/voicegate/issues/28), the org's call-recording
system) has no ADK session, invocation or agent name. It can still call `POST /v1/check` with
`phase: "tool"` and a `<system>.<action>` `target`. The controls that run for a `tool` check are
the kill switch, identity expiry and policy — the same ones an ADK `beforeToolCallback` runs.

### Required `CallContext` fields by phase

`phase` and `context` are required by the API (`context` may be `{}`), and all `CallContext`
fields are optional. Missing fields fail **closed** wherever a control depends on them:

| Phase | Controls | What a missing field does |
|---|---|---|
| `run` | Kill switch | `global` is always checked. `app:<app_name>`, `tenant:<tenant_id>` and `agent:<agent_name>` are checked only when the field is present, so leaving one out means switches in that scope never match this call. |
| `agent` | Kill switch, data residency | With a non-empty residency allowlist, a missing `region` falls back to the server's `--deployment-region`. If neither is set, the call is blocked with `code: residency_region_unknown` and `clause: "GDPR Arts. 44-49"`. |
| `model` | Kill switch, identity expiry, policy, model risk, PII redaction of `texts` | A missing `identity_expires_at` is allowed (no bound identity); an expiry in the past blocks with `code: regulus.identity.token_expired` and `clause: "regulus.security.identity_expiry"`. A missing `purpose_code` blocks with `code: missing_purpose` when the profile binds `purpose-binding` and no custom rule matched first. `target` should be the model id. |
| `tool` | Kill switch, identity expiry, policy (with confirmation) | Same identity-expiry and `purpose_code` behaviour as `model`; `target` is the action name (see below). `args` are optional and exposed to policy rules as `when.args.<name>`. `texts` are not redacted in this phase. |
| `model_output` | PII redaction of `texts` | No `CallContext` field is required for redaction; send the same context anyway so the `PRIVACY_REDACTION` audit event stays readable. |

If `identity_expires_at` cannot be parsed from your token, send `1970-01-01T00:00:00Z` so the
call fails closed. A custom `--policy` file is evaluated **before** the profiles' built-in rules
and the first match decides, so a custom rule can be more specific than `missing_purpose` about
when a purpose code is required.

### Filling the ADK-shaped fields for a service

The fields still appear on the audit chain, so choose stable, meaningful values rather than
leaving them blank:

| Field | What to send for a service | Audit field |
|---|---|---|
| `app_name` | The service name, e.g. `"voicegate"`. Also drives the `app:<app_name>` kill-switch scope. | `metadata.app` |
| `agent_name` | A stable worker/role label, e.g. `"voicegate-service"` or `"voicegate-worker"`. Also drives `agent:<agent_name>`. | `agent_id` |
| `session_id` | The request or job id, e.g. `"job-8132"` or `"voicegate-req-1"`. | `metadata.session_id` |
| `invocation_id` | A unique id for this individual check (UUID or `<job>:<attempt>`). Reuse it when re-checking the same action after `require_confirmation`, so both audit events correlate. | `correlation_id` |
| `user_id`, `tenant_id`, `purpose_code`, `subject_id`, `region` | What the service knows about the caller and the record. `tenant_id` also drives `tenant:<tenant_id>`; `purpose_code` and `region` are read by policy and residency controls. | `user_id`, `metadata.tenant_id`, `metadata.purpose_code`, `metadata.subject_id`, `metadata.region` |
| `attributes` | Request attributes as string key/value pairs, e.g. `{"reviewer": "true"}`. Keys starting with `regulus.` are read as identity claims by the policy evaluator. | Not copied verbatim into audit metadata |

### Naming `target` for non-tool actions

Use `<system>.<action>`, for example `voicegate.delete_job`, `voicegate.read_transcript` or
`voicegate.export_bundle`. This string is matched by `when.target: {kind: tool, id: ...}` in
policy rules and recorded as the audit event's `resource`. Keep it stable and lowercase; do not
put record ids or user data in `target`.

Every non-allow decision appends one audit event and carries the deciding rule's `code` and
`clause`. An `allow` decision has no `code` or `clause` and appends an audit event only when the
server is started with `--audit-allows`; pass it if you want a complete chain of checks.
`/v1/check` records the decision, context metadata and policy digest — never tool arguments or
transcript text. As always, treat any non-`200` response or malformed body as a block.

For a complete runnable policy, fixtures and client script using these conventions, see
[examples/non-adk-service](https://github.com/esploro-group/regulus/tree/main/examples/non-adk-service).

## Error codes

Errors share one shape: `{ "error": <code>, "message": <string> }`. Adapters
treat any error as a block.

| HTTP | `error` code | Meaning |
|---|---|---|
| 400 | `bad_request` | Malformed or missing input. |
| 401 | `unauthorized` | Missing or invalid bearer token. |
| 403 | `forbidden` | Operator not allowed (e.g. same operator confirming a deactivation). |
| 404 | `not_found` | Unknown scope for a kill-switch operation. |
| 409 | `conflict` | State conflict (e.g. no pending deactivation to confirm). |
| 503 | `unavailable` | A control dependency is unavailable — fail closed. |

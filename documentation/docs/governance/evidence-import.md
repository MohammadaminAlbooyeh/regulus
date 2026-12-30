# Evidence import

Regulus can take records another system wrote about an agent's actions and emit
them as `GrcEvidenceEnvelope` records — the same shape the
[GRC adapters](grc/index.md) receive from Regulus itself. Each importer reads one
export format and lives in `group.esploro.regulus.grc.importer` in
`regulus-ai-grc-adapters`.

| Importer | `format()` | Reads |
|---|---|---|
| `ClosegateEcsImporter` | `closegate-ecs-jsonl` | closegate's ECS-style JSON Lines audit export |
| `BondfoundryAuditImporter` | `bondfoundry-audit-json` | bondfoundry's hash-chained `audit_events` export, one envelope per FINOS AIGF control |
| `RegulogProofImporter` | `regulog-proof-dir` | a directory of regulog proof records (`<proof_id>.json`), one envelope per rule pack digest |

Every importer implements `EvidenceImporter`:

```java
public interface EvidenceImporter {
    String format();
    List<GrcEvidenceEnvelope> read(Path file) throws IOException;
}
```

## mpl interaction records

mpl writes one regulog-format proof record per MCP `tools/call`. Those records
have `inputs.kind = "mpl.interaction"` with `inputs.tool`, `inputs.actor`,
`inputs.server`, `inputs.protocol` and `inputs.method`, and a `verdict` carrying
the closegate decision (`closegate`: decision, decided_by, audit_id, …) and the
regulus decision (`regulus`: decision, control, code, clause, …). Both may be
null when that integration is off. `RegulogProofImporter` reads each one into a
single envelope:

- `eventId` = `proof_id`; `occurredAt` = `evaluated_at`
- `controlFrameworkId` = `mpl`; `controlId` = `verdict.regulus.control` when
  regulus decided, `mpl.interaction` otherwise; `regulationClause` =
  `verdict.regulus.clause`
- `actor` = `inputs.actor`, or `mpl` when it is null
- `kind` = `POLICY_ENFORCEMENT` when the call was refused — closegate `deny` or
  `requires_human_approval`, regulus `block`, `deny`, `require_confirmation` or
  `halt`, or `verdict.forwarded` false — and `CONTROL_TEST` otherwise
- `attributes`: `source`, `tool`, `server`, `protocol`, `method`,
  `closegate_decision`, `closegate_decided_by`, `closegate_audit_id`,
  `regulus_decision`, `forwarded`, `record_sha256`, `record_sha256_verified`,
  `arguments_sha256`. The arguments themselves are never read into evidence.

### Linking to the `tool_execution` audit event

mpl puts the record's `record_sha256` in the details of the regulus
`tool_execution` audit event it posts for the call.
`RegulogProofImporter.read(Path directory, Path auditChain)` takes a sealed audit
chain export — the JSONL that `regulus audit verify` reads — verifies its seal
with the same check, and links each verified record to the one `TOOL_EXECUTION`
event whose `details.record_sha256` is its record hash. `audit_event_link` then
reads `regulus-audit://<eventId>`.

The record's own hash is recomputed first, from the record body, with regulog's
canonical JSON (Python `json.dumps(obj, sort_keys=True, separators=(",", ":"),
ensure_ascii=False)`): object keys sorted by code point, floats laid out as
Python's `repr(float)`, `NaN`/`Infinity` as bare tokens.

Nothing is dropped when a link cannot be made. The envelope is still emitted,
with `result="fail"` and `attributes.finding` saying why:

| Finding | When |
|---|---|
| `record-sha256-mismatch` | the record does not match its own `record_sha256`; `tampered=true`, and it is never linked, even if an audit event carries that hash |
| `audit-chain-unverified` | the chain export's seal did not verify (or it held no events), so nothing is linked |
| `missing-audit-link` | the chain verifies but no `TOOL_EXECUTION` event carries this record's hash; also what the one-argument `read(Path)` reports, since it is given no chain |
| `ambiguous-audit-link` | two or more `TOOL_EXECUTION` events carry the hash; none is picked, and their ids are listed in `attributes.audit_event_ids` |

`result` is `pass` only for a record that verified, linked to exactly one event,
and was forwarded by mpl (`verdict.forwarded` true).

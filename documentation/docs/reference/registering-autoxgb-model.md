# Registering an autoxgb model

This page explains, for a model-risk officer and the engineer deploying an agent,
who decides how risky an autoxgb model is and how that decision reaches the agent
that uses it.

The short answer: **the institution decides**. `autoxgb` exports only the evidence
it can measure and leaves the institution's fields null; `regulus-server` registers
the model conservatively unless you supply a tier explicitly, and refuses
unregistered models at the model-risk boundary.

## 1. Export the inventory from autoxgb

Train or locate a workspace model, take the `model_id` from `Workspace.train` or
the MCP `list_models` tool, then export its [inventory record](https://github.com/esploro-group/autoxgb/blob/main/docs/model-risk.md#model-inventory):

```bash
autoxgb inventory credit_default_v1 --json > credit_default_v1.json
```

`autoxgb inventory MODEL_ID --json` reads metadata and aggregate reports from
`AUTOXGB_HOME` (default `~/.autoxgb`); it does not retrain or touch the model.
See the [autoxgb CLI reference](https://github.com/esploro-group/autoxgb/blob/main/docs/cli-reference.md#autoxgb-inventory-model_id)
for the full command and the [inventory schema](https://github.com/esploro-group/autoxgb/blob/main/docs/schemas/inventory.schema.json).

The record contains the fields `regulus-server` reads: `model_id`, `task`
(`binary`, `multiclass`, `regression`, …), the last entry of `version_history`,
`intended_use`, `accountable_owner`, `approver`, `source_sha256`, and `missing` /
`requires_institution_input`. The last two list the same six institution fields —
`intended_use`, `accountable_owner`, `approver`, `risk_tier`, `autonomy`,
`human_involvement` — all exported as `null` until your institution fills them in.

## 2. Register the record with regulus-server

`regulus-server serve` accepts `--model-inventory` (repeatable) and `--model-tier`:

```bash
regulus-server serve \
  --profiles uk-gdpr \
  --model-inventory credit_default_v1.json \
  --model-inventory fraud_score_v2.json \
  --model-tier credit_default_v1=REGULATED \
  --tenant-tier REGULATED
```

- `AutoxgbInventoryReader` reads the JSON into a `ModelRegistryEntry` and derives
  the model type from `task` (`classification` or `regression`). A missing or blank
  `model_id`, an unsupported `task`, or invalid JSON stops start-up with the file
  name in the error.
- `--model-tier MODEL_ID=TIER` assigns the tier used by `RegulusModelRiskPlugin`.
  A model loaded from `--model-inventory` without a matching `--model-tier`
  defaults conservatively to `EXPERIMENTAL`. Explicit `--model-tier` entries take
  precedence over the inventory default.
- `--tenant-tier` sets the ceiling for the tenant (default `STANDARD`).
  `RegulusModelRiskPlugin.beforeModelCallback` compares the registered model's
  tier against that ceiling and blocks `model_tier_exceeded`; a model absent from
  the registry is blocked as `model_unregistered` (fail closed).

At start-up the server prints one line per inventory file to stderr, followed by
the listening line. From a real run of the command above (audit path abbreviated):

```text
model-inventory: credit_default_v1 tier=REGULATED requires_institution_input=[intended_use, accountable_owner, approver, risk_tier, autonomy, human_involvement]
model-inventory: fraud_score_v2 tier=EXPERIMENTAL requires_institution_input=[intended_use, accountable_owner, approver, risk_tier, autonomy, human_involvement]
regulus-server 0.2.0-SNAPSHOT listening on http://127.0.0.1:18788 (profile uk-gdpr; audit <path>/regulus-audit.jsonl; token off; kill switch in-memory)
```

The `requires_institution_input` list is a reminder, not a validation error: the
server starts even when those six fields are still null. Do not treat a registered
model as approved for production until the institution has supplied the fields —
in particular `risk_tier`, `accountable_owner` and `approver` — and recorded the
approval in its own model inventory. The reader retains the raw record under
`ModelRegistryEntry.metadata.autoxgb` and the missing-field list under
`metadata.requires_institution_input`.

### Offline example without an autoxgb workspace

If you want to check the `regulus-server` side before exporting from autoxgb, save
this record (the same shape as a real inventory export) as `credit_default_v1.json`:

```json
{
  "model_id": "credit_default_v1",
  "technology": "XGBoost",
  "task": "binary",
  "source_sha256": "a1b2c3d4e5f60718293a4b5c6d7e8f90123456789abcdef0123456789abcdef0",
  "version_history": [{"autoxgb": "0.2.0"}],
  "missing": [
    "intended_use", "accountable_owner", "approver",
    "risk_tier", "autonomy", "human_involvement"
  ],
  "requires_institution_input": [
    "intended_use", "accountable_owner", "approver",
    "risk_tier", "autonomy", "human_involvement"
  ]
}
```

Then run:

```bash
regulus-server serve \
  --profiles uk-gdpr \
  --model-inventory credit_default_v1.json \
  --model-tier credit_default_v1=REGULATED \
  --tenant-tier REGULATED
```

The startup line is:

```text
model-inventory: credit_default_v1 tier=REGULATED requires_institution_input=[intended_use, accountable_owner, approver, risk_tier, autonomy, human_involvement]
```

No autoxgb installation, training data or network access is needed for this check.

## 3. The two tier scales in the code today

There are two distinct enums, and **nothing maps one to the other yet**:

| Scale | Where | Values | Meaning |
|---|---|---|---|
| `ModelRegistryEntry.RiskTier` | `platform/core/regulus-ai-model-registry` | `TIER_1` … `TIER_4` | PRA SS1/23 materiality, `TIER_1` = highest. `TIER_4` is "minimal risk — monitoring, reporting only". |
| `RegulusModelRiskPlugin.Tier` | `platform/core/regulus-ai-adk-plugins` | `EXPERIMENTAL`, `STANDARD`, `REGULATED`, `HIGH_RISK` | The tiers `ModelRegistry`, `--model-tier` and `--tenant-tier` actually enforce at the ADK callback boundary. |

`AutoxgbInventoryReader` sets `ModelRegistryEntry.riskTier` to `null` because
autoxgb exports `risk_tier` as null, so there is no SS1/23 materiality to copy.
The tier that governs an ADK call comes from the institution via
`--model-tier` (or another `ModelRegistry` source), expressed in
`RegulusModelRiskPlugin.Tier`. See [Risk tiers](../concepts/risk-tiers.md) and
[RegulusModelRiskPlugin](../plugins/model-risk.md) for the existing EU AI Act /
SS1/23 analogies.

## Design question: mapping `RiskTier` to `Tier`

No code change is proposed here. A maintainer and a model-risk reviewer should
agree on the cross-walk first:

| `ModelRegistryEntry.RiskTier` | SS1/23 materiality | Proposed `RegulusModelRiskPlugin.Tier` | Open point |
|---|---|---|---|
| `TIER_1` | High materiality — direct customer impact, financial decisions | `HIGH_RISK` | Matches the existing SS1/23 analogy. |
| `TIER_2` | Medium materiality — indirect customer impact | `REGULATED` | Matches the existing SS1/23 analogy. |
| `TIER_3` | Low materiality — internal operations, limited impact | `STANDARD` | Matches the existing SS1/23 analogy. |
| `TIER_4` | Minimal risk — monitoring, reporting only | `EXPERIMENTAL` | SS1/23 itself is usually described as three tiers; should `TIER_4` map to `EXPERIMENTAL` or stay documentation-only? |

Two further questions to settle before implementing a mapping:

1. Should the institution's `risk_tier` be written back into
   `ModelRegistryEntry.riskTier` and translated automatically, or should
   `regulus-server` continue to take the enforced tier only from `--model-tier`?
2. When an SS1/23 materiality tier and an EU AI Act classification disagree,
   should the stricter of the two win? The existing docs take the stricter view,
   but that is not yet encoded in the registry reader.

## Check it

```bash
(cd documentation && pip install -r requirements.txt && mkdocs build --strict)
```

When the page is in `nav`, the build passes with no warnings. With a saved
inventory record, repeat the `regulus-server serve` command above and check that
the startup line names each `model_id`, shows the tier you assigned with
`--model-tier`, and lists the six `requires_institution_input` fields.

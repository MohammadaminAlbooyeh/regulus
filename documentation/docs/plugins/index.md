# Plugins

!!! note "Status: runs inside ADK"
    The six plugins and `RegulusIdentityExpiryGuard` implement ADK callbacks and run inside an
    ADK `Runner` (ADK Java 2.0.0; the newest 1.x is tested nightly). `RegulusPlugins` builds
    them in the order below, and the Spring Boot starter registers them with a `Runner` when the
    application defines an agent. `RegulusControlsInRunnerTest` shows each control firing in a
    real `Runner`. Each page says what is not built yet. Agents in Python (and later Go and
    TypeScript) use the same controls through `regulus-server`; see
    [Other ADK languages](../getting-started/other-languages.md).

## Order and how a block is reported

ADK runs plugin callbacks in registration order, and the first plugin that returns a value
short-circuits the rest. Regulus registers the controls in this order (`RegulusPlugins.ORDER`):

| # | Plugin | Why here |
|---|---|---|
| 1 | `regulus-audit` | Observes only. Every other control records its decision on it, so blocked calls are still audited. |
| 2 | `regulus-kill-switch` | Stopping everything comes before any other check. |
| 3 | `regulus-identity-expiry` | An expired caller token refuses the call before any policy work. |
| 4 | `regulus-data-residency` | Checked once per agent, before the agent runs. |
| 5 | `regulus-policy` | Purpose binding and the profile's guards. |
| 6 | `regulus-model-risk` | Tier against the tenant ceiling. |
| 7 | `regulus-privacy` | Last, so it only redacts calls that will actually go to the model. |

Extra plugins you add with `RegulusPlugins.Builder.add` run after these.

A control reports its decision by type:

| Decision | Model call | Tool call | Run or agent |
|---|---|---|---|
| `block` | a model reply that names the control, the code and the clause | the tool result `{"error": ..., "regulus": {decision, control, code, reason, clause}}`; the tool body does not run | a reply with the same text; the agent does not run |
| `require_confirmation` | refused, as for `block` | an ADK `ToolConfirmation` request; the tool runs once a human confirms | not used |
| `halt` (kill switch) | as for `block`, and the invocation ends | as for `block`, and the invocation ends | as for `block`, and the invocation ends |

Every decision other than a plain allow is written to the audit trail with the control, the
code, the clause and the profile. The callers' details come from ADK session state:
`regulus.purpose_code`, `regulus.subject_id`, `regulus.tenant_id`, `regulus.region`,
`regulus.identity.expires_at`, `regulus.identity.adapter`, `regulus.principal_type` and
`regulus.attr.<name>` (constants in `RegulusState`).

Six `BasePlugin` implementations, plus `RegulusIdentityExpiryGuard`, make up the Regulus
compliance plane. Each is a plain ADK plugin: no Spring requirement, no AOP, no parallel
runtime.

## At a glance

| Plugin | What it does | ADK callbacks |
|---|---|---|
| [`RegulusAuditPlugin`](audit.md) | Hash-chained audit events for agent starts, model and tool calls, errors and every control decision | `beforeAgent`, `afterModel`, `afterTool`, `onModelError`, `onToolError`, `onRunError` |
| [`RegulusKillSwitchPlugin`](kill-switch.md) | Stops runs by scope; lifting needs two operators | `beforeRun`, `beforeAgent`, `beforeModel`, `beforeTool` |
| `RegulusIdentityExpiryGuard` | Refuses calls once the caller's token has expired | `beforeRun`, `beforeModel`, `beforeTool`, `afterRun` |
| [`RegulusDataResidencyPlugin`](data-residency.md) | Region allowlist; fails closed at start-up and per agent | `beforeAgent` |
| [`RegulusPolicyPlugin`](policy.md) | Purpose binding, Art. 22 safeguards, vulnerable-customer confirmation | `beforeModel`, `beforeTool` |
| [`RegulusModelRiskPlugin`](model-risk.md) | Model and code-executor tier against the tenant ceiling | `beforeModel`, `beforeTool` |
| [`RegulusPrivacyPlugin`](privacy.md) | PII redaction of the request and the reply | `beforeModel` (mutates), `afterModel` |

## Composing them

`RegulusPlugins` builds every control with defaults from a compliance profile, in the order
above. Replace any control with its setter, or pass `null` to leave it out (audit cannot be
left out):

```java
ComplianceProfile profile = ComplianceProfiles.compose(List.of("eu-ai-act", "uk-gdpr", "fca-sysc"));
RegulusPlugins regulus = RegulusPlugins.builder(profile)
    .auditSink(AuditSink.jsonl(Path.of("regulus-audit.jsonl")))
    .residency(RegulusDataResidencyPlugin.allow("europe-west2").withDeploymentRegion("europe-west2"))
    .modelRisk(RegulusModelRiskPlugin.tier(Tier.STANDARD))
    .build();

Runner runner = Runner.builder()
    .agent(rootAgent)
    .appName("my-agent")
    .sessionService(new InMemorySessionService())
    .artifactService(new InMemoryArtifactService())
    .plugins(regulus.asList())
    .build();
```

You can add your own `BasePlugin`s with `RegulusPlugins.Builder.add`; they run after the
Regulus controls.

## When to skip the Spring starter

Use the [Spring Boot starter](../getting-started/adk-quickstart.md) when:
- You're already on Spring Boot.
- You want YAML configuration.
- You want auto-wired beans you can override one at a time.

Skip it (and wire plugins directly) when:
- You're not on Spring (Quarkus, Micronaut, Helidon, plain `main`).
- You want every plugin's configuration in code, near the agent.
- You're building a library that embeds an ADK agent and want zero
  framework dependency.

The plugin API is the same in both cases.

## Pages

- [`RegulusPolicyPlugin`](policy.md)
- [`RegulusPrivacyPlugin`](privacy.md)
- [`RegulusAuditPlugin`](audit.md)
- [`RegulusKillSwitchPlugin`](kill-switch.md)
- [`RegulusModelRiskPlugin`](model-risk.md)
- [`RegulusDataResidencyPlugin`](data-residency.md)

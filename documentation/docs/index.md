# Regulus

**Where Google ADK ends, regulated builds begin.**

A Java 21 compliance layer for Google's Agent Development Kit (ADK):
regulation profiles, governance framework catalogues, a tamper-evident
audit trail, GRC evidence adapters, and ADK plugins for policy, privacy,
audit, kill switch, model risk and data residency.

!!! warning "Status: pre-1.0, not published yet"
    Regulus is not on Maven Central yet. The ADK plugins run inside an ADK
    `Runner` (Java), and Python ADK agents use the same controls through
    `regulus-server` ([Other ADK languages](getting-started/other-languages.md)).
    Parts of this site describe the target design. Read
    [Project status](status.md) first: it lists what works today, what is
    in progress, and the issue tracking each gap.

---

## Try it

```
1. git clone https://github.com/esploro-group/regulus.git && cd regulus
   ./gradlew build -x :platform:core:regulus-ai-persistence:test
   ./gradlew publishToMavenLocal

2. java -jar platform/cli/regulus-cli/build/libs/regulus-cli-0.2.0-SNAPSHOT.jar \
     init my-agent --dir .. --profiles=eu-ai-act,uk-gdpr,fca-sysc \
     --frameworks=nist-ai-rmf,iso-42001 --regulus-version=0.2.0-SNAPSHOT

3. cp gradlew ../my-agent/ && cp -r gradle ../my-agent/
   cd ../my-agent && ./gradlew bootRun
```

The scaffolded app starts and serves a `POST /chat` stub. It is a starting
point for wiring an ADK agent; the Regulus plugins do not act on it yet.

→ [**Install the CLI**](getting-started/install-cli.md) for the details.

→ [**Why Regulus**](why-regulus.md) for the full story.

→ [**Show me — the diff**](show-me.md) for the target audit event.

---

## Choose your path

| You are… | Start here |
|---|---|
| **An engineer** new to Regulus | [Why Regulus](why-regulus.md) → [Show me](show-me.md) → [Install the CLI](getting-started/install-cli.md) |
| **A security architect / enterprise IT** | [Security model](concepts/security-model.md) → [Security architecture](advanced/security-architecture.md) → [Production hardening](advanced/production-hardening.md) |
| **A governance leader** (CISO / CAIO / CRO / 2L / 3L) | [Governance overview](governance/index.md) → [Three Lines of Defence](governance/three-lines/index.md) → [GRC integration](governance/grc/index.md) |
| **Preparing for ISO 42001 certification** | [ISO/IEC 42001](governance/frameworks/iso-42001.md) → [Audit walkthrough](compliance/audit-walkthrough.md) → [Program operating model](governance/program-operating-model.md) |
| **New to regulatory vocabulary** | [What is regtech?](concepts/regtech-intro.md) → [What is AI governance?](concepts/ai-governance-intro.md) → [Glossary](concepts/glossary.md) |

## What Regulus is — and isn't

**Is:** A `BasePlugin` suite + service extensions + compliance profiles +
governance frameworks + GRC adapters for ADK 1.x. Pure Java; Spring Boot
starter optional. Intended to ship via Maven Central, the Gradle Plugin
Portal and a single-binary CLI; today, build it from source
([Project status](status.md)).

**Isn't:** A replacement for ADK, a no-code agent builder, an LLM
provider, a legal opinion, or a substitute for your DPO / SMF holder /
clinical safety officer.

## What it costs you *not* to use Regulus

A rough table for a senior backend engineer with no prior regtech, no
existing tooling. The point isn't the precision — it's the **visibility
of the unbuilt cost**. The Regulus column is the target design; see
[Project status](status.md) for which rows are wired up today.

| Control | Build it yourself | Regulus |
|---|---|---|
| Enterprise SSO → policy/audit identity model | ~5 engineer-weeks | `IdentityAdapter` SPI + OIDC adapter |
| PII redaction + tests + audit | ~3 engineer-weeks | One plugin |
| Dual-control kill switch (Identity-gated) | ~4 engineer-weeks | One plugin + `KillSwitchAuthorizer` |
| Audit pipeline + retention + erasure | ~6 engineer-weeks | One plugin + compactor |
| Tamper-evident audit chain + offline verifier | ~3 engineer-weeks | Opt-in flag + `regulus audit verify` |
| Cross-org A2A request signing (RFC 9421) | ~4 engineer-weeks | `HttpMessageSignatureSigner` (Ed25519) |
| Residency proof + fail-closed startup | ~2 engineer-weeks | One plugin |
| EU AI Act Annex III classification | ~5 engineer-weeks | One plugin |
| NIST AI RMF / 600-1 control mapping | ~6 program-weeks | One framework binding |
| ISO 42001 Statement of Applicability | ~3 program-weeks per cycle | Generated artefact |
| GRC tool integration (any one vendor) | ~4-8 engineer-weeks | One adapter |

Full breakdown at [Compliance → Time saved](compliance/time-saved.md).

## Where to read next

- New to regtech? [What is regtech?](concepts/regtech-intro.md)
- New to ADK? [ADK quickstart](getting-started/adk-quickstart.md)
- Want the regulation map? [EU vs UK landscape](concepts/eu-uk-landscape.md)
- Asking "how does SSO fit?" [Security model](concepts/security-model.md) → [Security architecture](advanced/security-architecture.md)
- Want the plugin reference? [Plugins overview](plugins/index.md)
- Want the regulation reference? [Compliance overview](compliance/index.md)
- Want the governance reference? [Governance overview](governance/index.md)

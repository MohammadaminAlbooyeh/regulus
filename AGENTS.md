# AGENTS.md

Notes for coding agents (and humans) working on Regulus, a Java 21 compliance layer for Google ADK
(audit trail, retention, kill switch, model-risk tiering, regulation profiles and framework-mapped
evidence). This file is the canonical source for build, test and repo conventions.

## Commands

You need JDK 21. The Gradle wrapper (Gradle 8.14) is checked in; do not install Gradle separately.

```sh
# Build and test everything, exactly as CI does (.github/workflows/ci.yml)
./gradlew --no-daemon build

# One module
./gradlew :platform:core:regulus-ai-compliance:test

# One test class
./gradlew :platform:core:regulus-ai-adk-plugins:test --tests 'group.esploro.regulus.adk.plugins.DefaultPolicyEngineTest'

# CLI fat jar and smoke test (also run in CI)
./gradlew --no-daemon :platform:cli:regulus-cli:shadowJar
java -jar platform/cli/regulus-cli/build/libs/regulus-cli-*-SNAPSHOT.jar --version

# Build and test against a different ADK version (what the nightly job does). Lenient because
# gradle/verification-metadata.xml only has checksums for the pinned ADK version.
./gradlew --dependency-verification lenient build -x :platform:core:regulus-ai-persistence:test -PadkVersion=1.16.0

# After adding or bumping a dependency or plugin: refresh the checksums, then check the diff
# (see CONTRIBUTING.md, "Dependencies: checksums and the advisory scan")
./gradlew --no-daemon --write-verification-metadata sha256 help build osvLockfile \
  :platform:cli:regulus-cli:shadowJar :platform:server:regulus-server:shadowJar publishToMavenLocal

# The control plane for other ADK languages, and the Python adapter against it
./gradlew :platform:server:regulus-server:shadowJar
REGULUS_SERVER_TOKEN=dev java -jar platform/server/regulus-server/build/libs/regulus-server-*.jar \
    serve --profiles eu-ai-act,uk-gdpr,fca-sysc --deployment-region europe-west2 &
pip install -e 'adapters/python[test]'
(cd adapters/python && REGULUS_SERVER_URL=http://127.0.0.1:8787 REGULUS_SERVER_TOKEN=dev pytest)

# Docs site (MkDocs Material), run in documentation/
pip install mkdocs mkdocs-material mkdocs-material-extensions pymdown-extensions
mkdocs build --strict
```

No local JDK? The same build runs in Docker:

```sh
docker run --rm --network host -u $(id -u):$(id -g) -e GRADLE_USER_HOME=/gh \
  -v "$HOME/.gradle-regulus:/gh" -v "$PWD:/w" -w /w eclipse-temurin:21-jdk \
  ./gradlew --no-daemon build
```

There is no formatter or linter configured yet. `make lint` and `make format` refer to Spotless, which
is not applied in any build file, so they print "Spotless not configured yet". Match the surrounding
code style (4-space indentation, Google Java Style otherwise).

The `regulus-ai-persistence` tests are excluded in CI and do not pass yet; see the open issue on the
board before working on that module.

## How CI runs

- `ci.yml` (push and pull request to `main`): `build` job runs the Gradle command above plus the CLI
  smoke test on JDK 21 (Temurin); `python-adapter` job starts `regulus-server`, runs the Python
  adapter's tests and example against it, and verifies the audit chain; `dependency-scan` job
  writes each shipped module's runtime classpath (`./gradlew osvLockfile`), scans it with
  OSV-Scanner and fails on a high or critical finding not suppressed in `config/osv-scanner.toml`;
  `docs` job runs `mkdocs build --strict` in `documentation/`. Every Gradle build checks artefact
  checksums against `gradle/verification-metadata.xml`.
- `nightly-adk.yml`: reads the ADK versions from Maven Central's `maven-metadata.xml`, builds and
  tests against the newest 1.x and the newest release, and files an `adk-drift` issue per failing
  version.
- `release.yml`: runs on `v*` tags; creates the GitHub Release with the CLI jar, pushes the GHCR demo
  image, and publishes to Maven Central and the Gradle Plugin Portal when the secrets are present.

## Layout

- `gradle.properties`: `adkVersion`, the one place the Google ADK version is set (overridable with
  `-PadkVersion`), and `jackson3MinVersion` / `jacksonAnnotationsVersion`, the lowest Jackson 3 and
  `jackson-annotations` allowed next to ADK's MCP SDK (enforced by the `jackson3Floor` task in `check`).
- `platform/regulus-ai-bom/`: the BOM. It reads `adkVersion` and pins the Spring Boot and
  third-party versions.
- `platform/core/`: libraries.
  - `regulus-ai-identity`, `regulus-ai-identity-bridge`: canonical `Identity`/`Principal` model and
    the bridge to the policy context types.
  - `regulus-ai-compliance`: `ComplianceProfile` and the regulation profiles in `profile/`
    (EU AI Act, GDPR, UK GDPR, DORA, NIS2, FCA SYSC, PRA SS1/23 and SS2/21, NHS DSPT, EHDS).
  - `regulus-ai-governance`: governance frameworks in `framework/` (NIST AI RMF and profiles,
    ISO/IEC 42001, 23894, 23053) and the Statement of Applicability.
  - `regulus-ai-grc-adapters`: `GrcEvidenceAdapter` implementations (ServiceNow IRM, OneTrust,
    MetricStream, webhook, Kafka, stdout).
  - `regulus-ai-adk-plugins`: the ADK `BasePlugin` classes (`Regulus*Plugin`) and their callbacks,
    `RegulusPlugins` (builds them in order), `RegulusState` (session-state keys),
    `RegulusControlPlane` (the same checks without ADK, used by the server), `AuditTrail`,
    `DefaultPolicyEngine` and `BuiltInPatterns` (PII regexes). `RegulusControlsInRunnerTest` runs
    every control inside a real ADK `Runner`.
  - `regulus-ai-adk-services`, `regulus-ai-adk-a2a`: ADK service extensions and the A2A envelope and
    signing SPI.
  - `regulus-ai-observability`: audit events and the SHA-256 hash chain (`regulus audit verify`).
  - `regulus-ai-policy`, `regulus-ai-privacy`, `regulus-ai-kill-switch`, `regulus-ai-llm`,
    `regulus-ai-persistence`: the earlier Spring and LangChain4j path.
  - `regulus-ai-model-registry`: has sources but is not listed in `settings.gradle.kts`, so it is not
    built.
- `platform/starters/`: Spring Boot starters. Auto-configuration classes are registered in
  `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
- `platform/dsl/`: Kotlin and YAML policy DSL parsers.
- `platform/cli/regulus-cli/`: picocli CLI (`init`, `doctor`, `audit verify`). Scaffold templates are in
  `src/main/resources/templates/`.
- `platform/server/regulus-server/`: `regulus-server serve`, the control plane over HTTP for ADK agents
  in other languages. The API is `src/main/resources/openapi.yaml`. A fat jar; not published.
- `platform/gradle-plugin/regulus-compliance-gradle-plugin/`: Gradle plugin `group.esploro.compliance`.
- `adapters/python/`: `regulus-adk`, the ADK Python plugin that calls `regulus-server` (Go and
  TypeScript adapters are open issues). See ADR-013.
- `examples/`: ADK examples (`adk-*`; `adk-quickstart` runs offline with a stub model) and the older
  LangChain4j examples (`quickstart`, `agent-demo`).
- `documentation/`: the MkDocs site. `docs/`: ADRs (`docs/decisions/`), architecture notes and guides.

Tests live next to the code in each module's `src/test/java`, using JUnit 5 and AssertJ.

## Conventions

- Group id and Java packages are `group.esploro` / `group.esploro.regulus.*`.
- New controls target Google ADK: implement `com.google.adk.plugins.BasePlugin` or extend an ADK service
  interface (ADR-006). The LangChain4j path gets bug fixes only.
- Residency checks fail closed at startup; do not add controls that warn and continue (ADR-008).
- A control or regulation profile change needs its docs page under `documentation/docs/`, following
  the template in ADR-009.
- Regulation citations (`ControlBinding` clause references, retention periods) must come from the
  source text. If you are not sure a citation is right, say so in the PR rather than guessing.
- Keep unit tests free of network access and external services. Use Testcontainers for database tests.
- Spelling in docs and comments is British English, as in the rest of the repo.
- Note user-facing changes under `## [Unreleased]` in `CHANGELOG.md`.

## Do not touch

- `.github/workflows/release.yml`, `jitpack.yml`, the publishing blocks in `build.gradle.kts` and
  `RELEASING.md`, unless the issue is about releases. They use maintainer secrets.
- The `group.esploro` coordinates and the plugin id `group.esploro.compliance`.
- Released sections of `CHANGELOG.md`.
- Regulation and framework control mappings, unless the issue asks for it and you cite the source.

## Picking work

- Issues labelled [`agent-ready`](https://github.com/esploro-group/regulus/issues?q=is%3Aissue+is%3Aopen+label%3Aagent-ready)
  name the files involved and list "Done when" criteria. [`good first issue`](https://github.com/esploro-group/regulus/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22)
  items are small and self-contained.
- All open work is on the roadmap board: https://github.com/orgs/esploro-group/projects/1
- Comment on the issue to claim it, keep each PR to one issue, and link it with `Fixes #N`.
- See `CONTRIBUTING.md` for the PR flow.

# Calling the control plane from a service that is not an ADK agent

`regulus-server` serves the same controls over HTTP that the Java ADK plugins run in-process.
A service like [voicegate](https://github.com/esploro-group/voicegate/issues/28) has no ADK
session, invocation or agent name, but it can still call `POST /v1/check` with
`phase: "tool"` and `<system>.<action>` targets. See the
[Control-plane API](../../documentation/docs/reference/control-plane-api.md#calling-from-a-service-that-is-not-an-adk-agent)
for which `CallContext` fields the controls read and how to fill them.

This directory is a self-contained, offline example:

- `voicegate-policy.yaml` — three rules for `voicegate.delete_job` (human confirmation),
  `voicegate.read_transcript` (purpose allowlist) and `voicegate.export_bundle` (reviewer
  attribute).
- `voicegate-policy-fixtures.yaml` — offline fixture cases for `regulus policy test`.
- `check.py` — stdlib-only client that sends the three cases to `regulus-server`, checks
  `decision`, `code`, `clause` and the audit reference, and optionally checks the audit line
  count.

All ids and data are made up; there is no real personal data.

## Run it offline

Build the CLI fat jar and the server fat jar from the repository root (Java 21+, no network
access needed once Gradle's dependencies are cached):

```bash
./gradlew --no-daemon :platform:cli:regulus-cli:shadowJar :platform:server:regulus-server:shadowJar
CLI=platform/cli/regulus-cli/build/libs/regulus-cli-0.2.0-SNAPSHOT.jar
SERVER=platform/server/regulus-server/build/libs/regulus-server-0.2.0-SNAPSHOT.jar
```

1. Test the policy rules offline, without starting a server:

```bash
java -jar "$CLI" policy test \
  examples/non-adk-service/voicegate-policy.yaml \
  examples/non-adk-service/voicegate-policy-fixtures.yaml
```

Expected: `regulus policy test: 6 passed, 0 failed`.

2. Start the server with the example policy and `--audit-allows` so that allowed checks
   also append an audit event:

```bash
REGULUS_SERVER_TOKEN=dev-token \
REGULUS_AUDIT_FILE=/tmp/voicegate-audit.jsonl \
java -jar "$SERVER" serve \
  --profiles uk-gdpr,fca-sysc \
  --policy examples/non-adk-service/voicegate-policy.yaml \
  --audit-allows \
  --audit-file /tmp/voicegate-audit.jsonl
```

3. In another terminal, run the three cases:

```bash
REGULUS_SERVER_TOKEN=dev-token \
REGULUS_AUDIT_FILE=/tmp/voicegate-audit.jsonl \
python3 examples/non-adk-service/check.py
```

Expected:

```
PASS  voicegate.delete_job: require_confirmation / voicegate_delete_job_confirmation / voicegate.retention.control.3
PASS  voicegate.read_transcript: allow / - / -
PASS  voicegate.export_bundle: block / reviewer_required / FCA SYSC 3.2.6R
voicegate non-ADK service checks: 3 passed
```

4. Verify the audit chain that those checks produced:

```bash
java -jar "$CLI" audit verify /tmp/voicegate-audit.jsonl
```

The same three cases are asserted in `ControlPlaneHttpServerTest` as part of `./gradlew build`,
so the example policy is verified in CI.

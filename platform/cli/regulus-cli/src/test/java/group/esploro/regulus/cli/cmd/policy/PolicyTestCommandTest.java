package group.esploro.regulus.cli.cmd.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyTestCommandTest {

    private static final String RULES = """
            apiVersion: regulus.esploro.io/v1
            kind: PolicySet
            metadata:
              id: acme-policy
              version: "2026.12.1"
            spec:
              rules:
                - id: block-non-uk-credit
                  clause: "UK GDPR Art. 5(1)(b)"
                  when:
                    tenant: acme-uk
                    jurisdiction: UK
                    purpose: CREDIT_DECISION
                  then:
                    effect: block
                    code: outside_credit_policy
                    reason: Credit decisions are restricted to UK tenants.
                - id: missing-purpose
                  clause: "GDPR Art. 5(1)(b)"
                  when:
                    purpose:
                      absent: true
                  then:
                    effect: block
                    code: missing_purpose
                    reason: Purpose code is required.
            """;

    private static final String FIXTURES = """
            fixtures:
              - name: blocks a non-UK credit decision
                input:
                  tenant: acme-uk
                  jurisdiction: UK
                  purpose: CREDIT_DECISION
                  target: { kind: tool, id: credit_decision }
                expect:
                  effect: block
                  rule: block-non-uk-credit
                  code: outside_credit_policy
              - name: wrong expectation for customer support
                input:
                  tenant: acme-uk
                  jurisdiction: UK
                  purpose: CUSTOMER_SUPPORT
                expect:
                  effect: block
                  code: missing_purpose
              - name: blocks a missing purpose
                input:
                  tenant: acme-uk
                expect:
                  effect: block
                  code: missing_purpose
            """;

    private static final class Run {
        private final int code;
        private final String out;
        private final String err;

        private Run(int code, String out, String err) {
            this.code = code;
            this.out = out;
            this.err = err;
        }

        static Run of(String... args) {
            StringWriter out = new StringWriter();
            StringWriter err = new StringWriter();
            CommandLine line = new CommandLine(new PolicyCommand())
                    .setOut(new PrintWriter(out))
                    .setErr(new PrintWriter(err));
            int code = line.execute(args);
            return new Run(code, out.toString(), err.toString());
        }
    }

    @Test
    void reportsPassAndFailPerFixtureAndExitsOneOnFailure(@TempDir Path dir) throws Exception {
        Path rules = Files.writeString(dir.resolve("rules.yaml"), RULES);
        Path fixtures = Files.writeString(dir.resolve("fixtures.yaml"), FIXTURES);

        Run run = Run.of("test", rules.toString(), fixtures.toString());

        assertThat(run.code).isEqualTo(1);
        assertThat(run.out)
                .contains("PASS  fixtures.yaml::blocks a non-UK credit decision")
                .contains("FAIL  fixtures.yaml::wrong expectation for customer support")
                .contains("expected effect=block, got allow")
                .contains("PASS  fixtures.yaml::blocks a missing purpose")
                .contains("regulus policy test: 2 passed, 1 failed");
        assertThat(run.err).isEmpty();
    }

    @Test
    void exitsZeroWhenEveryFixturePasses(@TempDir Path dir) throws Exception {
        Path rules = Files.writeString(dir.resolve("rules.yaml"), RULES);
        Path fixtures = Files.writeString(dir.resolve("fixtures.yaml"), """
                fixtures:
                  - name: allows customer support
                    input:
                      tenant: acme-uk
                      jurisdiction: UK
                      purpose: CUSTOMER_SUPPORT
                      target: { kind: tool, id: credit_decision }
                    expect:
                      effect: allow
                """);

        Run run = Run.of("test", rules.toString(), fixtures.toString());

        assertThat(run.code).isZero();
        assertThat(run.out).contains("1 passed, 0 failed");
    }

    @Test
    void mergesEveryPolicyFileUnderADirectoryInPathOrder(@TempDir Path dir) throws Exception {
        Path policies = Files.createDirectories(dir.resolve("policies"));
        Files.writeString(policies.resolve("10-deny.yaml"), """
                apiVersion: regulus.esploro.io/v1
                kind: PolicySet
                metadata:
                  id: deny-all
                  version: "1"
                spec:
                  rules:
                    - id: change-freeze
                      clause: "internal change freeze"
                      then:
                        effect: block
                        code: freeze
                        reason: No calls during the change freeze.
                """);
        Path fixtures = Files.writeString(dir.resolve("fixtures.yaml"), """
                fixtures:
                  - name: freeze applies
                    input:
                      purpose: CUSTOMER_SUPPORT
                    expect:
                      effect: block
                      rule: change-freeze
                """);

        Run run = Run.of("test", policies.toString(), fixtures.toString());

        assertThat(run.code).isZero();
        assertThat(run.out).contains("1 passed, 0 failed");
    }

    @Test
    void exitsTwoOnInvalidRulesOrFixtures(@TempDir Path dir) throws Exception {
        Path badRules = Files.writeString(dir.resolve("bad-rules.yaml"), """
                apiVersion: regulus.esploro.io/v1
                kind: PolicySet
                metadata:
                  id: broken
                  version: "1"
                spec:
                  rules:
                    - id: typo
                      when:
                        purpos: CREDIT_DECISION
                      then:
                        effect: block
                        code: x
                        reason: y
                """);
        Path fixtures = Files.writeString(dir.resolve("fixtures.yaml"), FIXTURES);

        Run run = Run.of("test", badRules.toString(), fixtures.toString());

        assertThat(run.code).isEqualTo(2);
        assertThat(run.err)
                .contains("regulus policy test:")
                .contains("unknown key 'purpos'");
    }

    @Test
    void exitsTwoWhenAPropertyCannotBeRead(@TempDir Path dir) throws Exception {
        Path rules = Files.writeString(dir.resolve("rules.yaml"), RULES);

        Run run = Run.of("test", rules.toString(), dir.resolve("absent").toString());

        assertThat(run.code).isEqualTo(2);
        assertThat(run.err).contains("path does not exist");
    }

    @Test
    void exitsTwoOnDuplicateFixtureNameInOneFile(@TempDir Path dir) throws Exception {
        Path rules = Files.writeString(dir.resolve("rules.yaml"), RULES);
        Path fixtures = Files.writeString(dir.resolve("cases.yaml"), """
                fixtures:
                  - name: same
                    input:
                      tenant: acme-uk
                      jurisdiction: UK
                      purpose: CUSTOMER_SUPPORT
                    expect:
                      effect: allow
                  - name: same
                    input:
                      tenant: acme-uk
                      jurisdiction: UK
                      purpose: CREDIT_DECISION
                    expect:
                      effect: block
                """);

        Run run = Run.of("test", rules.toString(), fixtures.toString());

        assertThat(run.code).isEqualTo(2);
        assertThat(run.err)
                .contains("regulus policy test:")
                .contains("fixtures[1] ('same'): duplicate fixture name, first used at fixtures[0]");
    }

    @Test
    void allowsSameFixtureNameAcrossDifferentFilesInADirectory(@TempDir Path dir) throws Exception {
        Path rules = Files.writeString(dir.resolve("rules.yaml"), RULES);
        Path cases = Files.createDirectories(dir.resolve("cases"));
        Files.writeString(cases.resolve("a.yaml"), """
                fixtures:
                  - name: same
                    input:
                      tenant: acme-uk
                      jurisdiction: UK
                      purpose: CUSTOMER_SUPPORT
                    expect:
                      effect: allow
                """);
        Files.writeString(cases.resolve("b.yaml"), """
                fixtures:
                  - name: same
                    input:
                      tenant: acme-uk
                      jurisdiction: UK
                      purpose: CREDIT_DECISION
                    expect:
                      effect: block
                """);

        Run run = Run.of("test", rules.toString(), cases.toString());

        assertThat(run.code).isZero();
        assertThat(run.out)
                .contains("PASS  a.yaml::same")
                .contains("PASS  b.yaml::same")
                .contains("2 passed, 0 failed");
        assertThat(run.err).isEmpty();
    }

    @Test
    void aQuotedNorwayFixtureMatchesANorwayRuleAndAnUnquotedOneIsRejected(@TempDir Path dir) throws Exception {
        Path rules = Files.writeString(dir.resolve("rules.yaml"), """
                apiVersion: regulus.esploro.io/v1
                kind: PolicySet
                metadata:
                  id: norway-policy
                  version: "1"
                spec:
                  rules:
                    - id: block-norway
                      clause: "example clause"
                      when:
                        jurisdiction: "NO"
                      then:
                        effect: block
                        code: norway_blocked
                        reason: Norway is blocked.
                """);
        Path quoted = Files.writeString(dir.resolve("quoted.yaml"), """
                fixtures:
                  - name: blocks Norway
                    input:
                      jurisdiction: "NO"
                    expect:
                      effect: block
                      rule: block-norway
                """);

        Run quotedRun = Run.of("test", rules.toString(), quoted.toString());

        assertThat(quotedRun.code).isZero();
        assertThat(quotedRun.out).contains("1 passed, 0 failed");

        Path unquoted = Files.writeString(dir.resolve("unquoted.yaml"), """
                fixtures:
                  - name: unquoted Norway
                    input:
                      jurisdiction: NO
                    expect:
                      effect: block
                      rule: block-norway
                """);

        Run unquotedRun = Run.of("test", rules.toString(), unquoted.toString());

        assertThat(unquotedRun.code).isEqualTo(2);
        assertThat(unquotedRun.err).contains("NO was read as a boolean; quote it (\"NO\")");
    }

    @Test
    void policyCommandWithoutSubcommandPrintsUsage() {
        Run run = Run.of();

        assertThat(run.code).isZero();
        assertThat(run.out).contains("test");
    }
}

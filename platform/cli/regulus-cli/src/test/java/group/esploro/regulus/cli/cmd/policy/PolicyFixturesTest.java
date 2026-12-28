package group.esploro.regulus.cli.cmd.policy;

import group.esploro.regulus.policy.language.PolicyParseException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PolicyFixturesTest {

    @Test
    void rejectsUnquotedYaml11BooleansAndNumbersInIdentifierFields() {
        assertThatThrownBy(() -> PolicyFixtures.parse(fixtureWithInput("""
                jurisdiction: NO
                """), "test.yaml"))
                .isInstanceOf(PolicyParseException.class)
                .hasMessageContaining("fixtures[0] ('f').input.jurisdiction")
                .hasMessageContaining("NO was read as a boolean; quote it (\"NO\")");

        assertThatThrownBy(() -> PolicyFixtures.parse(fixtureWithInput("""
                tenant: yes
                """), "test.yaml"))
                .isInstanceOf(PolicyParseException.class)
                .hasMessageContaining("yes was read as a boolean");

        assertThatThrownBy(() -> PolicyFixtures.parse(fixtureWithInput("""
                claims:
                  roles: [no]
                """), "test.yaml"))
                .isInstanceOf(PolicyParseException.class)
                .hasMessageContaining("no was read as a boolean");

        assertThatThrownBy(() -> PolicyFixtures.parse(fixtureWithInput("""
                claims:
                  count: 1e6
                """), "test.yaml"))
                .isInstanceOf(PolicyParseException.class)
                .hasMessageContaining("was read as a number");

        assertThatThrownBy(() -> PolicyFixtures.parse(fixtureWithInput("""
                attributes:
                  tier: 010
                """), "test.yaml"))
                .isInstanceOf(PolicyParseException.class)
                .hasMessageContaining("leading zero");
    }

    @Test
    void aQuotedNorwayJurisdictionIsKeptAsText() {
        var fixtures = PolicyFixtures.parse(fixtureWithInput("""
                jurisdiction: "NO"
                """), "test.yaml");

        assertThat(fixtures).hasSize(1);
        assertThat(fixtures.get(0).input().jurisdiction()).isEqualTo("NO");
    }

    @Test
    void attributesKeepTrueFalseAndRejectOtherYamlBooleans() {
        var fixtures = PolicyFixtures.parse(fixtureWithInput("""
                attributes:
                  active: true
                  archived: FALSE
                """), "test.yaml");

        var attributes = fixtures.get(0).input().attributes();
        assertThat(attributes.get("active")).isEqualTo("true");
        assertThat(attributes.get("archived")).isEqualTo("false");

        assertThatThrownBy(() -> PolicyFixtures.parse(fixtureWithInput("""
                attributes:
                  active: yes
                """), "test.yaml"))
                .isInstanceOf(PolicyParseException.class)
                .hasMessageContaining("is a YAML boolean; use true or false");
    }

    @Test
    void attributeNumbersAreCanonicalisedToMatchAdapterSpellings() {
        var fixtures = PolicyFixtures.parse(fixtureWithInput("""
                attributes:
                  ratio: 1.50
                  exposure: 1e3
                  offset: +5
                  total: 1_000
                """), "test.yaml");

        var attributes = fixtures.get(0).input().attributes();
        assertThat(attributes.get("ratio")).isEqualTo("1.5");
        assertThat(attributes.get("exposure")).isEqualTo("1000.0");
        assertThat(attributes.get("offset")).isEqualTo("5");
        assertThat(attributes.get("total")).isEqualTo("1000");
    }

    private static String fixtureWithInput(String inputYaml) {
        return "fixtures:\n"
                + "  - name: f\n"
                + "    input:\n"
                + inputYaml.indent(6)
                + "    expect: { effect: allow }\n";
    }
}

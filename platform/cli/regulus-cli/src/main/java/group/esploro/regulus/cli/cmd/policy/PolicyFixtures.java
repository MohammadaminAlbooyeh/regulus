package group.esploro.regulus.cli.cmd.policy;

import group.esploro.regulus.policy.language.Effect;
import group.esploro.regulus.policy.language.PolicyEvaluation;
import group.esploro.regulus.policy.language.PolicyInput;
import group.esploro.regulus.policy.language.PolicyParseException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Construct;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Loads fixture YAML files for {@code regulus policy test}.
 *
 * <pre>{@code
 * fixtures:
 *   - name: allows a UK credit decision
 *     input:
 *       tenant: acme-uk
 *       jurisdiction: UK
 *       purpose: CREDIT_DECISION
 *       target: { kind: tool, id: credit_decision }
 *       claims:
 *         roles: [credit-officer]
 *       attributes:
 *         channel: branch
 *     expect:
 *       effect: allow              # allow | block | require_confirmation
 *       rule: some-rule-id         # optional: the rule that must decide
 *       code: some_code            # optional: the decision's code
 *       clause: "UK GDPR Art. 5(1)(b)"  # optional: the cited clause
 * }</pre>
 */
final class PolicyFixtures {

    private static final Set<String> ROOT_KEYS = Set.of("fixtures");
    private static final Set<String> FIXTURE_KEYS = Set.of("name", "input", "expect");
    private static final Set<String> INPUT_KEYS = Set.of("tenant", "jurisdiction", "purpose", "target", "claims", "attributes");
    private static final Set<String> TARGET_KEYS = Set.of("kind", "id");
    private static final Set<String> EXPECT_KEYS = Set.of("effect", "rule", "code", "clause");

    /**
     * An unquoted scalar that SnakeYAML resolved to a boolean or a number. We keep the
     * original text so an identifier typo such as {@code jurisdiction: NO} can be reported
     * with the exact spelling and a quoting hint, instead of the resolved {@code false}.
     */
    private record YamlScalar(String text, boolean bool, boolean number, String canonical) {
        boolean isBoolean() {
            return bool;
        }

        boolean isNumber() {
            return number;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /**
     * Keeps the original text of plain booleans and numbers (YAML 1.1 reads {@code NO} as
     * {@code false} and {@code 010} as octal {@code 8}); quoted strings still arrive as
     * plain {@link String} values and need no special handling.
     */
    private static final class FixtureConstructor extends SafeConstructor {
        FixtureConstructor(LoaderOptions options) {
            super(options);
            // Keep SnakeYAML's own constructors so attribute numbers can be canonicalised
            // exactly as the adapters spell them (String.valueOf / Double.toString).
            Construct nativeInt = this.yamlConstructors.get(Tag.INT);
            Construct nativeFloat = this.yamlConstructors.get(Tag.FLOAT);
            Construct keepText = new Construct() {
                @Override
                public Object construct(Node node) {
                    ScalarNode scalar = (ScalarNode) node;
                    Tag tag = scalar.getTag();
                    boolean bool = Tag.BOOL.equals(tag);
                    boolean number = Tag.INT.equals(tag) || Tag.FLOAT.equals(tag);
                    String canonical = null;
                    if (number) {
                        Object resolved = (Tag.FLOAT.equals(tag) ? nativeFloat : nativeInt).construct(node);
                        canonical = String.valueOf(resolved);
                    }
                    return new YamlScalar(scalar.getValue(), bool, number, canonical);
                }

                @Override
                public void construct2ndStep(Node node, Object object) {
                    // scalars have no second step
                }
            };
            this.yamlConstructors.put(Tag.BOOL, keepText);
            this.yamlConstructors.put(Tag.INT, keepText);
            this.yamlConstructors.put(Tag.FLOAT, keepText);
        }
    }

    private PolicyFixtures() {
    }

    /**
     * The expected outcome of one fixture. Only {@code effect} is mandatory; when the others
     * are present they are compared for equality with the evaluation.
     */
    record Expectation(Effect effect, String rule, String code, String clause) {
    }

    /** One fixture case and the source it came from. */
    record Fixture(String source, String name, PolicyInput input, Expectation expect) {

        String label() {
            return source + "::" + name;
        }

        List<String> mismatches(PolicyEvaluation evaluation) {
            Objects.requireNonNull(evaluation, "evaluation");
            List<String> out = new ArrayList<>();
            if (expect.effect() != evaluation.effect()) {
                out.add("expected effect=" + expect.effect().yamlName() + ", got " + evaluation.effect().yamlName());
            }
            if (expect.rule() != null && !expect.rule().equals(evaluation.ruleId())) {
                out.add("expected rule=" + expect.rule() + ", got " + orNone(evaluation.ruleId()));
            }
            if (expect.code() != null && !expect.code().equals(evaluation.code())) {
                out.add("expected code=" + expect.code() + ", got " + orNone(evaluation.code()));
            }
            if (expect.clause() != null && !expect.clause().equals(evaluation.clause())) {
                out.add("expected clause=" + expect.clause() + ", got " + orNone(evaluation.clause()));
            }
            return List.copyOf(out);
        }

        private static String orNone(String value) {
            return value == null ? "<none>" : value;
        }
    }

    /**
     * Loads fixtures from a YAML file or every {@code *.yaml}/{@code *.yml} file under a
     * directory, recursively and in path order.
     *
     * @throws PolicyParseException when the path is missing, empty, malformed or has an invalid fixture
     */
    static List<Fixture> load(Path fileOrDirectory) {
        Objects.requireNonNull(fileOrDirectory, "fileOrDirectory");
        if (!Files.exists(fileOrDirectory)) {
            throw new PolicyParseException(fileOrDirectory + ": path does not exist");
        }
        if (Files.isRegularFile(fileOrDirectory)) {
            Path fileName = fileOrDirectory.getFileName();
            return parseFile(fileOrDirectory, fileName == null ? fileOrDirectory.toString() : fileName.toString());
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(fileOrDirectory)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(PolicyFixtures::isYaml)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new PolicyParseException(fileOrDirectory + ": cannot list directory: " + e.getMessage(), e);
        }
        if (files.isEmpty()) {
            throw new PolicyParseException(
                    fileOrDirectory + ": no fixture files (*.yaml, *.yml) found under this directory");
        }
        List<Fixture> fixtures = new ArrayList<>();
        for (Path file : files) {
            String source = fileOrDirectory.relativize(file).toString().replace('\\', '/');
            fixtures.addAll(parseFile(file, source));
        }
        return List.copyOf(fixtures);
    }

    private static List<Fixture> parseFile(Path file, String source) {
        String yaml;
        try {
            yaml = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PolicyParseException(file + ": cannot read file: " + e.getMessage(), e);
        }
        try {
            return parse(yaml, source);
        } catch (PolicyParseException e) {
            throw new PolicyParseException(file + ": " + e.getMessage(), e);
        }
    }

    static List<Fixture> parse(String yaml, String source) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(50);
        Object loaded;
        try {
            loaded = new Yaml(new FixtureConstructor(options)).load(yaml);
        } catch (YAMLException e) {
            throw new PolicyParseException("invalid YAML: " + e.getMessage(), e);
        }
        Map<String, Object> root = map(loaded, "$");
        rejectUnknown(root, ROOT_KEYS, "$");
        Object rawFixtures = root.get("fixtures");
        if (!(rawFixtures instanceof List<?> list)) {
            throw new PolicyParseException("$.fixtures: is required and must be a list");
        }
        if (list.isEmpty()) {
            throw new PolicyParseException("$.fixtures: must contain at least one fixture");
        }
        List<Fixture> fixtures = new ArrayList<>(list.size());
        Map<String, String> firstSeen = new LinkedHashMap<>();
        for (int i = 0; i < list.size(); i++) {
            String where = "fixtures[" + i + "]";
            try {
                Fixture fixture = fixture(list.get(i), source, where);
                String previous = firstSeen.putIfAbsent(fixture.name(), where);
                if (previous != null) {
                    throw new PolicyParseException(
                            where + " ('" + fixture.name() + "'): duplicate fixture name, first used at " + previous);
                }
                fixtures.add(fixture);
            } catch (PolicyParseException e) {
                throw e;
            } catch (IllegalArgumentException e) {
                throw new PolicyParseException(where + ": " + e.getMessage(), e);
            }
        }
        return List.copyOf(fixtures);
    }

    private static Fixture fixture(Object raw, String source, String where) {
        Map<String, Object> tree = map(raw, where);
        rejectUnknown(tree, FIXTURE_KEYS, where);
        String name = requiredText(tree, "name", where);
        String label = where + " ('" + name + "')";

        PolicyInput.Builder input = input(tree.get("input"), label + ".input");
        Map<String, Object> expect = requiredMap(tree, "expect", label);
        rejectUnknown(expect, EXPECT_KEYS, label + ".expect");
        return new Fixture(source, name, input.build(), expectation(expect, label + ".expect"));
    }

    private static PolicyInput.Builder input(Object raw, String where) {
        PolicyInput.Builder input = PolicyInput.builder();
        if (raw == null) {
            return input;
        }
        Map<String, Object> tree = map(raw, where);
        rejectUnknown(tree, INPUT_KEYS, where);
        input.tenant(identifierText(tree, "tenant", where));
        input.jurisdiction(identifierText(tree, "jurisdiction", where));
        input.purposeCode(identifierText(tree, "purpose", where));
        target(tree.get("target"), input, where + ".target");
        claims(tree.get("claims"), input, where + ".claims");
        attributes(tree.get("attributes"), input, where + ".attributes");
        return input;
    }

    private static void target(Object raw, PolicyInput.Builder input, String where) {
        if (raw == null) {
            return;
        }
        Map<String, Object> target = map(raw, where);
        rejectUnknown(target, TARGET_KEYS, where);
        input.target(identifierText(target, "kind", where), identifierText(target, "id", where));
    }

    private static Expectation expectation(Map<String, Object> expect, String where) {
        String effectText = requiredText(expect, "effect", where);
        Effect effect;
        try {
            effect = Effect.fromYaml(effectText);
        } catch (IllegalArgumentException e) {
            throw new PolicyParseException(where + ".effect: " + e.getMessage());
        }
        return new Expectation(effect,
                text(expect, "rule", where),
                text(expect, "code", where),
                text(expect, "clause", where));
    }

    private static void claims(Object raw, PolicyInput.Builder input, String where) {
        if (raw == null) {
            return;
        }
        map(raw, where).forEach((name, value) -> claim(name, value, input, where));
    }

    private static void claim(String name, Object value, PolicyInput.Builder input, String where) {
        if (name.isBlank()) {
            throw new PolicyParseException(where + ": claim name must not be blank");
        }
        if (value instanceof List<?> list) {
            list.forEach(item -> input.claim(name, scalarText(item, where + "." + name, true)));
            return;
        }
        input.claim(name, scalarText(value, where + "." + name, true));
    }

    private static void attributes(Object raw, PolicyInput.Builder input, String where) {
        if (raw == null) {
            return;
        }
        map(raw, where).forEach((name, value) -> {
            if (name.isBlank()) {
                throw new PolicyParseException(where + ": attribute name must not be blank");
            }
            input.attribute(name, scalarText(value, where + "." + name, false));
        });
    }

    private static boolean isYaml(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    private static Object required(Map<String, Object> tree, String key, String where) {
        Object value = tree.get(key);
        if (value == null) {
            throw new PolicyParseException(where + "." + key + ": is required");
        }
        return value;
    }

    private static String requiredText(Map<String, Object> tree, String key, String where) {
        String text = scalarText(required(tree, key, where), where + "." + key);
        if (text.isBlank()) {
            throw new PolicyParseException(where + "." + key + ": must not be blank");
        }
        return text;
    }

    private static String text(Map<String, Object> tree, String key, String where) {
        Object value = tree.get(key);
        if (value == null) {
            return null;
        }
        String text = scalarText(value, where + "." + key);
        if (text.isBlank()) {
            throw new PolicyParseException(where + "." + key + ": must not be blank");
        }
        return text;
    }

    private static String identifierText(Map<String, Object> tree, String key, String where) {
        Object value = tree.get(key);
        if (value == null) {
            return null;
        }
        String text = scalarText(value, where + "." + key, true);
        if (text.isBlank()) {
            throw new PolicyParseException(where + "." + key + ": must not be blank");
        }
        return text;
    }

    /**
     * Metadata/text scalar: an unquoted YAML boolean or number is still accepted as its
     * original text (e.g. {@code version: 2} becomes {@code "2"}), preserving existing
     * behaviour for non-identifier fields.
     */
    private static String scalarText(Object value, String where) {
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof YamlScalar ys) {
            return ys.text();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        throw new PolicyParseException(where + ": must be a string, number or boolean (quote dates and versions)");
    }

    /**
     * Condition scalar. Identifiers (tenant, jurisdiction, purpose, target, claim values)
     * must be quoted strings: an unquoted YAML 1.1 boolean ({@code NO}, {@code yes}) or
     * number ({@code 010}, {@code 1e6}) is rejected with a quoting hint. Attributes keep
     * accepting {@code true}/{@code false} but reject other YAML 1.1 boolean spellings and
     * numbers with a leading zero.
     */
    private static String scalarText(Object value, String where, boolean identifier) {
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof YamlScalar ys) {
            if (identifier) {
                String kind = ys.isBoolean() ? "a boolean" : "a number";
                throw new PolicyParseException(where + ": " + ys.text() + " was read as " + kind
                        + "; quote it (\"" + ys.text() + "\")");
            }
            // attributes: only true/false are valid booleans; reject yes/no/on/off and the like
            if (ys.isBoolean()) {
                String raw = ys.text();
                if (!"true".equalsIgnoreCase(raw) && !"false".equalsIgnoreCase(raw)) {
                    throw new PolicyParseException(where + ": " + raw
                            + " is a YAML boolean; use true or false, or quote the value");
                }
                return raw.toLowerCase(Locale.ROOT);
            }
            // attributes: reject numbers written with a leading zero (YAML 1.1 octal)
            String raw = ys.text();
            String unsigned = raw.startsWith("-") || raw.startsWith("+") ? raw.substring(1) : raw;
            if (unsigned.length() > 1 && unsigned.charAt(0) == '0'
                    && unsigned.charAt(1) >= '0' && unsigned.charAt(1) <= '9') {
                throw new PolicyParseException(where + ": " + raw
                        + " was read as a number with a leading zero; quote the value");
            }
            // Canonicalise the number the way the adapters spell it, so a policy value keeps
            // matching after parsing (1.50 -> 1.5, 1e3 -> 1000.0, +5 -> 5, 1_000 -> 1000).
            return ys.canonical();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        throw new PolicyParseException(where + ": must be a string, number or boolean (quote dates and versions)");
    }

    private static Map<String, Object> requiredMap(Map<String, Object> tree, String key, String where) {
        return map(required(tree, key, where), where + "." + key);
    }

    private static Map<String, Object> map(Object raw, String where) {
        if (!(raw instanceof Map<?, ?> rawMap)) {
            throw new PolicyParseException(where + ": must be a mapping");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new PolicyParseException(where + ": keys must be strings, found '" + entry.getKey() + "'");
            }
            out.put(key, entry.getValue());
        }
        return out;
    }

    private static void rejectUnknown(Map<String, Object> tree, Set<String> allowed, String where) {
        for (String key : tree.keySet()) {
            if (!allowed.contains(key)) {
                throw new PolicyParseException(where + ": unknown key '" + key + "' (allowed: "
                        + String.join(", ", allowed.stream().sorted().toList()) + ")");
            }
        }
    }
}

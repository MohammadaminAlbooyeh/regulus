package group.esploro.regulus.cli.cmd.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import group.esploro.regulus.observability.audit.integrity.JdbcAuditChainReader;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * {@code regulus audit verify <chain.jsonl>} or
 * {@code regulus audit verify --jdbc-url <url> [--chain-id <id>]}.
 *
 * <p>Reads sealed audit events either from a JSONL file (the default logging sink
 * format when audit integrity is enabled) or from the {@code audit_events} table
 * written by {@code DatabaseAuditSink}, and verifies that every chain is intact:
 * every event's {@code previousEventHash} matches the predecessor's
 * {@code eventHash}, every recomputed event hash matches, and {@code chainIndex}
 * is contiguous per chain id. Events from different chains in one file are
 * verified independently.
 *
 * <p>Exit codes: {@code 0} = chain verified; {@code 1} = chain tampered;
 * {@code 2} = usage, file-system, parse or database error. Auditors run this
 * against a copy of the production log or read-only database access to confirm
 * tamper-evidence offline.
 */
@Command(
        name = "verify",
        description = "Verify the integrity of an audit hash chain from a JSONL file or a Postgres audit_events table.",
        mixinStandardHelpOptions = true)
public final class AuditVerifyCommand implements Callable<Integer> {

    private static final String DB_PASSWORD_ENV = "REGULUS_DB_PASSWORD";

    private final Function<String, String> env;

    @Spec
    CommandSpec spec;

    public AuditVerifyCommand() {
        this(System::getenv);
    }

    AuditVerifyCommand(Function<String, String> env) {
        this.env = env;
    }

    @Parameters(index = "0", arity = "0..1",
            description = "Path to a JSONL audit chain file (one SealedAuditEvent per line).")
    Path chainFile;

    @Option(names = "--jdbc-url",
            description = "Postgres JDBC URL (jdbc:postgresql://host:port/db). Reads sealed events from audit_events instead of a file.")
    String jdbcUrl;

    @Option(names = "--db-user", description = "Database user for --jdbc-url.")
    String dbUser;

    @Option(names = "--db-password",
            interactive = true,
            arity = "0..1",
            prompt = "Database password: ",
            description = "Prompt for the database password without echoing it. Prefer REGULUS_DB_PASSWORD for scripts and CI; do not pass the password inline.")
    String dbPassword;

    @Option(names = "--chain-id",
            description = "Chain id to verify from --jdbc-url. Required only when the table holds more than one chain.")
    String chainId;

    @Override
    public Integer call() {
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();

        if (chainFile != null && jdbcUrl != null) {
            return usage(err, "pass either a JSONL chain file or --jdbc-url, not both");
        }
        if (chainFile == null && jdbcUrl == null) {
            return usage(err, "pass a JSONL chain file or --jdbc-url");
        }
        if (chainFile != null) {
            if (chainId != null) {
                return usage(err, "--chain-id applies only to --jdbc-url");
            }
            return verifyFile(chainFile, out, err);
        }
        return verifyDatabase(out, err);
    }

    private Integer verifyFile(Path file, PrintWriter out, PrintWriter err) {
        if (!Files.exists(file)) {
            err.println("regulus audit verify: file not found: " + file);
            return 2;
        }
        ObjectMapper mapper = mapper();
        Map<String, List<SealedAuditEvent>> chains = new LinkedHashMap<>();
        try (var lines = Files.lines(file)) {
            int lineNumber = 0;
            for (String line : (Iterable<String>) lines::iterator) {
                lineNumber++;
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                SealedAuditEvent sealed;
                try {
                    sealed = mapper.readValue(trimmed, SealedAuditEvent.class);
                } catch (Exception e) {
                    err.println("regulus audit verify: failed to parse line "
                            + lineNumber + ": " + e.getMessage());
                    return 2;
                }
                if (sealed == null) {
                    // Jackson reads a line that is just "null" as null instead of throwing.
                    err.println("regulus audit verify: failed to parse line "
                            + lineNumber + ": not a sealed audit event");
                    return 2;
                }
                chains.computeIfAbsent(sealed.chainId(), id -> new ArrayList<>()).add(sealed);
            }
        } catch (Exception e) {
            err.println("regulus audit verify: I/O error: " + e.getMessage());
            return 2;
        }
        return report(chains, out, err);
    }

    private Integer verifyDatabase(PrintWriter out, PrintWriter err) {
        try (Connection connection = openConnection()) {
            List<String> available = JdbcAuditChainReader.listChains(connection);
            String selected = (chainId == null || chainId.isBlank()) ? null : chainId.trim();
            if (selected != null && !available.contains(selected)) {
                err.println("regulus audit verify: chain not found: " + selected
                        + " (available: " + String.join(", ", available) + ")");
                return 2;
            }
            if (selected == null) {
                if (available.size() > 1) {
                    return usage(err, "audit_events holds several chains; pass --chain-id (one of: "
                            + String.join(", ", available) + ")");
                }
                if (available.isEmpty()) {
                    err.println("regulus audit verify: no events found");
                    return 2;
                }
                selected = available.get(0);
            }
            Map<String, List<SealedAuditEvent>> chains = new LinkedHashMap<>();
            chains.put(selected, JdbcAuditChainReader.readChain(connection, selected));
            return report(chains, out, err);
        } catch (SQLException e) {
            err.println("regulus audit verify: database error: " + e.getMessage());
            return 2;
        } catch (RuntimeException e) {
            err.println("regulus audit verify: failed to read audit events: " + e.getMessage());
            return 2;
        }
    }

    private Connection openConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, connectionProperties());
    }

    Properties connectionProperties() {
        Properties props = new Properties();
        if (dbUser != null && !dbUser.isBlank()) {
            props.setProperty("user", dbUser);
        }
        String password = dbPassword != null ? dbPassword : env.apply(DB_PASSWORD_ENV);
        if (password != null) {
            props.setProperty("password", password);
        }
        return props;
    }

    private Integer report(
            Map<String, List<SealedAuditEvent>> chains,
            PrintWriter out,
            PrintWriter err) {

        HashChainAuditChain verifier = new HashChainAuditChain();
        int total = 0;
        for (Map.Entry<String, List<SealedAuditEvent>> chain : chains.entrySet()) {
            total += chain.getValue().size();
            Optional<HashChainAuditChain.ChainFailure> failure = verifier.firstFailure(chain.getValue());
            if (failure.isPresent()) {
                out.println("regulus audit verify: FAILED — chain integrity broken");
                if (chains.size() > 1) {
                    out.println("  chain: " + chain.getKey());
                }
                out.println("  first broken event: chainIndex=" + failure.get().chainIndex()
                        + " reason=" + failure.get().reason().label());
                return 1;
            }
        }
        if (total == 0) {
            // A truncated or empty export must never be reported as a pass.
            err.println("regulus audit verify: no events found");
            return 2;
        }
        out.println("regulus audit verify: OK (" + total + " events)");
        return 0;
    }

    private static ObjectMapper mapper() {
        return JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .addModule(new Jdk8Module())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .build();
    }

    private static Integer usage(PrintWriter err, String message) {
        err.println("regulus audit verify: " + message);
        return 2;
    }
}

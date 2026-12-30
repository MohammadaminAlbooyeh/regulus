
package group.esploro.regulus.cli.cmd.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class AuditVerifyCommandTest {

    private final ObjectMapper mapper = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .addModule(new Jdk8Module())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();

    private AuditEvent event(String suffix) {
        return AuditEvent.builder()
                .type(AuditEvent.EventType.LLM_CALL)
                .timestamp(Instant.parse("2026-05-22T10:00:00Z"))
                .correlationId("corr-" + suffix)
                .userId("u-1")
                .operation("llm.call")
                .resource("gemini-1.5")
                .outcome(AuditEvent.Outcome.SUCCESS)
                .message(suffix)
                .build();
    }

    private Path writeChain(Path dir, List<SealedAuditEvent> events) throws Exception {
        Path file = dir.resolve("chain.jsonl");
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(file))) {
            for (SealedAuditEvent ev : events) {
                w.println(mapper.writeValueAsString(ev));
            }
        }
        return file;
    }

    @Test
    void intactChainReturnsZero(@TempDir Path tmp) throws Exception {
        HashChainAuditChain chain = new HashChainAuditChain();
        List<SealedAuditEvent> events = List.of(chain.append(event("a")), chain.append(event("b")));
        Path file = writeChain(tmp, events);

        int code = new CommandLine(new AuditVerifyCommand()).execute(file.toString());
        assertThat(code).isEqualTo(0);
    }

    @Test
    void tamperedChainReturnsOne(@TempDir Path tmp) throws Exception {
        HashChainAuditChain chain = new HashChainAuditChain();
        SealedAuditEvent ev1 = chain.append(event("a"));
        SealedAuditEvent ev2 = chain.append(event("b"));
        // Forge a wrong eventHash on the second one
        SealedAuditEvent forged = new SealedAuditEvent(
                ev2.event(), ev2.chainIndex(), ev2.previousEventHash(),
                "0".repeat(64), Optional.empty(), ev2.keyId());
        Path file = writeChain(tmp, List.of(ev1, forged));

        int code = new CommandLine(new AuditVerifyCommand()).execute(file.toString());
        assertThat(code).isEqualTo(1);
    }

    @Test
    void tamperedChainNamesFirstBrokenEvent(@TempDir Path tmp) throws Exception {
        HashChainAuditChain chain = new HashChainAuditChain();
        SealedAuditEvent ev1 = chain.append(event("a"));
        SealedAuditEvent ev2 = chain.append(event("b"));
        SealedAuditEvent forged = new SealedAuditEvent(
                ev2.event(), ev2.chainIndex(), ev2.previousEventHash(),
                "0".repeat(64), Optional.empty(), ev2.keyId());
        Path file = writeChain(tmp, List.of(ev1, forged));

        StringWriter capturedOut = new StringWriter();
        StringWriter capturedErr = new StringWriter();

        CommandLine commandLine = new CommandLine(new AuditVerifyCommand())
                .setOut(new PrintWriter(capturedOut, true))
                .setErr(new PrintWriter(capturedErr, true));

        int code = commandLine.execute(file.toString());

        assertThat(code).isEqualTo(1);
        assertThat(capturedOut.toString()).contains("chainIndex=1");
        assertThat(capturedOut.toString()).contains("event-hash mismatch");
        assertThat(capturedErr.toString()).isEmpty();
    }

    @Test
    void emptyAndWhitespaceOnlyFilesReturnTwo(@TempDir Path tmp) throws Exception {
        Path empty = tmp.resolve("empty.jsonl");
        Files.writeString(empty, "");
        Path blanks = tmp.resolve("blanks.jsonl");
        Files.writeString(blanks, "  \n\t\n\n");

        StringWriter capturedOut = new StringWriter();
        StringWriter capturedErr = new StringWriter();

        CommandLine commandLine = new CommandLine(new AuditVerifyCommand())
                .setOut(new PrintWriter(capturedOut, true))
                .setErr(new PrintWriter(capturedErr, true));

        assertThat(commandLine.execute(empty.toString())).isEqualTo(2);
        assertThat(commandLine.execute(blanks.toString())).isEqualTo(2);

        assertThat(capturedErr.toString()).contains("regulus audit verify: no events found");
        assertThat(capturedOut.toString()).isEmpty();
    }

    @Test
    void nullLineIsReportedAsAParseError(@TempDir Path tmp) throws Exception {
        Path file = writeChain(tmp, List.of(new HashChainAuditChain().append(event("a"))));
        Files.writeString(file, Files.readString(file) + "null\n");
        StringWriter capturedErr = new StringWriter();

        int code = new CommandLine(new AuditVerifyCommand())
                .setErr(new PrintWriter(capturedErr, true))
                .execute(file.toString());

        assertThat(code).isEqualTo(2);
        assertThat(capturedErr.toString())
                .contains("failed to parse line 2")
                .doesNotContain("I/O error");
    }

    @Test
    void missingFileReturnsTwo(@TempDir Path tmp) {
        int code = new CommandLine(new AuditVerifyCommand())
                .execute(tmp.resolve("nope.jsonl").toString());
        assertThat(code).isEqualTo(2);
    }

    @Test
    void chainsInOneJsonlFileAreVerifiedIndependently(@TempDir Path tmp) throws Exception {
        HashChainAuditChain a = new HashChainAuditChain("writer-a", null);
        HashChainAuditChain b = new HashChainAuditChain("writer-b", null);
        Path file = writeChain(tmp, List.of(
                a.append(event("a1")), b.append(event("b1")), a.append(event("a2"))));

        int code = new CommandLine(new AuditVerifyCommand()).execute(file.toString());

        assertThat(code).isZero();
    }

    @Test
    void gapInsideOneChainStillFails(@TempDir Path tmp) throws Exception {
        HashChainAuditChain a = new HashChainAuditChain("writer-a", null);
        SealedAuditEvent first = a.append(event("a1"));
        SealedAuditEvent second = a.append(event("a2"));
        HashChainAuditChain b = new HashChainAuditChain("writer-b", null);
        // writer-a's first event is missing, so its chain starts at index 1
        Path file = writeChain(tmp, List.of(b.append(event("b1")), second));
        assertThat(first.chainIndex()).isZero();

        int code = new CommandLine(new AuditVerifyCommand()).execute(file.toString());

        assertThat(code).isEqualTo(1);
    }

    @Test
    void noSourceReturnsTwo() {
        int code = new CommandLine(new AuditVerifyCommand()).execute();
        assertThat(code).isEqualTo(2);
    }

    @Test
    void fileAndJdbcUrlTogetherReturnsTwo(@TempDir Path tmp) throws Exception {
        Path file = writeChain(tmp, List.of(new HashChainAuditChain("writer-a", null).append(event("a"))));

        int code = new CommandLine(new AuditVerifyCommand()).execute(
                file.toString(), "--jdbc-url", "jdbc:postgresql://127.0.0.1:1/regulus");

        assertThat(code).isEqualTo(2);
    }

    @Test
    void chainIdWithoutJdbcUrlReturnsTwo(@TempDir Path tmp) throws Exception {
        Path file = writeChain(tmp, List.of(new HashChainAuditChain("writer-a", null).append(event("a"))));

        int code = new CommandLine(new AuditVerifyCommand()).execute(
                file.toString(), "--chain-id", "writer-a");

        assertThat(code).isEqualTo(2);
    }

    @Test
    void dbPasswordFlagWithoutValuePromptsFromStdin() {
        InputStream originalIn = System.in;
        PrintStream originalOut = System.out;
        ByteArrayOutputStream promptOut = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream("prompted-secret\n".getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(promptOut, true, StandardCharsets.UTF_8));

            AuditVerifyCommand cmd = new AuditVerifyCommand(Map.of("REGULUS_DB_PASSWORD", "env-secret")::get);
            new CommandLine(cmd).parseArgs(
                    "--jdbc-url", "jdbc:postgresql://127.0.0.1:5432/regulus",
                    "--db-user", "auditor",
                    "--db-password",
                    "--chain-id", "writer-a");

            assertThat(cmd.dbPassword).isEqualTo("prompted-secret");
            assertThat(cmd.chainId).isEqualTo("writer-a");
            assertThat(cmd.connectionProperties().getProperty("password")).isEqualTo("prompted-secret");
            assertThat(promptOut.toString(StandardCharsets.UTF_8)).contains("Database password:");
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
        }
    }

    @Test
    void omitsDbPasswordFlagReadsRegulusDbPasswordEnv() {
        AuditVerifyCommand cmd = new AuditVerifyCommand(Map.of("REGULUS_DB_PASSWORD", "env-secret")::get);
        new CommandLine(cmd).parseArgs(
                "--jdbc-url", "jdbc:postgresql://127.0.0.1:5432/regulus",
                "--db-user", "auditor");

        assertThat(cmd.dbPassword).isNull();
        assertThat(cmd.connectionProperties().getProperty("password")).isEqualTo("env-secret");
    }

    @Test
    void helpRecommendsEnvVarAndWarnsAgainstInlinePassword() {
        StringWriter help = new StringWriter();
        new CommandLine(new AuditVerifyCommand()).usage(new PrintWriter(help));

        assertThat(help.toString())
                .contains("REGULUS_DB_PASSWORD")
                .contains("do not pass the password inline");
    }

    @Test
    void sampleChainFixturesVerifyAndDetectTampering() {
        // Tests run with the module directory as the working directory.
        Path valid = Path.of("../../../examples/audit-chain/chain.jsonl");
        Path tampered = Path.of("../../../examples/audit-chain/chain-tampered.jsonl");
        assertThat(valid).exists();
        assertThat(tampered).exists();

        assertThat(new CommandLine(new AuditVerifyCommand()).execute(valid.toString())).isZero();
        assertThat(new CommandLine(new AuditVerifyCommand()).execute(tampered.toString())).isEqualTo(1);
    }
}

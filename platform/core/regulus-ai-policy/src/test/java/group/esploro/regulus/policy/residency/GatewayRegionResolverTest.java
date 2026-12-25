package group.esploro.regulus.policy.residency;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Replays a {@code /model/info} response recorded from a real LiteLLM proxy (see
 * {@code src/test/resources/gateway/README.md}) from a loopback server.
 */
class GatewayRegionResolverTest {

    private static final Set<String> UK = Set.of("eu-west-2", "europe-west2", "uksouth");

    private final List<String> requests = new ArrayList<>();
    private byte[] body;
    private int status = 200;
    private String servedPath = "/model/info";
    private HttpServer server;
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void start() throws IOException {
        try (var in = getClass().getResourceAsStream("/gateway/litellm-model-info.json")) {
            body = in.readAllBytes();
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            int code = path.equals(servedPath) ? status : 404;
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void resolvesBedrockByAwsRegionName() {
        assertAllowed("bedrock-london", "eu-west-2");
    }

    @Test
    void resolvesVertexByLocation() {
        assertAllowed("vertex-london", "europe-west2");
    }

    @Test
    void resolvesAzureByApiBaseHost() {
        assertAllowed("azure-uk", "uksouth");
    }

    @Test
    void blocksAnUnknownDeployment() {
        var result = resolver(Map.of()).check("local-unknown", UK);

        assertThat(result.allowed()).isFalse();
        assertThat(result.regions()).containsExactly(GatewayRegionResolver.UNKNOWN);
        assertThat(result.reason()).contains("openai/llama-3.1-8b at 10.0.0.5", "unknown region");
    }

    @Test
    void overrideUnblocksAnUnknownDeployment() {
        var result = resolver(Map.of("local-unknown", "europe-west2")).check("local-unknown", UK);

        assertThat(result.allowed()).isTrue();
        assertThat(result.regions()).containsExactly("europe-west2");
    }

    @Test
    void overrideOutsideTheAllowedRegionsStillBlocks() {
        assertThat(resolver(Map.of("local-unknown", "us-east-1")).check("local-unknown", UK).allowed()).isFalse();
    }

    @Test
    void oneOutOfRegionDeploymentBlocksTheWholeGroup() {
        // An override must not cover a deployment whose region is known.
        var result = resolver(Map.of("uk-chat", "europe-west2")).check("uk-chat", UK);

        assertThat(result.allowed()).isFalse();
        assertThat(result.regions()).containsExactly("uksouth", "us-east-1");
        assertThat(result.reason())
            .contains("bedrock/anthropic.claude-3-sonnet-20240229-v1:0 is in us-east-1")
            .doesNotContain("llm.uksouth.example.internal");
    }

    @Test
    void blocksAModelTheGatewayDoesNotList() {
        assertThat(resolver(Map.of()).check("no-such-model", UK).reason()).contains("not listed");
    }

    @Test
    void reportsTheGatewayAndAHashOfTheResponse() throws Exception {
        var result = resolver(Map.of()).check("azure-uk", UK);

        assertThat(result.gatewayUrl()).isEqualTo(url());
        assertThat(result.responseHash())
            .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
        assertThat(requests).containsExactly("/model/info Bearer test-key");
    }

    @Test
    void fallsBackToTheV1Path() {
        servedPath = "/v1/model/info";

        assertAllowed("azure-uk", "uksouth");
    }

    @Test
    void reusesAResponseOnlyWithinTheTtl() {
        var resolver = resolver(Map.of());
        resolver.check("azure-uk", UK);
        now = now.plusSeconds(59);
        resolver.check("azure-uk", UK);
        assertThat(requests).hasSize(1);

        now = now.plusSeconds(1);
        status = 500;
        var result = resolver.check("azure-uk", UK);

        assertThat(requests).hasSize(2);
        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("HTTP 500");
        assertThat(result.responseHash()).isNull();
    }

    @Test
    void blocksWhenTheResponseIsNotModelInfo() {
        body = "{}".getBytes(StandardCharsets.UTF_8);

        assertThat(resolver(Map.of()).check("azure-uk", UK).allowed()).isFalse();
    }

    @Test
    void rejectsAGatewayUrlCarryingCredentials() {
        assertThatThrownBy(() -> new GatewayRegionResolver(
                "https://user:secret@gateway.example", null, Duration.ofSeconds(60), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("secret");
    }

    @Test
    void rejectsAGatewayUrlThatIsNotHttp() {
        assertThatThrownBy(() -> new GatewayRegionResolver(
                "ftp://gw.internal", null, Duration.ofSeconds(60), Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private void assertAllowed(String model, String region) {
        var result = resolver(Map.of()).check(model, UK);

        assertThat(result.reason()).isNull();
        assertThat(result.allowed()).isTrue();
        assertThat(result.regions()).containsExactly(region);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private GatewayRegionResolver resolver(Map<String, String> overrides) {
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        };
        return new GatewayRegionResolver(url(), "test-key", Duration.ofSeconds(60), overrides, clock);
    }
}

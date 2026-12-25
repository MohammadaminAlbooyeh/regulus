package group.esploro.regulus.policy.residency;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Works out which regions a model name can be routed to behind an LLM gateway, from the
 * gateway's LiteLLM-compatible {@code GET /model/info}.
 *
 * <p>Each deployment's region is its {@code aws_region_name}, else its {@code vertex_location},
 * else whatever {@link DataResidencyEnforcer} recognises in its {@code api_base} host, else
 * {@value #UNKNOWN}. A model name is allowed only if <em>every</em> deployment behind it is in an
 * allowed region, because the gateway may route to any of them. A manual override for the model
 * name stands in for unknown deployments only, never for a known out-of-region one.
 *
 * <p>Fails closed: a gateway that cannot be read, or a model it does not list, is blocked. A
 * response is reused for at most the configured TTL and is never served after that.
 *
 * <p>Only what {@code /model/info} reports is checked. Router fallbacks from one model name to
 * another are not part of that response.
 */
public class GatewayRegionResolver {

    /** Region of a deployment whose location cannot be determined. */
    public static final String UNKNOWN = "unknown";

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String gatewayUrl;
    private final String apiKey;
    private final Duration ttl;
    private final Map<String, String> overrides;
    private final Clock clock;
    // Redirects are not followed, so the bearer key only goes to the configured URL.
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    private Snapshot cached;

    /**
     * @param gatewayUrl base URL of the gateway, without credentials
     * @param apiKey     bearer key for {@code /model/info}, or null if the gateway needs none
     * @param ttl        how long a response is reused
     * @param overrides  model name to region, for deployments that resolve to {@value #UNKNOWN}
     */
    public GatewayRegionResolver(String gatewayUrl, String apiKey, Duration ttl, Map<String, String> overrides) {
        this(gatewayUrl, apiKey, ttl, overrides, Clock.systemUTC());
    }

    GatewayRegionResolver(String gatewayUrl, String apiKey, Duration ttl, Map<String, String> overrides,
                          Clock clock) {
        URI uri = URI.create(Objects.requireNonNull(gatewayUrl, "gatewayUrl"));
        boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
        if (!web || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null) {
            // The URL is written to the audit trail, so it must not be able to carry a secret.
            throw new IllegalArgumentException(
                "Gateway URL must be an http(s) URL with a host and no credentials or query");
        }
        this.gatewayUrl = gatewayUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.overrides = Map.copyOf(overrides);
        this.clock = clock;
    }

    /**
     * Check every deployment behind a model name against the allowed regions.
     *
     * @param modelName      the gateway model name about to be called
     * @param allowedRegions regions the call may be processed in
     * @return the decision, with the response hash it was based on
     */
    public Resolution check(String modelName, Set<String> allowedRegions) {
        Snapshot snapshot;
        try {
            snapshot = snapshot();
        } catch (IOException e) {
            return blocked(modelName, Set.of(), "Cannot read /model/info from the gateway: " + e.getMessage(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return blocked(modelName, Set.of(), "Interrupted while reading /model/info from the gateway", null);
        }

        List<Deployment> deployments = snapshot.models().get(modelName);
        if (deployments == null) {
            return blocked(modelName, Set.of(),
                "Model " + modelName + " is not listed by the gateway", snapshot.hash());
        }

        Set<String> regions = new LinkedHashSet<>();
        List<String> problems = new ArrayList<>();
        for (Deployment deployment : deployments) {
            String region = deployment.region();
            if (UNKNOWN.equals(region)) {
                region = overrides.getOrDefault(modelName, UNKNOWN);
            }
            regions.add(region);
            if (UNKNOWN.equals(region)) {
                problems.add(deployment.description() + " is in an unknown region");
            } else if (!allowedRegions.contains(region)) {
                problems.add(deployment.description() + " is in " + region + ", which is not allowed");
            }
        }
        if (!problems.isEmpty()) {
            return blocked(modelName, regions,
                "Model " + modelName + " is blocked: " + String.join("; ", problems), snapshot.hash());
        }
        return new Resolution(modelName, true, regions, null, gatewayUrl, snapshot.hash());
    }

    private Resolution blocked(String modelName, Set<String> regions, String reason, String hash) {
        return new Resolution(modelName, false, regions, reason, gatewayUrl, hash);
    }

    private synchronized Snapshot snapshot() throws IOException, InterruptedException {
        Instant now = clock.instant();
        if (cached == null || !now.isBefore(cached.expires())) {
            cached = null;
            byte[] body = fetch();
            cached = new Snapshot(parse(body), sha256(body), now.plus(ttl));
        }
        return cached;
    }

    private byte[] fetch() throws IOException, InterruptedException {
        HttpResponse<byte[]> response = get("/model/info");
        if (response.statusCode() == 404) {
            response = get("/v1/model/info");
        }
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode());
        }
        return response.body();
    }

    private HttpResponse<byte[]> get(String path) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(gatewayUrl + path)).timeout(TIMEOUT);
        if (apiKey != null && !apiKey.isBlank()) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static Map<String, List<Deployment>> parse(byte[] body) throws IOException {
        JsonNode data = JSON.readTree(body).path("data");
        if (!data.isArray()) {
            throw new IOException("response has no \"data\" array");
        }
        Map<String, List<Deployment>> models = new LinkedHashMap<>();
        for (JsonNode entry : data) {
            String name = text(entry.path("model_name"));
            if (name == null) {
                // Skipping it could hide an out-of-region deployment.
                throw new IOException("response has a deployment without a \"model_name\"");
            }
            models.computeIfAbsent(name, key -> new ArrayList<>()).add(deployment(entry.path("litellm_params")));
        }
        return models;
    }

    private static Deployment deployment(JsonNode params) {
        String model = Objects.requireNonNullElse(text(params.path("model")), "unnamed model");
        String host = host(text(params.path("api_base")));
        String region = text(params.path("aws_region_name"));
        if (region == null) {
            region = text(params.path("vertex_location"));
        }
        if (region == null) {
            region = DataResidencyEnforcer.extractRegionFromEndpoint(host);
        }
        // "os.environ/NAME" is an unexpanded reference, not a region.
        if (region == null || region.startsWith("os.environ/")) {
            region = UNKNOWN;
        }
        String description = "deployment " + model + (host == null ? "" : " at " + host);
        return new Deployment(description, region);
    }

    /** Only the host is used: a region name in a path or query says nothing about location. */
    private static String host(String apiBase) {
        if (apiBase == null) {
            return null;
        }
        try {
            return URI.create(apiBase).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String text(JsonNode node) {
        return node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The outcome of a check.
     *
     * @param modelName    the model that was checked
     * @param allowed      whether every deployment is in an allowed region
     * @param regions      regions found, after overrides
     * @param reason       why it was blocked, naming each deployment at fault; null if allowed
     * @param gatewayUrl   the gateway that was asked
     * @param responseHash SHA-256 (hex) of the {@code /model/info} body used; null if none was read
     */
    public record Resolution(String modelName, boolean allowed, Set<String> regions, String reason,
                             String gatewayUrl, String responseHash) {}

    private record Deployment(String description, String region) {}

    private record Snapshot(Map<String, List<Deployment>> models, String hash, Instant expires) {}
}

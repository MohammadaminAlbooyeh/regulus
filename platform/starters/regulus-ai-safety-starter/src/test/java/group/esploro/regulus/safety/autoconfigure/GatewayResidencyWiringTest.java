package group.esploro.regulus.safety.autoconfigure;

import com.sun.net.httpserver.HttpServer;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.AuditLogger;
import group.esploro.regulus.policy.residency.DataResidencyEnforcer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayResidencyWiringTest {

    private final List<AuditEvent> events = new ArrayList<>();
    private HttpServer gateway;

    @BeforeEach
    void startGateway() throws IOException {
        byte[] body;
        try (var in = getClass().getResourceAsStream("/litellm-model-info.json")) {
            body = in.readAllBytes();
        }
        gateway = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gateway.createContext("/model/info", exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        gateway.start();
    }

    @AfterEach
    void stopGateway() {
        gateway.stop(0);
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SafetyAutoConfiguration.class))
            .withPropertyValues(
                "regulus.ai.safety.data-residency.enabled=true",
                "regulus.ai.safety.data-residency.allowed-regions=europe-west2,eu-west-2,uksouth",
                "regulus.ai.safety.data-residency.gateway.url=http://127.0.0.1:"
                    + gateway.getAddress().getPort());
    }

    private ApplicationContextRunner audited() {
        AuditLogger logger = new AuditLogger();
        logger.addSink(events::add);
        return runner().withBean(AuditLogger.class, () -> logger);
    }

    @Test
    void allowsAndAuditsAModelWhoseDeploymentsAreAllInRegion() {
        audited().run(context -> {
            var resolution = context.getBean(DataResidencyEnforcer.class).checkModel("bedrock-london");

            assertThat(resolution.allowed()).isTrue();
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo(AuditEvent.EventType.POLICY_EVALUATION);
                assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.SUCCESS);
                assertThat(event.details())
                    .containsEntry("modelInfoSha256", resolution.responseHash())
                    .containsEntry("gatewayUrl", resolution.gatewayUrl())
                    .containsEntry("regions", List.of("eu-west-2"));
            });
        });
    }

    @Test
    void blocksAndAuditsAModelWithAnOutOfRegionDeployment() {
        audited().run(context -> {
            var resolution = context.getBean(DataResidencyEnforcer.class).checkModel("uk-chat");

            assertThat(resolution.allowed()).isFalse();
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo(AuditEvent.EventType.POLICY_VIOLATION);
                assertThat(event.outcome()).isEqualTo(AuditEvent.Outcome.BLOCKED);
                assertThat(event.message()).contains("us-east-1");
            });
        });
    }

    @Test
    void appliesAnOverrideFromConfiguration() {
        audited()
            .withPropertyValues("regulus.ai.safety.data-residency.gateway.overrides.local-unknown=uksouth")
            .run(context -> assertThat(context.getBean(DataResidencyEnforcer.class)
                .checkModel("local-unknown").allowed()).isTrue());
    }

    @Test
    void refusesToStartWithoutAnAuditLogger() {
        runner().run(context -> assertThat(context).getFailure()
            .rootCause().hasMessageContaining("no AuditLogger"));
    }
}

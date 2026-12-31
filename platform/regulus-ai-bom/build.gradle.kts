plugins {
    `java-platform`
}

javaPlatform {
    allowDependencies()
}

dependencies {
    api(platform("org.springframework.boot:spring-boot-dependencies:3.3.0"))

    // ADK version comes from adkVersion in the root gradle.properties (the only place it
    // is set); -PadkVersion=X overrides it. The nightly workflow uses that for drift detection.
    val adkVersion: String = providers.gradleProperty("adkVersion").get()
    // Jackson 3 floor, from jackson3MinVersion in the root gradle.properties.
    val jackson3MinVersion: String = providers.gradleProperty("jackson3MinVersion").get()

    constraints {
        // Published artefacts deliberately kept out of this BOM:
        //   - group.esploro:regulus-compliance-gradle-plugin is a Gradle plugin published to
        //     the Gradle Plugin Portal, not an application library.
        //   - group.esploro:regulus-ai-bom is this BOM itself.
        // Every other module published by `./gradlew publishToMavenLocal` has a constraint below.

        // Google Agent Development Kit — primary runtime
        api("com.google.adk:google-adk:$adkVersion")
        api("com.google.adk:google-adk-dev:$adkVersion")

        // LangChain4j — alternative runtime, retained for legacy paths
        api("dev.langchain4j:langchain4j:1.25.0")
        api("dev.langchain4j:langchain4j-core:1.25.0")
        api("dev.langchain4j:langchain4j-spring-boot-starter:1.25.0-beta35")
        api("dev.langchain4j:langchain4j-open-ai:1.25.0")
        api("dev.langchain4j:langchain4j-anthropic:1.25.0")
        api("dev.langchain4j:langchain4j-vertex-ai-gemini:1.25.0-beta35")
        api("dev.langchain4j:langchain4j-azure-open-ai:1.25.0")
        api("dev.langchain4j:langchain4j-ollama:1.25.0")
        api("dev.langchain4j:langchain4j-embeddings:1.25.0-beta35")

        // Regulus Platform Modules — ADK extension surface
        api("group.esploro:regulus-ai-adk-plugins:${project.version}")
        api("group.esploro:regulus-ai-adk-services:${project.version}")
        api("group.esploro:regulus-ai-adk-a2a:${project.version}")
        api("group.esploro:regulus-ai-compliance:${project.version}")
        api("group.esploro:regulus-ai-governance:${project.version}")
        api("group.esploro:regulus-ai-grc-adapters:${project.version}")
        api("group.esploro:regulus-ai-adk-spring-boot-starter:${project.version}")
        api("group.esploro:regulus-ai-identity-oidc-spring-boot-starter:${project.version}")
        api("group.esploro:regulus-cli:${project.version}")

        // Regulus Platform Modules — canonical identity (leaf)
        api("group.esploro:regulus-ai-identity:${project.version}")
        api("group.esploro:regulus-ai-identity-bridge:${project.version}")

        // Regulus Platform Modules — existing
        api("group.esploro:regulus-ai-agents-spring-boot-starter:${project.version}")
        api("group.esploro:regulus-ai-governance-starter:${project.version}")
        api("group.esploro:regulus-ai-safety-starter:${project.version}")
        api("group.esploro:regulus-ai-policy:${project.version}")
        api("group.esploro:regulus-ai-policy-language:${project.version}")
        api("group.esploro:regulus-ai-privacy:${project.version}")
        api("group.esploro:regulus-ai-langchain4j:${project.version}")
        api("group.esploro:regulus-ai-kill-switch:${project.version}")
        api("group.esploro:regulus-ai-observability:${project.version}")
        api("group.esploro:regulus-ai-llm:${project.version}")
        api("group.esploro:regulus-ai-model-registry:${project.version}")
        api("group.esploro:regulus-ai-persistence:${project.version}")

        // Spring Boot Starters
        api("org.springframework.boot:spring-boot-starter-aop")
        api("org.springframework.boot:spring-boot-starter-validation")
        api("org.springframework.boot:spring-boot-starter-actuator")
        api("org.springframework.boot:spring-boot-configuration-processor")

        // Resilience
        api("io.github.resilience4j:resilience4j-spring-boot3:2.2.0")
        api("io.github.resilience4j:resilience4j-circuitbreaker:2.2.0")
        api("io.github.resilience4j:resilience4j-ratelimiter:2.2.0")
        api("io.github.resilience4j:resilience4j-micrometer:2.2.0")

        // Observability
        api("io.micrometer:micrometer-core:1.13.0")
        api("io.micrometer:micrometer-registry-prometheus:1.13.0")
        api("io.opentelemetry:opentelemetry-api:1.38.0")
        api("io.opentelemetry:opentelemetry-sdk:1.38.0")
        api("io.opentelemetry.instrumentation:opentelemetry-spring-boot-starter:2.4.0-alpha")

        // Kafka for audit logging
        api("org.springframework.kafka:spring-kafka:3.2.0")

        // JSON processing
        api("com.jayway.jsonpath:json-path:2.9.0")
        api("com.fasterxml.jackson.core:jackson-databind:2.17.0")
        // Jackson 3, which Regulus code does not use: Google ADK brings it in through the
        // MCP SDK (mcp-json-jackson3), which on its own resolves 3.0.3. These raise it to
        // the floor in gradle.properties (#426); the jackson3Floor check guards it.
        api("tools.jackson.core:jackson-core:$jackson3MinVersion")
        api("tools.jackson.core:jackson-databind:$jackson3MinVersion")
        api("tools.jackson.dataformat:jackson-dataformat-yaml:$jackson3MinVersion")
        // Guava, which Google ADK brings in (through google-auth-library) at 33.5.0-jre. This
        // raises it to the first -jre release with the fix for CVE-2026-102554 (#427).
        api("com.google.guava:guava:33.7.2-jre")

        // Validation
        api("org.hibernate.validator:hibernate-validator:8.0.1.Final")

        // Testing
        api("org.springframework.boot:spring-boot-starter-test")
        api("org.assertj:assertj-core:3.25.3")
        api("org.mockito:mockito-core:5.11.0")
    }
}

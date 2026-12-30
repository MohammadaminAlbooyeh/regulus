plugins {
    `java-library`
    id("io.spring.dependency-management") version "1.1.5"
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:3.3.0")
    }
}

dependencies {
    api(platform(project(":platform:regulus-ai-bom")))

    api(project(":platform:core:regulus-ai-governance"))
    api(project(":platform:core:regulus-ai-compliance"))
    // The audit chain export an mpl interaction record links into: the same sealed-event JSONL
    // and verifier `regulus audit verify` uses (SealedAuditEvent, HashChainAuditChain).
    implementation(project(":platform:core:regulus-ai-observability"))

    // Vendor adapters use the JDK's built-in java.net.http.HttpClient so the
    // module stays light and Spring-agnostic. Reliable delivery (outbox, retry,
    // dead-letter) is in group.esploro.regulus.grc.delivery.

    implementation("com.fasterxml.jackson.core:jackson-databind")
    // Required to serialise java.time.Instant in the GrcEvidenceEnvelope.
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    // SealedAuditEvent holds an Optional<String> signature.
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jdk8")
    implementation("org.slf4j:slf4j-api")

    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")

    testCompileOnly("org.projectlombok:lombok")
    testAnnotationProcessor("org.projectlombok:lombok")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testImplementation("org.assertj:assertj-core:3.25.3")
    testImplementation("org.mockito:mockito-core:5.11.0")
    testImplementation("org.wiremock:wiremock-standalone:3.9.1")
}

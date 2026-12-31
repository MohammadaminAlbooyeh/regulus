plugins {
    id("io.spring.dependency-management") version "1.1.5" apply false
    // Publishes to Maven Central via the new Central Portal
    // (central.sonatype.com). Replaces the OSSRH-only
    // io.github.gradle-nexus.publish-plugin we used before OSSRH
    // sunset on 30 June 2025.
    id("com.vanniktech.maven.publish") version "0.36.0" apply false
    // Pinned at the root so the Vanniktech plugin can see the Kotlin
    // plugin classes when it's applied to the same Kotlin module.
    kotlin("jvm") version "2.2.0" apply false
}

group = "group.esploro"
version = providers.gradleProperty("regulusVersion").getOrElse("0.1.0-SNAPSHOT")

allprojects {
    group = "group.esploro"
    version = rootProject.version

    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

subprojects {
    val isBom = name == "regulus-ai-bom"
    val isExample = path.startsWith(":examples")
    val isPlatform = path.startsWith(":platform")
    val isGradlePlugin = path.startsWith(":platform:gradle-plugin")

    if (!isBom && !isExample) {
        apply(plugin = "java-library")

        configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }

        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.compilerArgs.add("-parameters")
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }

        // Gradle 9 no longer loads the JUnit Platform launcher implicitly; declare it.
        // The JUnit BOM keeps the launcher in step with junit-jupiter in modules that do not
        // import the Spring Boot BOM.
        dependencies {
            "testImplementation"(platform("org.junit:junit-bom:5.10.2"))
            "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
        }

        // Javadoc is best-effort while the API surfaces are stabilising.
        // Tightened back up post-1.0.
        tasks.withType<Javadoc>().configureEach {
            (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")
        }
    }

    // Every shipped platform module (libraries, starters, the Gradle plugin, the CLI and the
    // control-plane server; not the BOM or the benchmarks) writes its resolved runtime classpath
    // as a Gradle-format lockfile under build/osv/, which the dependency-scan CI job hands to
    // OSV-Scanner. It is only written on request and never committed or published.
    if (isPlatform && name.startsWith("regulus-") && !isBom) {
        val runtimeGraph = configurations.named("runtimeClasspath")
            .flatMap { it.incoming.resolutionResult.rootComponent }
        val lockfile = rootProject.layout.buildDirectory.file("osv/${project.name}/gradle.lockfile")
        tasks.register("osvLockfile") {
            group = "verification"
            description = "Writes the resolved runtime classpath to build/osv/<module>/gradle.lockfile for OSV-Scanner."
            outputs.file(lockfile)
            outputs.upToDateWhen { false }
            doLast {
                val coordinates = sortedSetOf<String>()
                val seen = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
                val queue = ArrayDeque(listOf(runtimeGraph.get()))
                while (queue.isNotEmpty()) {
                    val component = queue.removeFirst()
                    if (!seen.add(component.id)) continue
                    val id = component.id
                    if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                        coordinates.add("${id.group}:${id.module}:${id.version}=runtimeClasspath")
                    }
                    component.dependencies
                        .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                        .forEach { queue.addLast(it.selected) }
                }
                val file = lockfile.get().asFile
                file.parentFile.mkdirs()
                file.writeText(
                    buildString {
                        appendLine("# Resolved runtimeClasspath, written by the osvLockfile task for OSV-Scanner.")
                        appendLine("# Not used for dependency locking; regenerated on every run.")
                        coordinates.forEach { appendLine(it) }
                        appendLine("empty=")
                    }
                )
            }
        }
    }

    // Jackson 3 floor (#426). Google ADK brings Jackson 3 (tools.jackson) in through the MCP
    // SDK; the BOM constrains it to jackson3MinVersion from gradle.properties. This check
    // fails the build if any shipped module's runtime or test runtime classpath still
    // resolves a tools.jackson artefact below that version, or a jackson-annotations below
    // jacksonAnnotationsVersion next to Jackson 3, for example after an ADK bump or if the
    // BOM constraint is dropped. It runs as part of `./gradlew check` (and so `build`).
    // Jackson 3 loads jackson-annotations 2.x and needs a recent one (see
    // jacksonAnnotationsVersion in gradle.properties). The Spring dependency-management
    // plugin pins every managed version, so without this the Spring Boot 3.3.0 BOM keeps
    // jackson-annotations at 2.17.1 and the MCP SDK's Jackson 3 mapper fails to load. Newer
    // jackson-annotations releases also work with the Jackson 2.17 databind Regulus uses.
    val jacksonAnnotationsVersion = providers.gradleProperty("jacksonAnnotationsVersion").get()
    pluginManager.withPlugin("io.spring.dependency-management") {
        configure<io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension> {
            dependencies {
                dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonAnnotationsVersion")
            }
        }
    }

    if (isPlatform && name.startsWith("regulus-") && !isBom) {
        val jackson3MinVersion = providers.gradleProperty("jackson3MinVersion").get()
        val graphs = listOf("runtimeClasspath", "testRuntimeClasspath").map { configName ->
            configName to configurations.named(configName)
                .flatMap { it.incoming.resolutionResult.rootComponent }
        }
        val jackson3Floor = tasks.register("jackson3Floor") {
            group = "verification"
            description = "Fails if a Jackson 3 (tools.jackson) artefact below $jackson3MinVersion, " +
                "or a jackson-annotations too old for it, resolves."
            doLast {
                fun parts(version: String): List<Int> =
                    version.split('.', '-').take(3).map { it.toIntOrNull() ?: 0 }
                fun below(version: String, floor: String): Boolean {
                    val v = parts(version)
                    val f = parts(floor)
                    for (i in 0 until maxOf(v.size, f.size)) {
                        val a = v.getOrElse(i) { 0 }
                        val b = f.getOrElse(i) { 0 }
                        if (a != b) return a < b
                    }
                    return false
                }
                val offending = sortedSetOf<String>()
                graphs.forEach { (configName, root) ->
                    val seen = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
                    val queue = ArrayDeque(listOf(root.get()))
                    var hasJackson3 = false
                    var annotations: String? = null
                    while (queue.isNotEmpty()) {
                        val component = queue.removeFirst()
                        if (!seen.add(component.id)) continue
                        val id = component.id
                        if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                            if (id.group == "tools.jackson" || id.group.startsWith("tools.jackson.")) {
                                hasJackson3 = true
                                if (below(id.version, jackson3MinVersion)) {
                                    offending.add("${id.group}:${id.module}:${id.version} ($configName)")
                                }
                            }
                            if (id.group == "com.fasterxml.jackson.core" && id.module == "jackson-annotations") {
                                annotations = id.version
                            }
                        }
                        component.dependencies
                            .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                            .forEach { queue.addLast(it.selected) }
                    }
                    val annotationsVersion = annotations
                    if (hasJackson3 && annotationsVersion != null && below(annotationsVersion, jacksonAnnotationsVersion)) {
                        offending.add(
                            "com.fasterxml.jackson.core:jackson-annotations:$annotationsVersion ($configName; " +
                                "Jackson 3 needs $jacksonAnnotationsVersion or later)"
                        )
                    }
                }
                if (offending.isNotEmpty()) {
                    throw GradleException(
                        "Jackson 3 floor not met in ${project.path} (tools.jackson $jackson3MinVersion+, " +
                            "jackson-annotations $jacksonAnnotationsVersion+):\n  " +
                            offending.joinToString("\n  ") +
                            "\nSee jackson3MinVersion and jacksonAnnotationsVersion in gradle.properties."
                    )
                }
            }
        }
        tasks.named("check") { dependsOn(jackson3Floor) }
    }

    // Publish every platform/* module (incl. BOM) to Maven Central, EXCEPT:
    //   - the Gradle plugin module (uses plugin-publish for the Gradle Plugin Portal)
    //   - the CLI module (distributed as a fat jar via GitHub Releases; not a library)
    //   - the control-plane server (an application, run as a fat jar; not a library)
    // The Vanniktech plugin handles bundle assembly, GPG signing, POST to the
    // Portal API, validation polling, and auto-release.
    // Container projects (:platform, :platform:core, ...) have no sources and are
    // not published: only the regulus-* modules and the BOM are.
    val isCli = path == ":platform:cli:regulus-cli"
    val isServer = path == ":platform:server:regulus-server"
    val isLeafModule = name.startsWith("regulus-")
    if (isPlatform && isLeafModule && !isGradlePlugin && !isCli && !isServer) {
        apply(plugin = "com.vanniktech.maven.publish")

        configure<com.vanniktech.maven.publish.MavenPublishBaseExtension> {
            publishToMavenCentral(automaticRelease = true)
            signAllPublications()

            coordinates("group.esploro", project.name, project.version.toString())

            pom {
                name.set("Regulus — ${project.name}")
                description.set("EU & UK compliance plane for Google ADK — module: ${project.name}")
                inceptionYear.set("2026")
                url.set("https://github.com/esploro-group/regulus")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("esploro-group")
                        name.set("Skelf Research Limited")
                        email.set("hello@esploro.group")
                    }
                }
                scm {
                    connection.set("scm:git:git@github.com:esploro-group/regulus.git")
                    developerConnection.set("scm:git:git@github.com:esploro-group/regulus.git")
                    url.set("https://github.com/esploro-group/regulus")
                }
            }
        }
    }
}

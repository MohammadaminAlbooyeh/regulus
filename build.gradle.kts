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

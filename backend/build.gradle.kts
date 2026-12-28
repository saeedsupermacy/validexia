plugins {
    java
    id("org.springframework.boot") version "4.1.2"
    id("com.diffplug.spotless") version "8.1.0"
}

group = "com.validexia"
version = "0.1.0-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

repositories {
    mavenCentral()
}

// Static analysis pins (M02-1 v2.6 §1). Error Prone is wired manually (javac
// plugin) because the ltgt Gradle plugin has no release verified against this
// matrix; the wiring below is the documented manual setup, warnings stage only:
// -XepAllErrorsAsWarnings means no check can fail the build in this mission.
val errorProneVersion = "2.50.0"
val nullAwayVersion = "0.14.3"

configurations {
    create("errorprone")
}

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.1.2"))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.postgresql:postgresql")
    // M3.49 (finding F-01): springdoc-openapi was removed. Nothing in the codebase used it (no
    // annotations, no config), but its auto-configuration served /swagger-ui and /v3/api-docs
    // unauthenticated — verified live against the pre-fix jar (both 200, full API schema). The
    // API schema is not published; do not re-add an OpenAPI UI dependency without an
    // authentication gate and a founder decision. Jackson 2 below was previously only a
    // transitive dependency of springdoc while application code imports it directly — it is
    // now declared honestly. (Jackson 3, tools.jackson, arrives with the Boot web stack;
    // consolidating the two is a separate reviewed slice.)
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11.1")

    // PDF text extraction for the documents slice (migration V13): one text record per page, so a
    // citation can be pinned to the page it came from. Apache License 2.0.
    implementation("org.apache.pdfbox:pdfbox:3.0.8")

    "errorprone"("com.google.errorprone:error_prone_core:$errorProneVersion")
    "errorprone"("com.uber.nullaway:nullaway:$nullAwayVersion")

    testImplementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("com.tngtech.archunit:archunit:1.5.1")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
    options.encoding = "UTF-8"
    if (name == "compileJava") {
        options.annotationProcessorPath = configurations.getByName("errorprone")
        options.compilerArgs.addAll(
            listOf(
                // Error Prone rejects Gradle's default INIT policy (CI catch, 2026-11-10).
                "--should-stop=ifError=FLOW",
                "-XDcompilePolicy=simple",
                "-XDaddTypeAnnotationsToSymbol=true",
                "-Xplugin:ErrorProne -XepAllErrorsAsWarnings" +
                    " -Xep:NullAway:WARN" +
                    " -XepOpt:NullAway:AnnotatedPackages=com.validexia" +
                    " -XepOpt:NullAway:HandleTestAssertionLibraries=true",
            )
        )
        options.isFork = true
        options.forkOptions.jvmArgs!!.addAll(
            listOf(
                "--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
                "--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
            )
        )
    }
}

spotless {
    java {
        googleJavaFormat("1.28.0")
        targetExclude("build/**")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
    }
}

tasks.named<Test>("test") {
    // The live evaluation harness (com.validexia.ai.eval) calls the real model provider and is
    // excluded from the default suite entirely — it neither runs nor counts as skipped here.
    // It runs only through the liveEval task below.
    exclude("com/validexia/ai/eval/**")
}

// Live Vendor Intelligence Brief evaluation (backend/docs/ai/LIVE-EVAL.md): real provider calls
// against synthetic records only, behind the harness's own counting guard (hard cap 12). Run
// manually via the workflow_dispatch GitHub Actions workflow, or locally with the VALIDEXIA_AI_*
// environment set. Deliberately NOT wired into check or build.
val liveEval by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Runs the live Vendor Intelligence Brief evaluation against the real model provider" +
            " (synthetic records only; requires VALIDEXIA_AI_API_KEY and VALIDEXIA_AI_MODEL)."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include("com/validexia/ai/eval/**")
    dependsOn(tasks.named("testClasses"))
}

// Release-hygiene gate (spec §1/§9): refuse pre-release dependency versions.
val verifyDependencyPins by tasks.registering {
    group = "verification"
    description = "Fails if any resolved runtime/test dependency is a SNAPSHOT, milestone, RC, alpha or beta."
    doLast {
        val bad = mutableListOf<String>()
        val pattern = Regex("(?i)(snapshot|-m\\d|-rc\\d|\\.m\\d|alpha|beta)")
        listOf("runtimeClasspath", "testRuntimeClasspath").forEach { cfgName ->
            configurations.getByName(cfgName).resolvedConfiguration.resolvedArtifacts.forEach { art ->
                val v = art.moduleVersion.id
                if (pattern.containsMatchIn(v.version)) {
                    bad += "${v.group}:${v.name}:${v.version} ($cfgName)"
                }
            }
        }
        if (bad.isNotEmpty()) {
            throw GradleException("Pre-release dependencies are forbidden:\n" + bad.joinToString("\n"))
        }
    }
}

tasks.named("check") {
    dependsOn(verifyDependencyPins)
}

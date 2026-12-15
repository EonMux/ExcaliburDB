// Root build configuration
plugins {
    `java-library`
    jacoco
    id("com.gradleup.shadow") version "9.6.1" apply false
}

// Maven Central namespaces are claimed by domain, and eonmux.com is the one this project can
// prove. The sources sit under com.eonmux.excalibur; the coordinate stops at com.eonmux because
// every artifact id already begins with excalibur-, and com.eonmux.excalibur:excalibur-store
// would say it twice.
group = "com.eonmux"
version = "1.0.0-SNAPSHOT"

/** Stated once; every published POM's url and scm entries read from here. */
val PROJECT_URL = "https://github.com/EonMux/ExcaliburDB"

// Publishing, declared once for every module an embedder can depend on.
//
// Presence in this map is what makes a module publishable, and the description is the one
// the POM carries. A module either applies `maven-publish` here with a publication or not at
// all: one with the plugin and no publication owns a publishToMavenLocal task that installs
// nothing while looking installable in a task listing. And the map has to hold every module
// an embedded node needs at run time -- excalibur-store, excalibur-query and excalibur-vector
// among them -- or what installs cannot be assembled into a working dependency.
//
// Absent by intent: excalibur-bench is a JMH harness whose entry points are benchmark runs,
// excalibur-integration and excalibur-test-bootstrap exist only for the test classpath, and
// excalibur-fsck and excalibur-backup are commands run against a stopped data directory
// rather than libraries anything would compile against, and excalibur-coverage is the
// build's own coverage reporting, run by the tasks at the end of this file.
val publishedModules = mapOf(
    "excalibur-config" to "Configuration loading and validation",
    "excalibur-metrics" to "Metrics registry and instrumentation",
    "excalibur-core" to "Core primitives: memory-mapped I/O, serialization and utilities",
    "excalibur-test" to "Shared test fixtures and harnesses",
    "excalibur-store" to "Storage engine: segments, write-ahead log and catalog",
    "excalibur-filter" to "Probabilistic membership structures",
    "excalibur-vector" to "Vector index: HNSW graph and product quantization",
    "excalibur-graph" to "Memory-mapped CSR adjacency alongside the vector index",
    "excalibur-retrieval" to "Hybrid ranking: lexical, dense, fusion and full-precision rerank",
    "excalibur-tenancy" to "Per-namespace index isolation, lifecycle and eviction",
    "excalibur-planner" to "Deterministic query classification and coreference",
    "excalibur-shard" to "Index orchestration and background maintenance",
    "excalibur-query" to "Query pipeline: planning, execution and result aggregation",
    "excalibur-llm" to "OpenAI-compatible client for embeddings and relevancy scoring",
    "excalibur-ocr" to "In-process PDF OCR: a pure-Java port of Indra OCR",
    "excalibur-ingest" to "Ingestion pipeline: chunking, indexing and erasure",
    "excalibur-api" to "HTTP API surface, server bootstrap and the in-process embedded node"
)
extra["publishedModules"] = publishedModules.keys.toList()

/** The local repository a Central release is staged in; gradle/maven-central.gradle.kts reads it. */
val CENTRAL_STAGING_REPOSITORY = "centralStaging"
extra["centralStagingRepository"] = CENTRAL_STAGING_REPOSITORY

/**
 * The oldest Java the build's classes run on, and the one they are compiled against.
 *
 * 22 is the first release in which the Foreign Function & Memory API (java.lang.foreign) is
 * final, and the storage engine is built on it: below 22 it is a preview API, whose class
 * files load only on the exact release that compiled them. Nothing else this build uses needs
 * a newer release, so 22 is the floor and every later release is supported. The incubating
 * Vector API sets no floor of its own: it is resolved at run time on whatever release runs the
 * node, and used only when it is present (see VectorApiSupport).
 */
val JAVA_RELEASE = 22

/**
 * The Java the tests run on: JAVA_RELEASE unless -PtestJavaVersion names another, which is how
 * CI holds the build to the releases it claims to support rather than only the oldest of them.
 */
val testJavaVersion = providers.gradleProperty("testJavaVersion").map(String::toInt)
    .getOrElse(JAVA_RELEASE)

/**
 * JaCoCo's agent instruments the classes every test loads, so it must read the class file
 * version they are compiled to and run on every Java the tests run on, the newest included.
 */
val JACOCO_VERSION = "0.8.16"

// JaCoCo configuration for coverage reporting
jacoco {
    toolVersion = JACOCO_VERSION
}

// Common configuration for all submodules
subprojects {
    apply(plugin = "java-library")
    apply(plugin = "jacoco")

    // Per project: the root's jacoco block configures the root alone, and every module's test
    // agent and reports would otherwise run on the plugin's own default version.
    extensions.configure<JacocoPluginExtension> {
        toolVersion = JACOCO_VERSION
    }

    // Declared once here rather than per module, so every module publishes under one coordinate
    // namespace and USAGE.md's dependency block resolves for whichever module it names.
    group = rootProject.group
    version = rootProject.version

    // Every jar names its module and version, which code reads back through its package's
    // Implementation-Version: a backup image records the build that wrote it, a node reports the
    // build it runs. A module that sets its own title keeps it, its block running after this one.
    tasks.withType<Jar>().configureEach {
        manifest {
            attributes(
                "Implementation-Title" to project.name,
                "Implementation-Version" to project.version.toString(),
            )
        }
    }

    // Compiled by the oldest supported JDK rather than a newer one cross-compiling with
    // --release: javac's --release image of an older platform leaves out incubator modules, and
    // excalibur-vector compiles against jdk.incubator.vector. A JDK the machine lacks is
    // downloaded (see settings.gradle.kts).
    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(JAVA_RELEASE))
        }
    }

    repositories {
        mavenCentral()
    }

    publishedModules[project.name]?.let { moduleDescription ->
        apply(plugin = "maven-publish")
        apply(plugin = "signing")
        val stagingTaskSuffix =
            "To${CENTRAL_STAGING_REPOSITORY.replaceFirstChar(Char::uppercase)}Repository"

        // Maven Central rejects a component that does not carry its sources and javadoc beside
        // the classes, so every published module builds both.
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
            withJavadocJar()
        }

        extensions.configure<PublishingExtension> {
            // A plain directory, not a remote: the Central Portal takes a release as one bundle
            // of every module's files, which gradle/maven-central.gradle.kts zips from here and
            // uploads. Writing it locally first means the bundle is inspectable before it leaves.
            repositories {
                maven {
                    name = CENTRAL_STAGING_REPOSITORY
                    url = uri(rootProject.layout.buildDirectory.dir("central-staging"))
                }
            }
            // Staging lands in an emptied directory, or a bundle could carry an earlier
            // attempt's files. By path: the root registers the task after this block runs.
            tasks.matching { it.name.endsWith(stagingTaskSuffix) }.configureEach {
                mustRunAfter(":cleanCentralStaging")
            }

            publications {
                create<MavenPublication>("mavenJava") {
                    from(components["java"])

                    // The shadow plugin adds its fat jar to the java component as a second
                    // runtime variant, and excalibur-api gives that jar an empty classifier so
                    // the launch commands and the Dockerfile can name excalibur.jar. Two
                    // artifacts of the same extension and classifier is not a publication Maven
                    // can express, so `publishToMavenLocal` - a documented command - failed on
                    // that module alone. Dropped rather than renamed: a library consumer wants
                    // the module's own classes and resolves the rest through its POM, and
                    // renaming the file would break the commands that name it.
                    afterEvaluate {
                        configurations.findByName("shadowRuntimeElements")?.let { shadow ->
                            (components["java"] as AdhocComponentWithVariants)
                                .withVariantsFromConfiguration(shadow) { skip() }
                        }
                    }

                    pom {
                        name.set(project.name)
                        description.set(moduleDescription)
                        url.set(PROJECT_URL)

                        licenses {
                            license {
                                // Matches the LICENSE file at the repository root. The two are
                                // the project's licence stated twice; they must not drift.
                                name.set("Apache License, Version 2.0")
                                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                                distribution.set("repo")
                            }
                        }

                        developers {
                            developer {
                                // No email: the field is optional, and there is no
                                // monitored address to publish in it.
                                id.set("aeslampanah")
                                name.set("Amir Eslampanah")
                            }
                        }

                        scm {
                            url.set(PROJECT_URL)
                            connection.set("scm:git:$PROJECT_URL.git")
                            developerConnection.set(
                                "scm:git:git@github.com:EonMux/ExcaliburDB.git")
                        }
                    }
                }
            }
        }

        // Central requires a detached signature on every file, and nothing else this build
        // publishes needs one. So signing happens only when the build is staging for Central,
        // and is required there: publishToMavenLocal neither needs a key, as on CI, nor asks a
        // machine that has one for its passphrase.
        //
        // The key is either an armored secret key handed in through the environment, which is
        // how a CI runner gets one, or the local gpg agent's key named by signing.gnupg.keyName
        // in ~/.gradle/gradle.properties, so a passphrase never has to sit in a file.
        val stagingForCentral = provider {
            gradle.taskGraph.allTasks.any { task -> task.name.endsWith(stagingTaskSuffix) }
        }
        extensions.configure<SigningExtension> {
            val inMemoryKey = providers.environmentVariable("SIGNING_KEY").orNull
            if (inMemoryKey != null) {
                useInMemoryPgpKeys(
                    inMemoryKey, providers.environmentVariable("SIGNING_PASSWORD").orNull)
            } else if (providers.gradleProperty("signing.gnupg.keyName").isPresent) {
                useGpgCmd()
            }
            sign(the<PublishingExtension>().publications["mavenJava"])
        }
        tasks.withType<Sign>().configureEach {
            onlyIf("the build is staging a release for Maven Central") { stagingForCentral.get() }
        }
    }

    dependencies {
        // SLF4J API for logging
        implementation("org.slf4j:slf4j-api:2.0.16")

        // Logback for structured logging (production)
        // Note: slf4j-simple is removed to avoid binding conflict with logback-classic
        runtimeOnly("ch.qos.logback:logback-classic:1.5.12")

        // Logstash encoder for JSON structured logging
        runtimeOnly("net.logstash.logback:logstash-logback-encoder:8.0")

        // Test dependencies
        testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
        testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.11.3")
        testImplementation("org.assertj:assertj-core:3.26.3")

        // Initializes java.lang.foreign on one thread before the first test runs. Two threads
        // reaching it first at the same instant deadlock the JVM on class-initialization
        // monitors, which no timeout can break because such a thread cannot be interrupted -
        // the build hangs with no failing test to point at. This is not about parallel test
        // execution: components across storage, query, retrieval, graph and shard hand work to
        // virtual threads, so one sequential test is already enough to race. Every module gets
        // it; the module itself cannot depend on its own output.
        if (project.name != "excalibur-test-bootstrap") {
            testRuntimeOnly(project(":excalibur-test-bootstrap"))
        }

        // One JUnit for every module, launcher included. Gradle supplies a launcher of its own
        // when none is declared, and that one is older than the engine Mockito's BOM selects:
        // discovery then fails in every module before a single test runs.
        testImplementation(platform("org.junit:junit-bom:5.13.4"))
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")

        // Declared once, so every module's tests run against the same Mockito and a mock behaves
        // the same whichever module's tests you are reading.
        testImplementation("org.mockito:mockito-core:5.25.0")
        testImplementation("org.mockito:mockito-junit-jupiter:5.25.0")
    }

    // Configure Java compilation for performance
    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.release.set(JAVA_RELEASE)
        // Fork compilation for better parallelism
        options.isFork = true
        options.forkOptions.memoryMaximumSize = "2g"
    }

    tasks.withType<Javadoc> {
        val options = options as StandardJavadocDocletOptions
        options.encoding = "UTF-8"
        // A missing @param on a private helper is not worth failing a build over.
        options.addStringOption("Xdoclint:none", "-quiet")
    }

    // Configure test execution for speed and reliability
    tasks.withType<Test> {
        useJUnitPlatform {
            // Exclude slow/benchmark tests from regular builds
            excludeTags("slow", "benchmark")
        }

        if (testJavaVersion != JAVA_RELEASE) {
            javaLauncher.set(project.the<JavaToolchainService>().launcherFor {
                languageVersion.set(JavaLanguageVersion.of(testJavaVersion))
            })
        }

        // JVM arguments for test execution. Native access is granted because the storage engine
        // maps files and calls madvise through java.lang.foreign; without the flag every JVM
        // warns about it, and a later release is set to refuse it outright.
        jvmArgs(
            "--enable-native-access=ALL-UNNAMED",
            "-Xmx2g",
            "-XX:+UseG1GC"
        )

        // Test output configuration
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showCauses = true
            showStackTraces = true
        }

        // Ensure test output directories exist before tests run
        doFirst {
            mkdir(temporaryDir)
            val testResultsDir = layout.buildDirectory.dir("test-results/test").get().asFile
            mkdir(testResultsDir)
        }

        // Parallel test execution within module
        maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
        setForkEvery(100)
    }

    // The counterpart to that exclusion, in every module rather than in one.
    //
    // `test` excludes the `slow` and `benchmark` tags because those tests take minutes, which
    // leaves them running nowhere at all unless something asks for them by name. This is that
    // something, registered in every module because a Test task only ever runs its own project's
    // classes: the tagged tests outside excalibur-bench -- the Cuckoo filter's false positive
    // rate at a million items, HNSW recall against brute force -- are assertions about this
    // system's stated guarantees that would otherwise have no task to execute them.
    tasks.register<Test>("benchmarkTest") {
        group = "verification"
        description = "Runs the tag-excluded gate tests in this module (slow: takes minutes)"
        val testSourceSet = project.the<SourceSetContainer>()["test"]
        testClassesDirs = testSourceSet.output.classesDirs
        classpath = testSourceSet.runtimeClasspath
        useJUnitPlatform {
            // Exclusion beats inclusion, so the block above has to be cleared here or this task
            // would select nothing -- and a gate task that selects nothing passes.
            excludeTags = LinkedHashSet()
            includeTags("slow", "benchmark")
        }
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true
        }

        // No coverage agent. The root build applies jacoco to every subproject, and the plugin
        // attaches its agent to every Test task it finds -- including this one, whose entire
        // output is a measurement of how fast the code runs.
        //
        // It is not a uniform tax that a target could simply be set below. JaCoCo counts through
        // a boolean[] of probes per class, shared by every thread executing that class, so a hot
        // loop run on twenty-four threads turns into twenty-four cores writing the same few cache
        // lines. Measured on the point-lookup benchmark's own workload: 6.98 M ops/sec
        // single-threaded and 37.40 M on twenty-four threads without the agent, against 5.61 M
        // and 1.31 M with it. Under the agent the scaling gate reads 0.23x: it measures the
        // instrumentation contending with itself, and reports a concurrency defect in the storage
        // engine that the engine does not have.
        extensions.configure<JacocoTaskExtension> {
            isEnabled = false
        }

        // Benchmarks measure a moving system; never reuse a previous run's verdict.
        outputs.upToDateWhen { false }
    }

    // JaCoCo test report configuration
    tasks.test {
        finalizedBy(tasks.jacocoTestReport)
    }

    tasks.jacocoTestReport {
        dependsOn(tasks.test)

        // Same exclusions as the aggregate: JMH's generated harness classes are machine-written
        // and never unit-tested by design, so counting them measures code generation. The
        // hand-written @Benchmark bodies beside them are excluded for the same reason -- see
        // the aggregate task below for why, and for where their ordinary code lives instead.
        classDirectories.setFrom(
            fileTree(layout.buildDirectory.dir("classes/java/main")) {
                exclude(
                    "**/jmh_generated/**",
                    "**/generated/**",
                    "**/excalibur/bench/benchmark/**")
            })

        reports {
            xml.required.set(true)
            html.required.set(true)
            csv.required.set(false)
        }
    }

    // Per-module coverage floors, enforced as part of `check`.
    //
    // Empty, and meant to stay that way: every module is held to the project's 0.80 bar. An
    // entry here lowers that bar for one module, so each one is a debt with a name, and it is
    // deleted the moment the module clears 0.80 -- a floor left where coverage used to be lets
    // it fall back there unnoticed, which is the one thing a floor exists to prevent.
    //
    // Measured with generated code excluded; see the exclusions above for which, and why.
    val coverageFloors = mapOf<String, String>()

    tasks.jacocoTestCoverageVerification {
        dependsOn(tasks.test)
        // classDirectories below reads compileJava's output. `dependsOn(test)` normally implies
        // that, but `./gradlew build -x test` severs the implication and Gradle then refuses the
        // whole build for an undeclared task dependency. That command is documented in the README
        // and in USAGE.md, so the dependency is declared outright rather than left to be inferred
        // from a task that may not run.
        dependsOn(tasks.named("classes"))

        // Skipping the tests skips the evidence. Verifying with no execution data reports 0% for
        // every module and fails the build for a reason that has nothing to do with the code, so
        // `-x test` degrades to "not verified" rather than to "failed".
        onlyIf {
            layout.buildDirectory.file("jacoco/test.exec").get().asFile.exists()
        }

        classDirectories.setFrom(
            fileTree(layout.buildDirectory.dir("classes/java/main")) {
                exclude(
                    "**/jmh_generated/**",
                    "**/generated/**",
                    "**/excalibur/bench/benchmark/**")
            })

        violationRules {
            rule {
                limit {
                    minimum = (coverageFloors[project.name] ?: "0.80").toBigDecimal()
                }
            }
        }
    }

    // Wired into the standard lifecycle, so `./gradlew build` actually enforces it.
    tasks.named("check") {
        dependsOn(tasks.jacocoTestCoverageVerification)
    }
}

// Aggregate coverage report task
tasks.register<JacocoReport>("jacocoAggregateReport") {
    group = "verification"
    description = "Generates aggregate code coverage report for all subprojects"

    // Every module, derived from the build rather than listed. A list goes stale the moment a
    // module is added, and a coverage report that silently omits part of the codebase is worse
    // than none: it reports a number people trust.
    val covered = subprojects

    dependsOn(covered.map { it.tasks.named("test") })
    // Same reason as the verification task: classDirectories reads each module's compiled
    // output, and the test dependency alone does not survive `-x test`.
    dependsOn(covered.map { it.tasks.named("classes") })

    // Resolved lazily. A File.exists() check made while configuring runs before any test has,
    // so on a clean build it would skip every path and the report would come out empty -- and
    // empty renders as a valid report, not as an error.
    executionData.from(covered.map { project ->
        project.layout.buildDirectory.file("jacoco/test.exec")
    })
    sourceDirectories.from(covered.map { project ->
        project.layout.projectDirectory.dir("src/main/java")
    })
    // JMH writes a generated harness class per benchmark method. It is machine-written, it is
    // never unit-tested by design, and in this repo it is 58% of all bytecode -- including it
    // drags the aggregate from the high seventies to 35% and makes the number describe code
    // generation rather than the project.
    //
    // excalibur/bench/benchmark holds the hand-written half of the same harness: @Benchmark
    // bodies, @Setup fixtures and @State classes. They are established by being run -- a trial
    // builds hundred-thousand-vector indexes and multi-gigabyte mapped files over minutes --
    // and a unit test of one would either not run it or not be a unit test. The ordinary code
    // the harness needs (the scalar distance kernels, brute-force ground truth and recall,
    // false-positive accumulation, latency percentiles) lives in
    // com.eonmux.excalibur.bench.kernel, which is counted here and tested directly. Only the
    // measurement loop is excluded, and only where it cannot be separated from the thing being
    // measured.
    classDirectories.from(covered.map { project ->
        project.fileTree(project.layout.buildDirectory.dir("classes/java/main")) {
            exclude(
                "**/jmh_generated/**",
                "**/generated/**",
                "**/excalibur/bench/benchmark/**")
        }
    })

    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
        html.outputLocation.set(
            rootProject.layout.buildDirectory.dir("reports/jacoco/aggregate/html"))
        xml.outputLocation.set(
            rootProject.layout.buildDirectory.file("reports/jacoco/aggregate/coverage.xml"))
    }
}

// Task to generate the custom HTML summary report
tasks.register<JavaExec>("generateCoverageSummary") {
    group = "verification"
    description = "Generates a consolidated HTML coverage summary report"

    dependsOn("jacocoAggregateReport")

    classpath = project(":excalibur-coverage").the<SourceSetContainer>()["main"].runtimeClasspath

    mainClass.set("com.eonmux.excalibur.coverage.CoverageReportGenerator")

    // The module list comes from the build, for the same reason the aggregate report's does: a
    // list compiled into the generator goes stale as modules are added, and `./gradlew coverage`
    // would then run every module's tests and print a summary describing only some of them.
    args(
        listOf(
            rootProject.projectDir.absolutePath,
            rootProject.layout.buildDirectory.file("reports/jacoco/COVERAGE_SUMMARY.html")
                .get().asFile.absolutePath
        ) + subprojects.map { it.name }.sorted()
    )
}

// Every module's tag-excluded gates, in one command.
//
// Derived from the build rather than listed, for the reason the coverage task below is: a list
// goes stale the moment a module is added, and a gate run that silently skips a module reports
// a pass over assertions it never executed.
tasks.register("benchmarkTest") {
    group = "verification"
    description = "Runs every module's slow and benchmark gate tests (takes minutes)"
    subprojects.map { it.name }.sorted().forEach { projectName ->
        dependsOn(":${projectName}:benchmarkTest")
    }
}

// Per-module reports plus the aggregate. The floors are enforced by `check` as well, so this
// task is for reading the numbers rather than for gating on them.
//
// Every module, derived from the build rather than listed, so the task people actually invoke
// cannot print "Coverage Report Generation Complete" over a run that measured part of the
// codebase -- the reason the aggregate report above derives its modules too.
tasks.register("coverage") {
    group = "verification"
    description = "Runs tests, generates coverage reports, and enforces each module's coverage floor"

    val targetProjects = subprojects.map { it.name }.sorted()

    targetProjects.forEach { projectName ->
        dependsOn(":${projectName}:test")
        dependsOn(":${projectName}:jacocoTestReport")
        // Enforce this module's floor -- 0.80 unless the coverageFloors map holds it lower.
        dependsOn(":${projectName}:jacocoTestCoverageVerification")
    }

    dependsOn("jacocoAggregateReport")
    dependsOn("generateCoverageSummary")

    doLast {
        println("\n" + "=".repeat(60))
        println("  Coverage Report Generation Complete!")
        println("=".repeat(60))
        println("\nReport locations:")
        println("  Summary:    ${rootProject.layout.buildDirectory.get()}/reports/jacoco/COVERAGE_SUMMARY.html")
        println("  Aggregate:  ${rootProject.layout.buildDirectory.get()}/reports/jacoco/aggregate/html/index.html")
        println("  XML:        ${rootProject.layout.buildDirectory.get()}/reports/jacoco/aggregate/coverage.xml")
        println("")

        targetProjects.forEach { projectName ->
            println("  $projectName:")
            println("    HTML: ${projectName}/build/reports/jacoco/test/html/index.html")
            println("    XML:  ${projectName}/build/reports/jacoco/test/jacocoTestReport.xml")
        }
    }
}

// Task to analyze coverage gaps and identify missing test areas.
//
// Across every module, for the same reason as `coverage` above: a gap report that only reads four
// modules' XML names the gaps in those four and stays silent about the rest, which reads as "the
// rest have none".
tasks.register<JavaExec>("coverageGaps") {
    group = "verification"
    description = "Analyzes coverage reports to identify missing test coverage areas"

    // Ensure tests have run and coverage reports exist
    subprojects.forEach { project ->
        dependsOn(":${project.name}:jacocoTestReport")
    }

    classpath = project(":excalibur-coverage").the<SourceSetContainer>()["main"].runtimeClasspath

    mainClass.set("com.eonmux.excalibur.coverage.CoverageGapAnalyzer")

    // Named rather than discovered, so a module whose tests have not run is reported as a gap
    // instead of quietly missing from the analysis.
    args(listOf(rootProject.projectDir.absolutePath) + subprojects.map { it.name }.sorted())

    doFirst {
        println("\n" + "=".repeat(70))
        println("  Analyzing Coverage Gaps...")
        println("=".repeat(70) + "\n")
    }
}

// Releasing to Maven Central: bundle the staged modules and upload them to the Central Portal.
apply(from = "gradle/maven-central.gradle.kts")

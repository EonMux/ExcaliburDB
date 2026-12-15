// excalibur-api (Phase 9) - API Surface
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

plugins {
    `java-library`
    application
    id("com.gradleup.shadow") version "9.6.1"
}

// Application plugin configuration. applicationDefaultJvmArgs is what puts these flags into
// bin/excalibur-api, bin/excalibur-api.bat and the shadow start scripts.
application {
    mainClass.set("com.eonmux.excalibur.api.ExcaliburApplication")
    // Native access lets the storage engine map files and call madvise through
    // java.lang.foreign without a warning on every start. The rest are the flags that decide
    // whether the first failure in production is diagnosable: a memory-mapped engine that runs
    // out of heap leaves no artefact unless it is asked for one, and a JVM that survives an
    // OutOfMemoryError in a worker thread keeps answering /health while doing no work.
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        // Without it the SIMD distance kernels fall back to scalar arithmetic silently: a node
        // that works and is several times slower at every search. The container passes it, so
        // omitting it here would make the start scripts a different node from the image.
        "--add-modules=jdk.incubator.vector",
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=.",
        "-XX:+ExitOnOutOfMemoryError"
    )
}

dependencies {
    // The graph-RAG path: planning, traversal, ranking, serialisation and abstention.
    implementation(project(":excalibur-retrieval"))
    implementation(project(":excalibur-tenancy"))
    implementation(project(":excalibur-graph"))
    implementation(project(":excalibur-planner"))

    // SLF4J API for logging
    implementation("org.slf4j:slf4j-api:2.0.16")

    // The storage engine logs through java.util.logging. Without this bridge those records go
    // to the JDK's own handler instead of the configured appender: they miss the JSON format
    // every other line has, and anything below INFO is dropped before the log level is even
    // consulted. Installed by ExcaliburApplication.
    implementation("org.slf4j:jul-to-slf4j:2.0.16")

    // Logback for structured logging. Compiled against only for the classes logback.xml names -
    // the level's property definer and the listener that registers the Logging MBean - and kept
    // off the API's compile classpath, so an embedding application keeps its own logging choice.
    runtimeOnly("ch.qos.logback:logback-classic:1.5.12")
    compileOnly("ch.qos.logback:logback-classic:1.5.12")

    // Logstash encoder for JSON structured logging
    runtimeOnly("net.logstash.logback:logstash-logback-encoder:8.0")

    // Test dependencies
    // A real JSON parser for tests only. Asserting on substrings of a hand-built response cannot
    // tell valid JSON from invalid -- it is how an unquoted string value passed review here.
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.18.1")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testImplementation("org.assertj:assertj-core:3.26.3")
    // The audit trail is a contract about what reaches the log - its logger name, and the
    // fields the shipped JSON encoder writes - so its tests read the events logback produced
    // and encode them the way logback.xml does.
    testImplementation("ch.qos.logback:logback-classic:1.5.12")
    testImplementation("net.logstash.logback:logstash-logback-encoder:8.0")
    // Builds a scanned PDF for the test that reads one through the node's Indra OCR decoder.
    testImplementation("org.apache.pdfbox:pdfbox:3.0.8")

    // Phase 1 (core primitives) - for memory segment abstraction
    implementation(project(":excalibur-core"))

    // Phase 2, 3, 4, 5, 6, 7, 8 dependencies
    implementation(project(":excalibur-store"))
    implementation(project(":excalibur-filter"))
    implementation(project(":excalibur-shard"))
    implementation(project(":excalibur-query"))
    implementation(project(":excalibur-llm"))
    implementation(project(":excalibur-ingest"))
    implementation(project(":excalibur-metrics"))
    implementation(project(":excalibur-config"))
    implementation(project(":excalibur-vector"))
}

tasks.jar {
    archiveBaseName.set("excalibur-api")
    archiveVersion.set(version.toString())
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
    // The node runs with the Vector API resolved - applicationDefaultJvmArgs above, and the
    // container's entrypoint - so its tests do too. Without the module VectorApiSupport falls
    // back to scalar arithmetic without a word, and every search these tests drive through the
    // real engine would exercise a distance kernel production never calls. The sources here do
    // not import the incubator package themselves, so compilation needs no matching flag.
    jvmArgs("--add-modules=jdk.incubator.vector")
    // ConfigKeyInventoryTest holds the README's settings table and the shipped properties
    // template against the keys and defaults the node actually reads. Gradle cannot see a file a
    // test opens for itself, so without these the task stays up to date when one of them changes
    // - and the check is skipped in exactly the case it exists for.
    inputs.file(rootProject.file("README.md"))
        .withPropertyName("readme")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("excalibur.properties.example"))
        .withPropertyName("propertiesTemplate")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // HealthcheckScriptTest runs the container's health check against a live listener, for the
    // same reason: an edit to the script must re-run the test that holds it to the node.
    inputs.file(rootProject.file("docker/excalibur-healthcheck"))
        .withPropertyName("healthcheckScript")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// Shadow JAR configuration for fat JAR packaging
tasks.shadowJar {
    archiveBaseName.set("excalibur")
    archiveVersion.set("")
    archiveClassifier.set("")

    // Service files are merged: several jars register providers under one name - Lucene's codecs
    // and analysis factories, the ImageIO readers PDFBox finds scanned pages' images through - and
    // a provider whose line is lost is a codec or an image format the node silently lacks.
    mergeServiceFiles()

    // Every bundled library's licence and notice files travel with it. Several jars name them
    // alike, and a fat jar keeps only the first of a name unless told otherwise, which would drop
    // attributions their licences require.
    val appendedNotices =
        listOf("META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/NOTICE", "META-INF/NOTICE.txt")
    appendedNotices.forEach { append(it) }

    // Shadow drops every copy of a path after the first before any transformer sees it, so the
    // merging and appending above would each receive one jar's file and keep exactly that. The
    // paths they combine are the ones whose duplicates must reach them.
    filesMatching(listOf("META-INF/services/**") + appendedNotices) {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }

    // Exclude unnecessary files
    exclude("META-INF/*.SF")
    exclude("META-INF/*.DSA")
    exclude("META-INF/*.RSA")

    manifest {
        attributes["Main-Class"] = "com.eonmux.excalibur.api.ExcaliburApplication"
        attributes["Enable-Native-Access"] = "ALL-UNNAMED"
        // Stamped so a running node can say which build it is. "Which version is on this host"
        // is the first question of an incident and of a rollback, and a jar that cannot answer
        // it makes both guesswork.
        attributes["Implementation-Title"] = "ExcaliburDB"
        attributes["Implementation-Version"] = project.version.toString()
    }
    // The JDK that compiled the classes, which is the toolchain's and not the one running
    // Gradle. Read when the jar is written, so configuring the build never resolves a toolchain.
    doFirst {
        manifest.attributes["Build-Jdk"] =
            tasks.compileJava.get().javaCompiler.get().metadata.javaRuntimeVersion
    }

    // The manifest grants native access, but there is no manifest attribute that adds a module,
    // so the incubating Vector API has to be named on the command line - or the start scripts,
    // which carry it, are used instead. State that where whoever ships the jar will read it.
    doLast {
        logger.lifecycle(
            "Built {}. Launch it with: java --add-modules=jdk.incubator.vector -jar {}",
            archiveFileName.get(), archiveFileName.get()
        )
    }
}

// Holds the fat jar to the merge above: every provider any bundled jar registers under
// META-INF/services must be registered in the fat jar too. Nothing else notices a lost line -
// the node starts, and only a scanned page's JPEG, or a codec, is quietly unreadable.
val verifyShadowServices = tasks.register("verifyShadowServices") {
    group = "verification"
    description = "Checks that the fat jar registers every service provider its libraries do"
    val fatJar = tasks.shadowJar.flatMap { it.archiveFile }
    val bundled = configurations.runtimeClasspath.get()
    inputs.file(fatJar)
    inputs.files(bundled)
    doLast {
        fun providers(zip: ZipFile, entry: ZipEntry): Set<String> =
            zip.getInputStream(entry).bufferedReader().readLines()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        fun services(jar: File): Map<String, Set<String>> =
            ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .filter { it.name.startsWith("META-INF/services/") && !it.isDirectory }
                    .associate { it.name to providers(zip, it) }
            }
        val expected = mutableMapOf<String, MutableSet<String>>()
        bundled.filter { it.name.endsWith(".jar") }.forEach { jar ->
            services(jar).forEach { (name, found) ->
                expected.getOrPut(name) { mutableSetOf() } += found
            }
        }
        val actual = services(fatJar.get().asFile)
        val missing = expected.mapValues { (name, wanted) -> wanted - actual[name].orEmpty() }
            .filterValues { it.isNotEmpty() }
        if (missing.isNotEmpty()) {
            throw GradleException("The fat jar lost service providers its libraries register: "
                + missing.entries.joinToString("; ") { "${it.key}: ${it.value.sorted()}" })
        }
    }
}

tasks.named("check") {
    dependsOn(verifyShadowServices)
}

// Make the build task depend on shadowJar
tasks.build {
    dependsOn(tasks.shadowJar)
}

// Run configuration for development
tasks.withType<JavaExec> {
    jvmArgs(
        "--enable-native-access=ALL-UNNAMED",
        "--add-modules=jdk.incubator.vector"
    )
}

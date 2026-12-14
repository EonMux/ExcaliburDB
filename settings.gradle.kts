// Root settings file
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

// Downloads the JDK a toolchain asks for when the machine does not have it, so building needs
// only a JDK able to run Gradle; the one the code is compiled and tested with is fetched.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "excaliburdb"

include(
    "excalibur-config",
    "excalibur-metrics",
    "excalibur-core",
    "excalibur-test",
    "excalibur-test-bootstrap",
    "excalibur-store",
    "excalibur-filter",
    "excalibur-vector",
    "excalibur-graph",
    "excalibur-retrieval",
    "excalibur-tenancy",
    "excalibur-planner",
    "excalibur-shard",
    "excalibur-query",
    "excalibur-llm",
    "excalibur-ocr",
    "excalibur-ingest",
    "excalibur-api",
    "excalibur-backup",
    "excalibur-fsck",
    "excalibur-bench",
    "excalibur-integration",
    "excalibur-coverage"
)

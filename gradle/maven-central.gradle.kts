// Releasing to Maven Central through the Central Publisher Portal (central.sonatype.com).
//
// The Portal takes a release as one zip of Maven-layout files - every module's jar, sources,
// javadoc, POM and Gradle module file, each with its checksums and detached signature - and
// validates it as a whole. So the release runs in three steps, each a task:
//
//   stageForMavenCentral    publishes every library module into build/central-staging, signed
//   bundleForMavenCentral   zips that directory into the bundle the Portal expects
//   publishToMavenCentral   uploads the bundle, then reports the Portal's verdict on it
//
// Credentials are a Portal user token (Account -> Generate User Token), never the login
// password, read from ~/.gradle/gradle.properties as mavenCentralUsername and
// mavenCentralPassword, or from the MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD
// environment variables. The signing key is configured in the root build.
//
// The upload is USER_MANAGED by default: the Portal validates the bundle and holds it, and the
// release happens only when someone presses Publish there. -PmavenCentralPublishingType=AUTOMATIC
// releases as soon as validation passes. Either way, a version on Central is permanent: it can
// never be replaced or deleted.

import groovy.json.JsonSlurper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Duration
import java.util.Base64
import java.util.UUID

val portalApi = "https://central.sonatype.com/api/v1/publisher"

@Suppress("UNCHECKED_CAST")
val releasedModules = rootProject.extra["publishedModules"] as List<String>
val stagingRepository = rootProject.extra["centralStagingRepository"] as String
val stagingDir = layout.buildDirectory.dir("central-staging")
val bundleDir = layout.buildDirectory.dir("distributions")
val bundleName = "excaliburdb-$version-central-bundle.zip"

val stagingTaskName =
    "publishAllPublicationsTo${stagingRepository.replaceFirstChar(Char::uppercase)}Repository"

val cleanCentralStaging = tasks.register<Delete>("cleanCentralStaging") {
    group = "publishing"
    description = "Empties the Maven Central staging directory"
    delete(stagingDir)
}

val stageForMavenCentral = tasks.register("stageForMavenCentral") {
    group = "publishing"
    description = "Publishes every library module, signed, into build/central-staging"
    dependsOn(cleanCentralStaging)
    // By path, not by lookup: with configure-on-demand a subproject may not be configured yet
    // when this runs, and a lookup would find no task and stage nothing without a word.
    releasedModules.forEach { module -> dependsOn(":$module:$stagingTaskName") }
}

val bundleForMavenCentral = tasks.register<Zip>("bundleForMavenCentral") {
    group = "publishing"
    description = "Zips the staged modules into the bundle the Central Portal accepts"
    dependsOn(stageForMavenCentral)
    from(stagingDir)
    // Repository metadata is the Portal's to write. A bundle that carries its own is rejected.
    exclude("**/maven-metadata.xml*")
    destinationDirectory.set(bundleDir)
    archiveFileName.set(bundleName)
}

tasks.register("publishToMavenCentral") {
    group = "publishing"
    description = "Uploads the signed bundle to the Central Portal and reports its validation"
    dependsOn(bundleForMavenCentral)

    val releaseVersion = version.toString()
    val username = providers.gradleProperty("mavenCentralUsername")
        .orElse(providers.environmentVariable("MAVEN_CENTRAL_USERNAME"))
    val password = providers.gradleProperty("mavenCentralPassword")
        .orElse(providers.environmentVariable("MAVEN_CENTRAL_PASSWORD"))
    val publishingType = providers.gradleProperty("mavenCentralPublishingType").orElse("USER_MANAGED")

    // Checked once the build knows it will publish, before anything is staged or signed: a
    // mistaken run fails at once instead of after asking for the signing key's passphrase.
    gradle.taskGraph.whenReady {
        if (!hasTask(this@register)) {
            return@whenReady
        }
        // The Portal's release endpoint takes releases only, and a -SNAPSHOT that got there
        // would be a permanent version named as if it were not one.
        check(!releaseVersion.endsWith("-SNAPSHOT")) {
            "Version $releaseVersion is a snapshot. Set the release version in build.gradle.kts " +
                "before publishing to Maven Central."
        }
        check(publishingType.get() in setOf("USER_MANAGED", "AUTOMATIC")) {
            "mavenCentralPublishingType must be USER_MANAGED or AUTOMATIC, not ${publishingType.get()}"
        }
        check(username.isPresent && password.isPresent) {
            "No Central Portal token. Set mavenCentralUsername and mavenCentralPassword in " +
                "~/.gradle/gradle.properties to a user token from central.sonatype.com."
        }
    }

    doLast {
        val token = Base64.getEncoder().encodeToString(
            "${username.get()}:${password.get()}".toByteArray(StandardCharsets.UTF_8))
        val bundle = bundleDir.get().file(bundleName).asFile.toPath()
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()

        val boundary = "----excalibur-${UUID.randomUUID()}"
        val head = ("--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"bundle\"; filename=\"${bundle.fileName}\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8)
        val deploymentName = URLEncoder.encode("excaliburdb $releaseVersion", StandardCharsets.UTF_8)

        val upload = HttpRequest.newBuilder(
                URI.create("$portalApi/upload?name=$deploymentName&publishingType=${publishingType.get()}"))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .timeout(Duration.ofMinutes(10))
            .POST(HttpRequest.BodyPublishers.ofByteArrays(
                listOf(head, Files.readAllBytes(bundle), tail)))
            .build()
        val uploaded = client.send(upload, HttpResponse.BodyHandlers.ofString())
        if (uploaded.statusCode() !in 200..299) {
            throw GradleException(
                "The Central Portal refused the upload (HTTP ${uploaded.statusCode()}): ${uploaded.body()}")
        }
        val deploymentId = uploaded.body().trim()
        logger.lifecycle("Uploaded {} as deployment {}", bundle.fileName, deploymentId)

        // Validation takes from seconds to a few minutes. Wait for its verdict, so a rejected
        // bundle fails this build with the Portal's reasons instead of passing it silently. A
        // deployment someone publishes from the Portal while this waits has settled too.
        val settled = if (publishingType.get() == "AUTOMATIC") {
            setOf("PUBLISHING", "PUBLISHED", "FAILED")
        } else {
            setOf("VALIDATED", "PUBLISHING", "PUBLISHED", "FAILED")
        }
        val deadline = System.nanoTime() + Duration.ofMinutes(15).toNanos()
        var state = "PENDING"
        var status: Map<*, *> = emptyMap<String, Any>()
        while (state !in settled && System.nanoTime() < deadline) {
            Thread.sleep(10_000)
            val poll = HttpRequest.newBuilder(URI.create("$portalApi/status?id=$deploymentId"))
                .header("Authorization", "Bearer $token")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()
            val polled = client.send(poll, HttpResponse.BodyHandlers.ofString())
            if (polled.statusCode() !in 200..299) {
                throw GradleException(
                    "Status check for deployment $deploymentId failed (HTTP ${polled.statusCode()}): " +
                        polled.body())
            }
            status = JsonSlurper().parseText(polled.body()) as Map<*, *>
            state = status["deploymentState"].toString()
            logger.lifecycle("Deployment {}: {}", deploymentId, state)
        }

        val review = "https://central.sonatype.com/publishing/deployments"
        when (state) {
            "FAILED" -> throw GradleException(
                "The Central Portal rejected deployment $deploymentId:\n${status["errors"]}\n" +
                    "Details: $review")
            "VALIDATED" -> logger.lifecycle(
                "Validated. Review the files and press Publish at {} to release {}.",
                review, releaseVersion)
            "PUBLISHING", "PUBLISHED" -> logger.lifecycle(
                "Released {}. It reaches repo1.maven.org within about 30 minutes; search can " +
                    "take a few hours.", releaseVersion)
            else -> throw GradleException(
                "Deployment $deploymentId is still $state after 15 minutes. Follow it at $review")
        }
    }
}

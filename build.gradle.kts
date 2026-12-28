import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.BuildSearchableOptionsTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.net.URL

// Get the plugin properties from the gradle.properties file
group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

val platformType = providers.gradleProperty("platformType")
val platformVersion = providers.gradleProperty("platformVersion")
val verifyPlatformVersions = providers.gradleProperty("verifyPlatformVersions")
    .orElse(platformVersion)
    .map { raw ->
        raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }
val useInstallerForPlatform = platformType.get() != "RD"

plugins {
    id("java") // Java support
    alias(libs.plugins.kotlin) // Kotlin support
    alias(libs.plugins.protobuf) // Protobuf support
    alias(libs.plugins.intelliJPlatform) // IntelliJ Platform Gradle Plugin
    alias(libs.plugins.changelog) // Gradle Changelog Plugin
    alias(libs.plugins.qodana) // Gradle Qodana Plugin
    alias(libs.plugins.kover) // Gradle Kover Plugin
    alias(libs.plugins.kotlinSerialization) // Kotlin Serialization Plugin
    alias(libs.plugins.testLogger) // Gradle Test Logger Plugin
}

/**
 * Downloads the OpenTelemetry proto files for the specified version and adds them to the protobuf source set for the project.
 * This means our proto files stay in sync with the version of OpenTelemetry we depend on, and we don't have to manually manage the proto files in our repository.
 */
abstract class DownloadOtlpProtoTask : DefaultTask() {
    @get:Input
    abstract val schemaVersion: Property<String>

    @get:Input
    abstract val protoFiles: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun download() {
        val targetRoot = outputDir.get().asFile
        val baseUrl = "https://raw.githubusercontent.com/open-telemetry/opentelemetry-proto/v${schemaVersion.get()}"

        targetRoot.deleteRecursively()
        targetRoot.mkdirs()

        protoFiles.get().forEach { relativePath ->
            val targetFile = targetRoot.resolve(relativePath)
            targetFile.parentFile.mkdirs()
            downloadWithRetry(URI("$baseUrl/$relativePath").toURL(), targetFile)
        }
    }

    /** GitHub occasionally answers with a transient 5xx/429, which should not fail the whole build. */
    private fun downloadWithRetry(url: URL, targetFile: File) {
        val maxAttempts = 5
        for (attempt in 1..maxAttempts) {
            try {
                val connection = url.openConnection()
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.getInputStream().use { input ->
                    targetFile.outputStream().use { output -> input.copyTo(output) }
                }
                return
            } catch (ex: FileNotFoundException) {
                throw ex // 404: the file or version does not exist, so retrying cannot help
            } catch (ex: IOException) {
                if (attempt == maxAttempts) throw ex
                val delaySeconds = 1L shl attempt // 2, 4, 8, 16
                logger.warn("Download failed (attempt $attempt of $maxAttempts), retrying in ${delaySeconds}s: ${ex.message}")
                Thread.sleep(delaySeconds * 1000)
            }
        }
    }
}

/**
 * Looks up the latest opentelemetry-proto release on GitHub and writes it to the `opentelemetryProto` entry in the version catalog.
 * Dependabot cannot track that entry because it is only used to build a download URL, so run this manually: `./gradlew updateOtlpProtoVersion`.
 */
@UntrackedTask(because = "Rewrites a source file from a remote lookup")
abstract class UpdateOtlpProtoVersionTask : DefaultTask() {
    @get:Internal
    abstract val versionCatalog: RegularFileProperty

    @TaskAction
    fun update() {
        val connection = URI("https://api.github.com/repos/open-telemetry/opentelemetry-proto/releases/latest").toURL().openConnection()
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        val response = connection.getInputStream().use { it.readBytes().decodeToString() }
        val latest = Regex("\"tag_name\"\\s*:\\s*\"v?([^\"]+)\"").find(response)?.groupValues?.get(1)
            ?: throw GradleException("Could not find tag_name in the GitHub latest release response")

        val catalogFile = versionCatalog.get().asFile
        val entry = Regex("""(?m)^(opentelemetryProto\s*=\s*")([^"]*)(")""")
        val catalog = catalogFile.readText()
        val current = entry.find(catalog)?.groupValues?.get(2)
            ?: throw GradleException("No opentelemetryProto entry found in ${catalogFile.name}")

        if (current == latest) {
            logger.lifecycle("opentelemetryProto is already the latest version ($current)")
            return
        }

        catalogFile.writeText(entry.replace(catalog) { "${it.groupValues[1]}$latest${it.groupValues[3]}" })
        logger.lifecycle("Updated opentelemetryProto from $current to $latest")
    }
}

val downloadedOtlpProtoDir = layout.buildDirectory.dir("downloaded-protos/main")

val downloadOtlpProto = tasks.register<DownloadOtlpProtoTask>("downloadOtlpProto") {
    schemaVersion = libs.versions.opentelemetryProto.get().substringBefore('-')
    protoFiles = listOf(
        "opentelemetry/proto/common/v1/common.proto",
        "opentelemetry/proto/resource/v1/resource.proto",
        "opentelemetry/proto/trace/v1/trace.proto",
        "opentelemetry/proto/logs/v1/logs.proto",
        "opentelemetry/proto/metrics/v1/metrics.proto",
        "opentelemetry/proto/collector/trace/v1/trace_service.proto",
        "opentelemetry/proto/collector/logs/v1/logs_service.proto",
        "opentelemetry/proto/collector/metrics/v1/metrics_service.proto",
    )
    outputDir = downloadedOtlpProtoDir
}

tasks.register<UpdateOtlpProtoVersionTask>("updateOtlpProtoVersion") {
    group = "build setup"
    description = "Updates the opentelemetryProto version in the version catalog to the latest opentelemetry-proto release."
    versionCatalog = layout.projectDirectory.file("gradle/libs.versions.toml")
}

// Add the downloaded proto files to the main source set for protobuf
sourceSets {
    main {
        proto {
            srcDir(downloadedOtlpProtoDir)
        }
    }
}

tasks.named("processProtoResources") {
    dependsOn(downloadOtlpProto)
}

// Configure the protobuf plugin to use the downloaded proto files and the correct protoc artifact
protobuf {
    protoc {
        artifact = libs.protobufProtoc.get().toString()
    }

    generateProtoTasks {
        all().configureEach {
            dependsOn(downloadOtlpProto)
        }
    }
}

// Set the JVM language level used to build the project.
kotlin {
    jvmToolchain(25)
}

// Configure project's dependencies
repositories {
    mavenCentral()

    // IntelliJ Platform Gradle Plugin Repositories Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-repositories-extension.html
    intellijPlatform {
        defaultRepositories()
    }
}

// Dependencies are managed with Gradle version catalog - read more: https://docs.gradle.org/current/userguide/platforms.html#sub:version-catalog
dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.opentest4j)
    implementation(libs.jacksonDatabind)
    implementation(libs.jacksonDatatypeJsr310)
    implementation(libs.protobufJava)
    implementation(libs.protobufJavaUtil)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        create(
            type = platformType,
            version = platformVersion,
        ) { useInstaller = useInstallerForPlatform }

        // Module dependencies like com.intellij.modules.json belong on the bundled module classpath.
        bundledModules(providers.gradleProperty("platformBundledPlugins").map { raw ->
            raw.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        })

        // Plugin Dependencies. Uses `platformPlugins` property from the gradle.properties file for plugin from JetBrains Marketplace.
        plugins(providers.gradleProperty("platformPlugins").map { it.split(',') })

        testFramework(TestFrameworkType.Platform)
    }
}

// Configure IntelliJ Platform Gradle Plugin - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-extension.html
intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")

        // Extract the <!-- Plugin description --> section from README.md and provide for the plugin's manifest
        description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
            val start = "<!-- Plugin description -->"
            val end = "<!-- Plugin description end -->"

            with(it.lines()) {
                if (!containsAll(listOf(start, end))) {
                    throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
                }
                subList(indexOf(start) + 1, indexOf(end)).joinToString("\n").let(::markdownToHTML)
            }
        }

        val changelog = project.changelog // local variable for configuration cache compatibility
        // Get the latest available change notes from the changelog file
        changeNotes = providers.gradleProperty("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild")
        }
    }

    signing {
        certificateChain = file(providers.gradleProperty("signingCertificate")).readText(Charsets.UTF_8)
        privateKey = providers.environmentVariable("SIGNING_KEY")
        password = providers.environmentVariable("SIGNING_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // The pluginVersion is based on the SemVer (https://semver.org) and supports pre-release labels, like 2.1.7-alpha.3
        // Specify pre-release label to publish the plugin in a custom Release Channel automatically. Read more:
        // https://plugins.jetbrains.com/docs/intellij/deployment.html#specifying-a-release-channel
        channels = providers.gradleProperty("pluginVersion").map { listOf(it.substringAfter('-', "").substringBefore('.').ifEmpty { "default" }) }
    }

    pluginVerification {
        ides {
            verifyPlatformVersions.get().forEach { verifyVersion ->
                create(
                    type = platformType.get(),
                    version = verifyVersion,
                ) { useInstaller = useInstallerForPlatform }
            }
        }
        failureLevel = listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.DEPRECATED_API_USAGES
        )
    }
}

// Configure Gradle Changelog Plugin - read more: https://github.com/JetBrains/gradle-changelog-plugin
changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
}

// Configure Gradle Kover Plugin - read more: https://github.com/Kotlin/kotlinx-kover#configuration
kover {
    reports {
        total {
            xml {
                onCheck = true
            }
        }
    }
}

// Grazie's cloud licence coroutines keep running when the headless IDE used to index searchable
// options shuts down. The platform kills the process after its 10s grace period, so the task reports a
// non-zero exit even though it wrote the index. Grazie contributes nothing to this plugin's options.
tasks.withType<BuildSearchableOptionsTask>().configureEach {
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf("-Didea.suppressed.plugins.id=tanvd.grazi")
    }
}

// The release workflow publishes the signed archive attached to the GitHub release (`-PpublishArchive=<zip>`),
// so what reaches the Marketplace is exactly what the release holds, rather than a fresh build of the tag.
val publishArchive = providers.gradleProperty("publishArchive")

tasks {
    publishPlugin {
        if (publishArchive.isPresent) {
            archiveFiles.setFrom(publishArchive)
            // Drop the default dependencies on buildPlugin/signPlugin, so nothing is rebuilt.
            setDependsOn(emptyList<Any>())
        } else {
            dependsOn(patchChangelog)
        }
    }
}

intellijPlatformTesting {
    runIde {
        // Sandbox against the next IDE release, so the plugin can be tried out there before it ships.
        register("runIdeNext") {
            type = IntelliJPlatformType.Rider
            version = providers.gradleProperty("nextPlatformVersion")
            useInstaller = useInstallerForPlatform
        }

        register("runIdeForUiTests") {
            task {
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Drobot-server.port=8082",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
            }

            plugins {
                robotServerPlugin()
            }
        }
    }
}
/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import dev.drewhamilton.poko.gradle.PokoGradlePlugin
import dev.drewhamilton.poko.gradle.PokoPluginExtension
import io.gitlab.arturbosch.detekt.DetektPlugin
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.logging.Logger
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testretry.TestRetryPlugin
import org.jetbrains.dokka.gradle.DokkaExtension
import org.jetbrains.dokka.gradle.DokkaPlugin
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.w3c.dom.Element
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    alias(libs.plugins.test.retry)
    alias(libs.plugins.publish)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.poko) apply false
    alias(libs.plugins.dokka)
    jacoco
}

// A publish of the files an earlier build made (settings.gradle.kts): the build holds the published projects alone, and
// a placeholder without a build script for each unpublished project their tests name. No list below holds one.
val prebuiltPublication = providers.gradleProperty("wow.publication.prebuilt").orNull.toBoolean()

@Suppress("UNCHECKED_CAST")
val prebuiltPlaceholderProjects: Set<Project> =
    (gradle.extensions.extraProperties["wowPublicationPrebuiltPlaceholders"] as List<String>).map { project(it) }.toSet()

// The projects at the given paths, for the lists below. The build must hold each of them, so a published project that is
// missing fails it. A list that names unpublished projects says so (`withUnpublished`), and is without those that a
// prebuilt publication leaves out; the published ones it names are in `publicationProjects` too, which requires them.
fun includedProjects(vararg paths: String, withUnpublished: Boolean = false): Set<Project> =
    if (withUnpublished && prebuiltPublication) {
        paths.mapNotNull { findProject(it) }.toSet() - prebuiltPlaceholderProjects
    } else {
        paths.map { project(it) }.toSet()
    }

// The repository's test logging, relative to the test JVM's working directory (the project's): a JVM argument is an
// input of the test task, so it is the same in every checkout and the build cache hits across them.
fun Project.testLogbackConfiguration(): String =
    "-Dlogback.configurationFile=${projectDir.toPath().relativize(rootProject.file("config/logback.xml").toPath())}"

val dependenciesProject = project(":wow-dependencies")
// The BOM (`:bom` in bom/bom, artifact wow-bom per D87).
val bomProject = project(":bom")
val bomProjects = setOf(dependenciesProject, bomProject)

// The example, the eShop (D158, D159, D204): built and checked with the modules, never published, and named
// like an application's modules, without the `wow-` prefix of a published artifact. It is five contexts of an API, a domain
// and a server each, and its end-to-end tests, :eshop-e2e.
val eshopProjects = listOf("catalog", "basket", "ordering", "inventory", "payment").flatMap { context ->
    listOf("api", "domain", "server").map { "eshop-$context-$it" }
} + "eshop-e2e"
// The quickstart (D217): the sample of documentation/docs/{en,zh}/start/quickstart.md, one module that is its
// domain and its server, built and tested like the eShop, never published.
val exampleNames = eshopProjects + "quickstart"
val exampleProjects = includedProjects(*exampleNames.map { ":$it" }.toTypedArray(), withUnpublished = true)

val codeCoverageReportProjects = includedProjects(":code-coverage-report", withUnpublished = true)
// The end-to-end architecture benchmark (decision D224) under test/benchmarks/: the benchmark
// domain and server and the load generator (the 9.x twin runs from v10-9x-baseline, D262). Applications, like the
// examples: never published, without an ABI dump, and left out of the coverage reports (code-coverage-report reads
// `e2eBenchmarkProjects`). The server builds and checks with the modules (`:check`) as a user of them. The Wow 10 host
// of the blue-green migration rehearsal (test/migration-rehearsal/) is such an application too: the 9.x
// example ported, which its workflow drives against the 9.x one (migration-rehearsal.yml).
val e2eBenchmarkProjects = includedProjects(
    ":benchmark-server", ":benchmark-search-server", ":benchmark-subscriptions-server", ":benchmark-load",
    ":migration-rehearsal",
    withUnpublished = true,
)
// The modules (documentation/designs/06-modules.md). Every module builds on JDK 21 (decision D29); these stay
// incubating until their API settles; :architecture (Wow's dependency rules), :routing-spike (spike H2), :lease-spike
// (spike H6) and the examples (:eshop-*, :quickstart) are never published.
val moduleProjects = listOf(
    "annotations", "api", "manifest", "query-api", "spi", "kernel", "runtime", "reactor", "query", "query-tck",
    "postgres", "mongo", "kafka", "clickhouse", "elasticsearch", "openapi", "http", "client", "cosec",
    "observability", "spring-boot", "cosid", "cocache-api", "cocache", "spring-cloud", "gateway-affinity",
    "models", "migrate-data", "architecture",
    "test-dsl", "test-query", "test-spring-boot", "tck", "tck-containers", "test-matrix", "simulation",
    "console-relay", "ops-api", "ops-domain", "ops-server",
    "view-store-api", "view-store-domain", "view-store-server",
    "analytics-catalog-api", "analytics-catalog-domain", "analytics-catalog-server", "analytics-catalog-client",
    "analytics-insights-server",
    "compiler", "gradle-plugin", "manifest-tools",
    "routing-spike", "lease-spike", "benchmark-server", "benchmark-search-server", "benchmark-subscriptions-server",
    "migration-rehearsal", "spi-consumer",
).plus(exampleNames).let { names ->
    includedProjects(*names.map { ":$it" }.toTypedArray(), withUnpublished = true)
}

// The contract modules, whose only third-party runtime dependencies are :api's coroutines and Jackson (R5.C-4, G8):
// they import no platform but the coroutines BOM :api's coroutines dependency takes its version from, and leave out the
// SLF4J every other module logs with, so an application's domain module that depends on them keeps its own versions of
// everything.
// wow-cocache-api, the cache of the state views a domain injects (D364), is one too.
val coreContractProjects = includedProjects(":annotations", ":api", ":query-api", ":manifest", ":cocache-api")

// The modules a 10.x release publishes (06-modules.md §6; R.1 turns their publication on). Their ABI is kept in
// `api/<module>.api` (D88, D147, D216; see `abiValidation` below). :migrate-data (a CLI
// application) and :manifest-tools (run in an isolated worker by the same-version Gradle plugin, D83) keep no dump:
// their contract is not a JVM signature.
val abiProjects = includedProjects(
    ":annotations", ":api", ":manifest", ":query-api", ":spi", ":kernel", ":runtime", ":reactor", ":query",
    ":postgres", ":mongo", ":kafka", ":clickhouse", ":elasticsearch", ":openapi", ":http", ":client", ":cosec",
    ":observability", ":spring-boot",
    ":cosid", ":cocache-api", ":cocache", ":spring-cloud", ":models", ":test-dsl", ":test-query", ":test-spring-boot", ":tck", ":query-tck", ":tck-containers",
    ":compiler", ":gradle-plugin", ":analytics-catalog-client",
)
// What a 10.x release publishes to Maven (R.1, D205): the published modules above, :migrate-data and :manifest-tools
// (published, without a dump), and the BOM. :wow-dependencies goes out with them (see `releaseProjects`'
// use below): every POM imports it.
val publishedLibraries = abiProjects + includedProjects(":migrate-data", ":manifest-tools")
val releaseProjects = publishedLibraries + bomProject
// Projects that use Wow the way an application does (D216): the eShop, the platform services' APIs, domains and
// servers, and :architecture. They do not opt in to `@InternalWowApi` or `@ExperimentalWowApi`, so the compiler shows
// where they reach past the public API.
val userProjects = exampleProjects + includedProjects(
    ":console-relay", ":ops-api", ":ops-domain", ":ops-server", ":view-store-api", ":view-store-domain", ":view-store-server",
    ":analytics-catalog-api", ":analytics-catalog-domain", ":analytics-catalog-server", ":analytics-insights-server",
    ":architecture", ":benchmark-server", ":benchmark-search-server", ":benchmark-subscriptions-server",
    ":migration-rehearsal", ":spi-consumer",
    withUnpublished = true,
)
// Projects whose compile classpath carries no `:annotations` (no Wow module dependencies): passing Wow's opt-in markers
// to their Kotlin compilation only emits unresolved-marker warnings. `:gradle-plugin` adds `:manifest`/`:kernel` in its
// tests alone, so only its main compilation skips them.
val noAnnotationsProjects = includedProjects(":cocache-api", ":tck-containers", ":test-matrix", withUnpublished = true)
val gradlePluginProjects = includedProjects(":gradle-plugin")

// D87: a project's name and directory carry no `wow-` prefix (`:kernel` in core/kernel); its jar, Kotlin module and
// Maven artifactId do (`wow-kernel`), so the coordinates users see are unchanged. A project whose name cannot be its
// artifact minus the prefix (a Gradle task name, such as the test DSL's `:test-dsl`) is mapped here.
val artifactIds = mapOf("test-dsl" to "wow-test")
fun Project.artifactName(): String =
    if (this == bomProject || this in moduleProjects && this !in exampleProjects && this !in e2eBenchmarkProjects) {
        artifactIds[name] ?: "wow-$name"
    } else {
        name
    }
// Libraries that build and test like the others but are not published yet: the modules a release does not publish
// (the platform's APIs, domains and servers, :test-matrix, :architecture, the spikes and the eShop).
val incubatingProjects = moduleProjects - publishedLibraries
val publishProjects = subprojects - prebuiltPlaceholderProjects - exampleProjects - codeCoverageReportProjects -
    e2eBenchmarkProjects - incubatingProjects
val libraryProjects = publishProjects - bomProjects + incubatingProjects + e2eBenchmarkProjects
// What the BOM constrains: exactly the libraries a 10.x release publishes.
val bomConstrainedProjects = publishedLibraries
val isInCI = !System.getenv("CI").isNullOrEmpty()
// Gradle test retries in CI: enabled by default for pull requests and branch pushes (with `failOnPassedAfterRetry = true`
// so retry-passed flakes still fail the build), and disabled (`-Pwow.test.retry=false` or `WOW_TEST_NO_RETRY=true`) on
// nightly / workflow_dispatch full runs so concurrency and container races fail immediately on attempt 1.
val testRetryEnabled = isInCI &&
    providers.gradleProperty("wow.test.retry").orNull?.lowercase() != "false" &&
    providers.environmentVariable("WOW_TEST_NO_RETRY").orNull?.lowercase() !in setOf("true", "1")
// The JDK the tests run on, when not the toolchain's: CI runs them on Temurin 25 (`-Pwow.test.java=25`; D368 runs
// Wow on 25), and on workflow_dispatch (nightly and release admission) on the toolchain's 21 too (D29), while the
// toolchain still compiles for 21.
val testJava = providers.gradleProperty("wow.test.java").orNull
ext.set("libraryProjects", libraryProjects)
ext.set("e2eBenchmarkProjects", e2eBenchmarkProjects)
ext.set("bomConstrainedProjects", bomConstrainedProjects)
ext.set("projectByArtifact", (releaseProjects - bomProjects).associateBy { it.artifactName() })

enum class WowTestLayer(
    val sourceSetName: String,
    val taskName: String,
    val description: String,
) {
    INTEGRATION(
        sourceSetName = "integrationTest",
        taskName = "integrationTest",
        description = "Runs container-backed integration tests.",
    ),
}

val localTestProjects = libraryProjects
val integrationTestProjects = includedProjects(
    ":postgres",
    ":mongo",
    ":kafka",
    ":clickhouse",
    ":elasticsearch",
    ":spring-boot",
    ":cocache",
    ":spring-cloud",
    ":routing-spike",
    ":lease-spike",
    ":eshop-ordering-server",
    ":eshop-e2e",
    ":console-relay",
    ":ops-server",
    ":view-store-server",
    ":analytics-catalog-server",
    ":analytics-catalog-client",
    ":migrate-data",
    withUnpublished = true,
)
// ci.yml runs the integration tests in shards (its `integration` matrix): `-Pwow.integration.projects=":mongo :postgres"`
// narrows `:integrationTest`, and the test data `integrationCoverageReport` reads, to those projects. The report
// still covers the classes of every project above, so a shard's tests count on the modules of the other shards too.
val integrationShardProjects = providers.gradleProperty("wow.integration.projects").orNull?.let { paths ->
    paths.split(' ', ',').filter(String::isNotBlank).map { path ->
        project(path).also {
            require(it in integrationTestProjects) { "$path is not an integration test project" }
        }
    }.toSet()
} ?: integrationTestProjects

// ci.yml runs `:check` in shards (its `check` matrix): `-Pwow.check.shard=<name>` narrows `:check`, and the test data
// `coverageReport` reads, to the shard's modules. The named shards list theirs and `rest` takes every other module, so
// each module is checked in exactly one shard. They are balanced by the CI jobs' task timings: `:spring-boot:test`,
// `:runtime:test`, `:gradle-plugin:test`, `:compiler:test`, and `:manifest-tools:test` (plus `testOnSpringdocJackson`)
// are the heaviest unit suites, so each sits in its own shard (`host`, `runtime`, `gradle-plugin`, `compiler`,
// `manifest-tools`), while the applications on the host sit together in `apps`.
// A module whose code other modules' tests exercise sits with them (CoSec, the HTTP edge and the client with the host,
// the analytics catalog's domain with its server, the query engine with the services that query): Codecov merges the
// shards' reports line by line but not branch by branch, so a branch covered half in one shard and half in another
// would count as partly covered.
val checkShards = mapOf(
    "host" to includedProjects(":spring-boot", ":cosec", ":http", ":client"),
    "apps" to includedProjects(
        ":console-relay", ":ops-server", ":view-store-server", ":analytics-catalog-server", ":analytics-catalog-domain",
        ":analytics-insights-server", ":analytics-catalog-client",
        ":eshop-catalog-server", ":eshop-basket-server", ":eshop-ordering-server", ":eshop-inventory-server",
        ":eshop-payment-server", ":quickstart", ":query", ":query-api", ":query-tck",
        ":elasticsearch", ":migrate-data",
        withUnpublished = true,
    ),
    "runtime" to includedProjects(
        ":runtime", ":observability", ":cocache", ":spring-cloud", ":gateway-affinity",
        withUnpublished = true,
    ),
    "gradle-plugin" to includedProjects(":gradle-plugin"),
    "compiler" to includedProjects(":compiler", ":models"),
    "manifest-tools" to includedProjects(":manifest-tools"),
)
checkShards.forEach { (name, projects) ->
    val strays = projects - moduleProjects
    require(strays.isEmpty()) { "The check shard $name names projects that are not modules: $strays" }
}
checkShards.values.flatten().groupBy { it }.filterValues { it.size > 1 }.keys.let { twice ->
    require(twice.isEmpty()) { "Modules in two check shards: $twice" }
}
// The end-to-end benchmark's load generator is no module, but `:check` runs its unit tests and detekt with the rest:
// no module's check covers it, and the bench workflow only builds it.
val checkedTools = includedProjects(":benchmark-load", withUnpublished = true)
val checkShardProjects: Set<Project> = when (val shard = providers.gradleProperty("wow.check.shard").orNull) {
    null -> moduleProjects + checkedTools
    "rest" -> moduleProjects - checkShards.values.flatten().toSet() + checkedTools
    else -> requireNotNull(checkShards[shard]) { "No check shard $shard: ${checkShards.keys + "rest"}" }
}

ext.set("localTestProjects", localTestProjects)
ext.set("integrationTestProjects", integrationTestProjects)
ext.set("moduleProjects", moduleProjects)
ext.set("integrationShardProjects", integrationShardProjects)
ext.set("checkShardProjects", checkShardProjects)

// A hung integration test leaves evidence instead of a silent job timeout (a 37-minute hang of the eShop's end to end
// printed nothing, 2026-10-27). JUnit fails any test or lifecycle method that runs past `wow.test.timeout-minutes`
// (10 by default; the slowest suite takes about 3 minutes); before that, a task that makes no test progress for
// `wow.test.hang-idle-seconds` (480) writes a jstack of every JVM below this build (the test worker and the service
// JVMs it started) to build/reports/hang-dumps/, which CI uploads when the job fails or is cancelled.
val testTimeoutMinutes = providers.gradleProperty("wow.test.timeout-minutes").orNull?.toLong() ?: 10L
val hangIdleSeconds = providers.gradleProperty("wow.test.hang-idle-seconds").orNull?.toLong() ?: 480L

// Detekt reports and changes nothing, in CI and before a push alike. `-Pwow.detekt.autoCorrect` lets a developer's run
// correct the formatting rules' findings in place, to be read before they are committed.
val detektAutoCorrect = providers.gradleProperty("wow.detekt.autoCorrect").orNull?.let { it != "false" } ?: false

/**
 * Watches one test task: whenever no test or suite of it starts or finishes for [idleSeconds] while it runs, it dumps
 * the threads of every JVM below this build into [dir], at most [MAX_DUMPS] times a run, and says so in the build log.
 */
class HangWatch(
    private val task: String,
    private val dir: File,
    private val idleSeconds: Long,
    private val logger: Logger,
) : TestListener {
    @Volatile
    private var last = System.nanoTime()

    @Volatile
    private var running = "-"

    @Volatile
    private var thread: Thread? = null

    private fun progress(what: String? = null) {
        last = System.nanoTime()
        what?.let { running = it }
    }

    override fun beforeSuite(suite: TestDescriptor) {
        progress(suite.displayName)
        if (suite.parent == null) {
            thread = Thread(::watch, "hang-watch $task").apply {
                isDaemon = true
                start()
            }
        }
    }

    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        progress()
        if (suite.parent == null) thread?.interrupt()
    }

    override fun beforeTest(test: TestDescriptor) = progress("${test.className} > ${test.displayName}")

    override fun afterTest(test: TestDescriptor, result: TestResult) = progress()

    private fun watch() {
        var dumps = 0
        try {
            while (dumps < MAX_DUMPS) {
                Thread.sleep(TimeUnit.SECONDS.toMillis(POLL_SECONDS))
                val idle = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - last)
                if (idle >= idleSeconds) {
                    dump(idle, ++dumps)
                    last = System.nanoTime()
                }
            }
        } catch (_: InterruptedException) {
            // The task's tests finished.
        }
    }

    private fun dump(idle: Long, n: Int) {
        val into = dir.resolve("dump-$n").apply { mkdirs() }
        val jstack = File(System.getProperty("java.home"), "bin/jstack")
        // The test workers and every JVM below them (the services a test started); all of this build's, without one.
        val all = ProcessHandle.current().descendants()
            .filter { it.info().command().orElse("").endsWith("java") }
            .toList()
        val workers = all.filter { it.info().commandLine().orElse("").contains(TEST_WORKER) }
        val jvms = if (workers.isEmpty()) {
            all
        } else {
            (workers + workers.flatMap { it.descendants().toList() })
                .filter { it.info().command().orElse("").endsWith("java") }
                .distinct()
        }
        into.resolve("README.txt").writeText(
            "$task made no test progress for $idle s; last started: $running\n" +
                jvms.joinToString("\n") { "pid ${it.pid()}: ${it.info().commandLine().orElse("?").take(COMMAND_CHARS)}" } +
                "\n",
        )
        for (jvm in jvms) {
            val process = ProcessBuilder(jstack.path, "-l", jvm.pid().toString())
                .redirectErrorStream(true)
                .redirectOutput(into.resolve("jstack-${jvm.pid()}.txt"))
                .start()
            if (!process.waitFor(JSTACK_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        logger.lifecycle("HANG: $task made no test progress for $idle s (last started: $running); jstack of ${jvms.size} JVM(s) in $into")
    }

    private companion object {
        const val MAX_DUMPS = 3
        const val POLL_SECONDS = 15L
        const val JSTACK_SECONDS = 60L
        const val COMMAND_CHARS = 300
        const val TEST_WORKER = "GradleWorkerMain"
    }
}

fun Project.registerJvmTestLayer(
    layer: WowTestLayer,
    includeInCheck: Boolean,
) {
    val sourceSets = extensions.getByType<SourceSetContainer>()
    val mainSourceSet = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
    val layerSourceSet = sourceSets.maybeCreate(layer.sourceSetName)

    configurations.named("${layer.sourceSetName}Implementation") {
        extendsFrom(configurations.getByName("testImplementation"))
    }
    configurations.named("${layer.sourceSetName}RuntimeOnly") {
        extendsFrom(configurations.getByName("testRuntimeOnly"))
    }

    layerSourceSet.compileClasspath += mainSourceSet.output
    layerSourceSet.runtimeClasspath += layerSourceSet.output + layerSourceSet.compileClasspath

    extensions.configure<KotlinJvmProjectExtension> {
        target.compilations.getByName(layer.sourceSetName)
            .associateWith(target.compilations.getByName(SourceSet.MAIN_SOURCE_SET_NAME))
    }

    val testTask = tasks.register<Test>(layer.taskName) {
        description = layer.description
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        testClassesDirs = layerSourceSet.output.classesDirs
        classpath = layerSourceSet.runtimeClasspath
        shouldRunAfter(tasks.named("test"))
        useJUnitPlatform()
        testLogging {
            exceptionFormat = TestExceptionFormat.FULL
        }
        jvmArgs = listOf(testLogbackConfiguration())
        systemProperty("junit.jupiter.execution.timeout.default", "$testTimeoutMinutes m")
        addTestListener(
            HangWatch(
                path,
                layout.buildDirectory.dir("reports/hang-dumps/${layer.taskName}").get().asFile,
                hangIdleSeconds,
                logger,
            ),
        )
        retry {
            if (testRetryEnabled) {
                maxRetries = 2
                maxFailures = 20
            } else {
                maxRetries = 0
            }
            failOnPassedAfterRetry = true
        }
    }

    tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) {
        if (includeInCheck) {
            dependsOn(testTask)
        }
    }
}

// The repository build's platform (`allprojects` below): never published.
val BUILD_PLATFORM = "wowBuildPlatform"

// The Jackson 3 Spring Boot's BOM manages, read from the BOM as `:wow-dependencies` reads its constraints, never
// written here: every classpath the build resolves takes its `jackson-bom`, enforced, so a library that asks for a
// later one (swagger-core 3 asks for 3.2) does not lift it. One Jackson, the one Wow's codecs are tested on, for its
// modules, their tests and its services alike: the one a Maven build under Boot's parent resolves, springdoc's own
// among them. Each project reads it by a resolution of its own, and only when one of its classpaths resolves or its
// `checkJackson` runs (`allprojects` below): configuring the build resolves nothing, before the root's repositories
// are declared or after, and no project resolves another's configuration.
val bootBom = libs.spring.boot.dependencies.get()
fun Project.readBootJackson(): String = readJackson(
    "spring-boot-dependencies ${bootBom.version}",
    dependencies.platform(bootBom.toString()),
)

// The Jackson 3 a Gradle application resolves that imports Boot's BOM with `platform(...)` and takes Wow's springdoc:
// swagger-core asks for a later one than Boot manages, which Gradle's conflict resolution takes (3.2 over Boot 4.2's
// 3.1, #6657). Read as [readBootJackson] reads Boot's, never written here. Wow's JSON runs on both: the codecs' tests
// run on this one too ([SPRINGDOC_JACKSON_TEST] below), so the minors Wow supports are Boot's and this one.
val springdocBom = libs.springdoc.bom.get()
fun Project.readSpringdocJackson(): String = readJackson(
    "springdoc-openapi-bom ${springdocBom.version} under spring-boot-dependencies ${bootBom.version}",
    dependencies.platform(bootBom.toString()),
    dependencies.platform(springdocBom.toString()),
    dependencies.create("org.springdoc:springdoc-openapi-starter-common"),
)

/** The version of `jackson-databind` a detached resolution of [declared] (and `jackson-databind`) selects. */
fun Project.readJackson(source: String, vararg declared: Dependency): String {
    val databind = "tools.jackson.core:jackson-databind"
    val result = configurations.detachedConfiguration(*declared, dependencies.create(databind)).incoming.resolutionResult
    return result.allComponents.mapNotNull { it.moduleVersion }
        .singleOrNull { "${it.group}:${it.name}" == databind }?.version
        ?: throw GradleException(
            "Cannot read the version of $databind from $source in $path: " +
                result.allDependencies.filterIsInstance<UnresolvedDependencyResult>().joinToString("; ") { unresolved ->
                    generateSequence(unresolved.failure) { it.cause }.mapNotNull { it.message }.distinct()
                        .joinToString(": ")
                }.ifEmpty { "it resolves, and manages no such module" },
        )
}

// The test runtime classpath of the codecs' second suite: the test runtime classpath on springdoc's Jackson.
val SPRINGDOC_JACKSON_CLASSPATH = "springdocJacksonTestRuntimeClasspath"
val SPRINGDOC_JACKSON_TEST = "testOnSpringdocJackson"

// The tests that hold files of the whole repository (documentation, shipped configurations, other modules' sources) to
// the code run in a task of their own, so that a change of those files alone leaves the module's unit tests cached.
val AUDIT_TEST = "auditTest"
val AUDIT_SPRINGDOC_JACKSON_TEST = "auditTestOnSpringdocJackson"
val UNIT_TEST_TASKS = setOf(JavaPlugin.TEST_TASK_NAME, SPRINGDOC_JACKSON_TEST)
val AUDIT_TEST_TASKS = setOf(AUDIT_TEST, AUDIT_SPRINGDOC_JACKSON_TEST)
val auditTests: Map<Project, List<String>> = listOf(
    ":http" to listOf("me/ahoo/wow/http/HttpReferenceTest", "me/ahoo/wow/http/query/DocumentedQueriesTest"),
    ":query" to listOf("me/ahoo/wow/query/BackendHelperGuardrailTest"),
    ":query-tck" to listOf("me/ahoo/wow/query/tck/BackendNumbersReferenceTest"),
    ":spring-boot" to listOf(
        "me/ahoo/wow/spring/boot/KeyLevelTest",
        "me/ahoo/wow/spring/boot/KeyNamingTest",
        "me/ahoo/wow/spring/boot/config/ConfigurationKeysTest",
    ),
).mapNotNull { (path, classes) -> findProject(path)?.let { it to classes } }.toMap()
ext.set("auditTestProjects", auditTests.keys)

// The classpaths the build resolves for Wow's own code: every resolvable configuration (the source sets' compile and
// runtime classpaths, KSP's, the fixtures', `wowTools`, detekt's plugins, ...) but the tools' own (the Kotlin
// compiler's, Dokka's, JaCoCo's, the detekt CLI's, the TestKit's plugin classpath and the fixtures' external modules),
// whose versions are theirs. A publication reads none of them (`apiElements` and `runtimeElements` are consumable).
val TOOL_CLASSPATH = Regex("""^(kotlin|dokka|jacoco|detekt$|functionalPluginClasspath|fixtureExternal).*""")
fun String.isBuildClasspath(): Boolean = !TOOL_CLASSPATH.matches(this)

val useMavenLocal = providers.gradleProperty("wow.mavenLocal").orNull.toBoolean()

allprojects {
    // A placeholder is only a path that a test dependency names: nothing of it is built, published or resolved.
    if (this in prebuiltPlaceholderProjects) return@allprojects
    repositories {
        mavenCentral()
        if (useMavenLocal) {
            mavenLocal()
        }
    }
    // The repository build's own platform (R5.C-4, D287): the versions Wow is built, tested and linted with, the
    // Spring Boot BOM, the test and lint platforms among them. Only the classpaths the build resolves extend from it,
    // never a configuration a publication reads, so no published POM or module metadata carries it: a published
    // module imports the slim :wow-dependencies alone, and its POM names the versions this platform resolved.
    val buildPlatform = configurations.create(BUILD_PLATFORM) {
        isCanBeConsumed = false
        isCanBeResolved = false
    }
    // Boot's Jackson ([readBootJackson]), read at most once, when this project first resolves a classpath or checks
    // it. Its `jackson-bom` joins the platform as a classpath resolves (`withDependencies`), not as a provider in its
    // dependencies: KSP asks whether its configurations, which extend the platform, have any while the project is
    // configured, which would read it then.
    val bootJackson by lazy { this@allprojects.readBootJackson() }
    val springdocJackson by lazy { this@allprojects.readSpringdocJackson() }
    buildPlatform.withDependencies {
        add(dependencies.enforcedPlatform("tools.jackson:jackson-bom:$bootJackson"))
    }
    dependencies {
        buildPlatform(platform(dependenciesProject))
        buildPlatform(platform(rootProject.libs.spring.boot.dependencies))
        buildPlatform(platform(rootProject.libs.cosid.bom))
        buildPlatform(platform(rootProject.libs.cocache.bom))
        buildPlatform(platform(rootProject.libs.opentelemetry.bom))
        buildPlatform(platform(rootProject.libs.opentelemetry.instrumentation.bom))
        buildPlatform(platform(rootProject.libs.springdoc.bom))
        buildPlatform(platform(rootProject.libs.fluent.assert.bom))
        buildPlatform(platform(rootProject.libs.testcontainers.bom))
        buildPlatform(platform(rootProject.libs.junit.bom))
        constraints {
            // The Guava com.clickhouse:client-v2 brings to :clickhouse (33.4.6), lifted for the build alone: a 9.x
            // carry-over (wow-core used Guava), for no advisory, so a wow-clickhouse application keeps client-v2's.
            buildPlatform(rootProject.libs.guava)
            // elasticsearch-java 9.5.6, which Spring Boot 4.2.0 manages, brings Jackson 2.22.2 (jackson-core and
            // jackson-databind), open to GHSA-wv8q-qhhj-9h54, GHSA-cxp5-3px4-pw24, GHSA-p6pp-m3f8-5c89 and
            // GHSA-7hhh-6rmp-j9qf; 9.5.7 brings 2.22.4, and the Jackson 3 Boot manages (3.1.8). Wow builds the
            // client on a Jackson 3 mapper, so none is reachable in Wow's use, but an application of
            // wow-elasticsearch resolves what the client brings: :elasticsearch declares the client, so its
            // published POM names 9.5.7 (versionMapping). Remove it once Spring Boot manages 9.5.7 or later.
            buildPlatform(rootProject.libs.elasticsearch.java)
            buildPlatform(rootProject.libs.mockk)
            buildPlatform(rootProject.libs.detekt.formatting)
        }
    }
    configurations.matching { it.isCanBeResolved && it.name.isBuildClasspath() }.configureEach {
        extendsFrom(buildPlatform)
    }
    // Guards the one Jackson: `check` fails when a classpath the platform reaches resolves a Jackson 3 module at
    // another version than Boot's ([readBootJackson]), whatever brought it. All of them, not the runtime classpaths
    // alone: Wow's codecs also run on KSP's processor classpaths, `wowTools`, the fixtures' and the contracts'
    // classpaths, and a compile classpath at another version would compile against an API the tests do not run. The
    // one exception is exact: the codecs' second suite runs on springdoc's Jackson ([readSpringdocJackson]), its
    // classpath on that version and no other.
    val checkJackson = tasks.register("checkJackson") {
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        description = "Fails when a classpath of the build resolves a Jackson 3 module at another version than Boot's."
        val classpaths = configurations.matching { it.isCanBeResolved && it.name.isBuildClasspath() }
        val owner = this@allprojects.path
        doLast {
            val boot = bootJackson
            val others = classpaths.flatMap { classpath ->
                val expected = if (classpath.name == SPRINGDOC_JACKSON_CLASSPATH) springdocJackson else boot
                classpath.incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
                    .filter { it.group.startsWith("tools.jackson") && it.version != expected }
                    .map { "${classpath.name}: ${it.group}:${it.name}:${it.version}" }
            }
            check(others.isEmpty()) {
                "Jackson is $boot, Spring Boot's, on every classpath of the build (springdoc's on " +
                    "$SPRINGDOC_JACKSON_CLASSPATH), but $owner resolves " + others.joinToString()
            }
        }
    }
    plugins.withType<LifecycleBasePlugin> {
        tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(checkJackson) }
    }
    // A project of the build declares Wow by its coordinates, as a user's build does: the examples, the platform
    // services, the test applications, and what the Gradle plugin adds (wow-bom, wow-kernel, wow-api, wow-compiler,
    // wow-manifest-tools). Each resolves to the project that publishes it (D363 ⑤).
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            (releaseProjects - bomProjects).forEach { published ->
                substitute(module("me.ahoo.wow:${published.artifactName()}")).using(project(published.path))
            }
            // A BOM is requested as a platform, and resolves to the project's platform variant.
            bomProjects.forEach { bom ->
                substitute(platform(module("me.ahoo.wow:${bom.artifactName()}"))).using(platform(project(bom.path)))
            }
        }
    }
    apply<DetektPlugin>()
    configure<DetektExtension> {
        config.setFrom(files("${rootProject.rootDir}/config/detekt/detekt.yml"))
        buildUponDefaultConfig = true
        autoCorrect = detektAutoCorrect
        // The integration tests and the test fixtures meet the rules the unit tests meet: `detekt`, which `check`
        // runs, reads them beside the plugin's own `src/main` and `src/test`.
        source.from("src/integrationTest/kotlin", "src/testFixtures/kotlin")
    }
    dependencies {
        detektPlugins("io.gitlab.arturbosch.detekt:detekt-formatting")
    }
    // A test JUnit finds but will not run fails the run, not just its log: a `@Test` whose Kotlin expression body
    // returns a value, or one that is private or static, is a discovery issue of severity WARNING, which JUnit
    // otherwise only logs while it skips the method (#6281).
    tasks.withType<Test>().configureEach {
        systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
    }
    tasks.withType<Jar> {
        manifest {
            attributes["Implementation-Title"] = project.artifactName()
            attributes["Implementation-Version"] = project.version
        }
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
}

configure(bomProjects) {
    apply<JavaPlatformPlugin>()
    configure<JavaPlatformExtension> {
        allowDependencies()
    }
}

configure(libraryProjects) {
    apply<DokkaPlugin>()
    configure<DokkaExtension> {
        dokkaPublications.html {
            suppressInheritedMembers.set(true)
        }
    }
    apply<JacocoPlugin>()
    apply<JavaLibraryPlugin>()
    if (project in moduleProjects) {
        configure<BasePluginExtension> {
            archivesName.set(artifactName())
        }
    }
    configure<JavaPluginExtension> {
        withJavadocJar()
        withSourcesJar()
    }
    apply(plugin = "org.jetbrains.kotlin.jvm")
    configure<KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }
    tasks.withType<KotlinCompile> {
        compilerOptions {
            freeCompilerArgs.add("-Xjsr305=strict")
            val hasAnnotations =
                project !in noAnnotationsProjects && (project !in gradlePluginProjects || name != "compileKotlin")
            // Wow's own modules share internal declarations and build on its experimental ones; a user module
            // (`userProjects`, the end-to-end benchmark) does not (D216).
            if (hasAnnotations && project !in userProjects && project !in e2eBenchmarkProjects) {
                optIn.addAll(
                    "me.ahoo.wow.api.annotation.InternalWowApi",
                    "me.ahoo.wow.api.annotation.ExperimentalWowApi",
                )
            }
            // Wow's own modules implement or wire the `:spi` ports (D216), so they opt in whole, and the test, contract
            // and benchmark code of Wow's own projects exercises the SPI directly. A user module does not, its tests
            // included: it opts in where it implements or calls an SPI seam, as an application does (D483 ⑬).
            val wowModule = project in moduleProjects && project !in userProjects
            if (hasAnnotations && (wowModule || project !in userProjects && name != "compileKotlin")) {
                optIn.add("me.ahoo.wow.api.annotation.WowSpi")
            }
            javaParameters = true
        }
    }
    // Wow's interfaces compile to plain JVM default methods, without the `DefaultImpls` classes (`-jvm-default=
    // no-compatibility`, D216): free before the API freeze, a binary break after it.
    if (project in moduleProjects) {
        tasks.withType<KotlinCompile> {
            compilerOptions.jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
        }
    }
    tasks.withType<JavaCompile> {
        options.compilerArgs.addAll(listOf("-parameters"))
    }
    apply<TestRetryPlugin>()
    tasks.withType<Test> {
        useJUnitPlatform()
        if (name in UNIT_TEST_TASKS + AUDIT_TEST_TASKS) {
            // Skip Reactor Netty's default 2s shutdown quiet period in unit and audit tests; integrationTest keeps the
            // default.
            systemProperty("reactor.netty.ioShutdownQuietPeriod", "0")
        }
        if (project !in gradlePluginProjects && name in UNIT_TEST_TASKS) {
            val maxTestForks = providers.gradleProperty("wow.test.maxParallelForks").orNull?.toIntOrNull()
                ?: providers.environmentVariable("WOW_TEST_MAX_PARALLEL_FORKS").orNull?.toIntOrNull()
                ?: 4
            maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, maxTestForks.coerceAtLeast(1))
        }
        testLogging {
            exceptionFormat = TestExceptionFormat.FULL
        }
        System.getProperty("wow-test.snapshot.update")?.let {
            systemProperty("wow-test.snapshot.update", it)
        }
        // fix logging missing code for JacocoPlugin
        jvmArgs = listOf(testLogbackConfiguration())
        testJava?.let { version ->
            javaLauncher.set(
                project.extensions.getByType<JavaToolchainService>().launcherFor {
                    languageVersion.set(JavaLanguageVersion.of(version))
                },
            )
        }
        retry {
            if (testRetryEnabled) {
                maxRetries = 2
                maxFailures = 20
            } else {
                maxRetries = 0
            }
            failOnPassedAfterRetry = true
        }
    }
    dependencies {
        // The slim platform every published module imports (D287), but the contract modules (`coreContractProjects`);
        // the build's own versions come from `wowBuildPlatform` above.
        if (project !in coreContractProjects) {
            api(platform(dependenciesProject))
            implementation("org.slf4j:slf4j-api")
        }
        testImplementation("io.micrometer:micrometer-core")
        testImplementation("ch.qos.logback:logback-classic")
        testImplementation("me.ahoo.test:fluent-assert-core")
        testImplementation("io.mockk:mockk") {
            exclude(group = "org.slf4j", module = "slf4j-api")
        }
        testImplementation("org.junit.jupiter:junit-jupiter-api")
        testImplementation("org.junit.jupiter:junit-jupiter-params")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
        testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    }
}

configure(integrationTestProjects) {
    registerJvmTestLayer(WowTestLayer.INTEGRATION, includeInCheck = false)
    tasks.named<Test>("integrationTest") {
        listOf("wow-test.postgres.image", "wow-test.mongo.image", "wow-test.kafka.image").forEach { key ->
            providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
        }
    }
}

// Plain old Kotlin objects whose equals/hashCode/toString are generated at compile time without data-class copy or
// componentN (decisions D216, D227, D228, D643). Uses Wow's own SOURCE-retention @Poko annotation in :annotations so
// Poko adds no poko-annotations dependency to any published POM or module metadata.
val pokoProjects = includedProjects(
    ":api",
    ":manifest",
    ":query-api",
    ":spi",
    ":kernel",
    ":runtime",
    ":query",
    ":query-tck",
    ":postgres",
    ":mongo",
    ":kafka",
    ":clickhouse",
    ":openapi",
    ":http",
    ":client",
    ":cosec",
    ":spring-boot",
    ":models",
    ":test-dsl",
    ":test-query",
)
configure(pokoProjects) {
    apply<PokoGradlePlugin>()
    configure<PokoPluginExtension> {
        pokoAnnotation.set("me/ahoo/wow/api/annotation/Poko")
    }
}

configure(auditTests.keys) {
    val classes = auditTests.getValue(this)
    // Without this, a renamed class would match nothing, and Gradle would skip the task without an error.
    classes.forEach {
        require(file("src/test/kotlin/$it.kt").isFile) { "$path has no audit test $it: update auditTests" }
    }
    // The class and its nested, companion and anonymous classes.
    val classFiles = classes.flatMap { listOf("$it.class", "$it\$*.class") }
    val testSources = extensions.getByType<SourceSetContainer>().named(SourceSet.TEST_SOURCE_SET_NAME)
    val auditTest = tasks.register<Test>(AUDIT_TEST) {
        description = "Runs the tests that hold the repository's files to this module's code."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        shouldRunAfter(tasks.named(JavaPlugin.TEST_TASK_NAME))
        testClassesDirs = testSources.get().output.classesDirs
        classpath = testSources.get().runtimeClasspath
        include(classFiles)
    }
    tasks.named<Test>(JavaPlugin.TEST_TASK_NAME) { exclude(classFiles) }
    tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(auditTest) }
}

// The modules whose tests hold Wow's codecs run them twice in `check`: on Boot's Jackson (`test`), and on the one a
// `platform(...)` application with springdoc resolves ([readSpringdocJackson]), as an application runs Wow's jars,
// compiled against Boot's (#6657). The second suite is `test` with its classpath's Jackson moved, and nothing else;
// it does nothing when the two are one.
val jacksonTestProjects = listOf(
    ":spi", ":kernel", ":runtime", ":query", ":manifest-tools", ":http", ":client", ":openapi",
    ":analytics-catalog-client", ":test-dsl",
).map(::project)
configure(jacksonTestProjects) {
    val testRuntime = configurations.named(JavaPlugin.TEST_RUNTIME_CLASSPATH_CONFIGURATION_NAME)
    val springdocRuntime = configurations.resolvable(SPRINGDOC_JACKSON_CLASSPATH) {
        val test = testRuntime.get()
        test.extendsFrom.forEach { extendsFrom(it) }
        attributes {
            test.attributes.keySet().forEach { key ->
                @Suppress("UNCHECKED_CAST")
                attribute(key as Attribute<Any>, test.attributes.getAttribute(key)!!)
            }
        }
        val springdoc = lazy { readSpringdocJackson() }
        resolutionStrategy.eachDependency {
            if (requested.group.startsWith("tools.jackson")) useVersion(springdoc.value)
        }
    }
    val springdocTest = tasks.register<Test>(SPRINGDOC_JACKSON_TEST) {
        description = "Runs the unit tests on the Jackson springdoc lifts a platform(...) application to."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        shouldRunAfter(tasks.named(JavaPlugin.TEST_TASK_NAME))
        // coverageReport reads only `test`'s execution data, so skip JaCoCo instrumentation overhead here.
        extensions.configure<JacocoTaskExtension> {
            isEnabled = false
        }
        val boot = provider { readBootJackson() }
        val springdoc = provider { readSpringdocJackson() }
        onlyIf("springdoc's Jackson is another than Boot's") { springdoc.get() != boot.get() }
    }
    // The audits as well, so that no test loses its second leg.
    val springdocAudit = if (this in auditTests) {
        tasks.register<Test>(AUDIT_SPRINGDOC_JACKSON_TEST) {
            description = "Runs the audit tests on the Jackson springdoc lifts a platform(...) application to."
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            shouldRunAfter(tasks.named(AUDIT_TEST))
            extensions.configure<JacocoTaskExtension> {
                isEnabled = false
            }
            val boot = provider { readBootJackson() }
            val springdoc = provider { readSpringdocJackson() }
            onlyIf("springdoc's Jackson is another than Boot's") { springdoc.get() != boot.get() }
        }
    } else {
        null
    }
    // The module's own task, as its build script configured it, on the other classpath: copied once that script ran.
    afterEvaluate {
        fun TaskProvider<Test>.repeats(name: String) {
            val source = tasks.named<Test>(name).get()
            configure {
                testClassesDirs = source.testClassesDirs
                classpath = source.classpath - testRuntime.get() + springdocRuntime.get()
                setIncludes(source.includes)
                setExcludes(source.excludes)
                systemProperties(source.systemProperties)
                // JaCoCo's agent excepted, which JaCoCo gives every test task, writing its own task's coverage.
                jvmArgumentProviders.addAll(
                    source.jvmArgumentProviders.filterNot { it.javaClass.name.startsWith("org.gradle.testing.jacoco.") },
                )
                inputs.files(source.inputs.files).withPropertyName("testInputs")
                    .withPathSensitivity(PathSensitivity.RELATIVE)
                    .ignoreEmptyDirectories()
            }
        }
        springdocTest.repeats(JavaPlugin.TEST_TASK_NAME)
        springdocAudit?.repeats(AUDIT_TEST)
    }
    tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(listOfNotNull(springdocTest, springdocAudit)) }
}

// A hung test in any check shard (`moduleProjects + checkedTools`, what `:check` covers without `wow.check.shard`)
// fails by itself and says where (#10317, #11630), instead of holding its CI job until CI cancels it, which may keep no
// log. JUnit fails a test or lifecycle method that runs past five minutes and prints the stacks of the platform threads
// before it interrupts the one it timed out; each runs in a thread of its own, so one that ignores the interrupt is
// left behind and the next tests run, and what a `@BeforeEach` binds to its thread is not there in the test. JUnit does
// not bound a dynamic test: `:runtime`'s `boundedTest` does, for the tests made with it. The task's own timeout ends
// what neither bounds, below the limit of the CI jobs that run it: 15 minutes for `AUDIT_TEST_TASKS` and
// `:architecture` (the `architecture` job has 20), 30 for every other task (`check` and `check-runtime-springdoc` have
// 40). A debugger turns JUnit's timeout off.
//
// Every `Test` task gets these, a new one too, but `NON_CHECK_TEST_TASKS`, which no `check` runs: `integrationTest` has
// its `wow.test.timeout-minutes` and `HangWatch`; `soakTest` and `clusterTest` take as long as their soak or cluster
// run.
val NON_CHECK_TEST_TASKS = setOf(WowTestLayer.INTEGRATION.taskName, "soakTest", "clusterTest")
configure(moduleProjects + checkedTools) {
    tasks.withType<Test>().configureEach {
        if (name in NON_CHECK_TEST_TASKS) return@configureEach
        systemProperty("junit.jupiter.execution.timeout.default", "5 m")
        systemProperty("junit.jupiter.execution.timeout.mode", "disabled_on_debug")
        systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
        systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
        timeout = if (name in AUDIT_TEST_TASKS || project.path == ":architecture") {
            Duration.ofMinutes(15)
        } else {
            Duration.ofMinutes(30)
        }
        // Gradle keeps a test's output in its report: the threads go to the build log too, where a CI job shows them.
        val hung = ConcurrentHashMap.newKeySet<String>()
        addTestOutputListener { test, output ->
            val name = "${test.className} > ${test.displayName}"
            if (output.message.contains(" will be interrupted.")) hung += name
            if (name in hung) logger.lifecycle(output.message.trimEnd())
        }
    }
}

// The Jackson 3 minors Wow's JSON is verified on, Boot's and springdoc's (the two its codecs' tests run on, above), and
// the modules it runs on, which Wow's own code links to: written into wow-spi, so that what checks an application's
// Jackson reads them from the wow-spi it runs: the plugins' `checkWowJackson`, and the host at start (#6657).
val JACKSON_MODULES = listOf(
    "tools.jackson.core:jackson-core",
    "tools.jackson.core:jackson-databind",
    "tools.jackson.module:jackson-module-kotlin",
)
project(":spi") {
    val versions = layout.buildDirectory.dir("generated/jackson-versions")
    val minors = provider {
        listOf(readBootJackson(), readSpringdocJackson()).map { it.split('.').take(2).joinToString(".") }.distinct()
    }
    val generate = tasks.register("generateJacksonVersions") {
        description = "Writes the Jackson minors Wow's JSON is verified on, and the modules it runs on, into wow-spi."
        inputs.property("minors", minors)
        inputs.property("modules", JACKSON_MODULES)
        outputs.dir(versions)
        doLast {
            val file = versions.get().file("META-INF/wow/jackson.properties").asFile
            file.parentFile.mkdirs()
            file.writeText(
                "# The Jackson 3 minors Wow's JSON is verified on, and the modules it runs on (#6657).\n" +
                    "minors=${minors.get().joinToString(",")}\n" +
                    "modules=${JACKSON_MODULES.joinToString(",")}\n",
            )
        }
    }
    val wowVersionDir = layout.buildDirectory.dir("generated/wow-version")
    val wowVersion = project.version.toString()
    val generateWowVersion = tasks.register("generateWowVersion") {
        description = "Writes Wow's own version into wow-spi so flattened jars do not read the application's manifest."
        inputs.property("version", wowVersion)
        outputs.dir(wowVersionDir)
        doLast {
            val file = wowVersionDir.get().file("META-INF/wow/version.properties").asFile
            file.parentFile.mkdirs()
            file.writeText("# The version of Wow this wow-spi module belongs to (#10495).\nversion=$wowVersion\n")
        }
    }
    extensions.getByType<SourceSetContainer>().named(SourceSet.MAIN_SOURCE_SET_NAME) {
        resources.srcDir(generate)
        resources.srcDir(generateWowVersion)
    }
}

tasks.register("allLocalTest") {
    description = "Runs all local-safe tests."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    dependsOn(localTestProjects.map { it.tasks.named("test") })
    dependsOn(auditTests.keys.map { it.tasks.named(AUDIT_TEST) })
}

// The root `check` (`./gradlew :check`, CI's check job): `check` of every module compiles it and runs its unit tests
// (`:architecture:test` holds the dependency rules); detekt covers the same modules. The ABI of the published modules
// is checked from the API freeze at the M7 exit (D88, D147, D216): `checkKotlinAbi` of `abiProjects` against their
// `api/<module>.api`. `./gradlew check` also runs it, with the `check` of the projects outside `moduleProjects`.
tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) {
    dependsOn(checkShardProjects.map { it.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) })
    dependsOn(checkShardProjects.map { it.tasks.named("detekt") })
    dependsOn(abiProjects.filter { it in checkShardProjects }.map { it.tasks.named("checkKotlinAbi") })
}

// Container-backed (Docker/Testcontainers). The spikes' suites skip themselves unless their flags are set.
tasks.register(WowTestLayer.INTEGRATION.taskName) {
    description = "Runs the container-backed integration tests of the modules."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    dependsOn(integrationShardProjects.map { it.tasks.named(WowTestLayer.INTEGRATION.taskName) })
}

// Signatures: a release signs in CI with the key in SIGNING_*; elsewhere the signing.* properties of
// ~/.gradle/gradle.properties sign. A publication requires them with `-Pwow.publication.signed=true` (the
// release's preflight). Without it, `publicationCheck` signs the publications with a throwaway key it generates
// (GnuPG, in a home of its own), so a pull request, which has no key, checks the signatures a release publishes too.
val requireSignatures = providers.gradleProperty("wow.publication.signed").orNull.toBoolean()
val publicationProjects = releaseProjects + dependenciesProject
// A deploy job holds and publishes what a release publishes, no project more and none less, and loads no Wow Gradle plugin.
if (prebuiltPublication) {
    check(gradle.includedBuilds.isEmpty()) {
        "A prebuilt publication includes no other build, but this one includes ${gradle.includedBuilds.map { it.name }}"
    }
    val heldProjects = subprojects - prebuiltPlaceholderProjects
    check(heldProjects == publicationProjects) {
        "A prebuilt publication holds exactly the projects a release publishes, but settings.gradle.kts adds " +
            "${(heldProjects - publicationProjects).map { it.path }} and leaves out " +
            "${(publicationProjects - heldProjects).map { it.path }}"
    }
    check(publishProjects == publicationProjects) {
        "A prebuilt publication publishes exactly the projects a release publishes, but publishProjects adds " +
            "${(publishProjects - publicationProjects).map { it.path }} and leaves out " +
            "${(publicationProjects - publishProjects).map { it.path }}"
    }
}

// A GnuPG home of its own (a short temporary path: gpg-agent's socket lives in it), so no check touches a keyring.
class GnupgHome {
    val directory: File = Files.createTempDirectory("wow-gnupg").toFile()
    private val closed = AtomicBoolean(false)

    fun gpg(vararg args: String, stdin: String? = null) =
        runProcess(listOf("gpg", "--homedir", directory.path, "--batch", "--quiet") + args, stdin)

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { runProcess(listOf("gpgconf", "--homedir", directory.path, "--kill", "gpg-agent")) }
        directory.deleteRecursively()
    }

    companion object {
        fun runProcess(command: List<String>, stdin: String? = null): String {
            val errors = File.createTempFile("wow-process", ".log")
            try {
                val process = try {
                    ProcessBuilder(command).redirectError(errors).start()
                } catch (e: IOException) {
                    throw GradleException("Cannot run ${command.first()}: ${e.message}", e)
                }
                process.outputStream.use { input -> stdin?.let { input.write(it.toByteArray()) } }
                val output = process.inputStream.bufferedReader().readText()
                if (process.waitFor() != 0) {
                    throw GradleException("${command.joinToString(" ")} failed:\n${errors.readText()}")
                }
                return output
            } finally {
                errors.delete()
            }
        }
    }
}

fun runProcess(command: List<String>, stdin: String? = null): String = GnupgHome.runProcess(command, stdin)

// Managed as a Gradle BuildService so gpg-agent and the temporary GnuPG directory are always cleaned up on build
// finish, even when configuration or an earlier task fails before publicationCheck runs.
abstract class ThrowawaySigningService : BuildService<BuildServiceParameters.None>, AutoCloseable {
    val home: GnupgHome = GnupgHome()
    val secretKey: String = try {
        val unprotected = arrayOf("--pinentry-mode", "loopback", "--passphrase", "")
        home.gpg(*unprotected, "--quick-gen-key", "Wow publicationCheck (throwaway)", "rsa3072", "sign", "1d")
        home.gpg(*unprotected, "--armor", "--export-secret-keys")
    } catch (e: Throwable) {
        home.close()
        throw e
    }

    override fun close() {
        home.close()
    }
}

val publicationCheckRequested =
    gradle.startParameter.taskNames.any { it.substringAfterLast(':') == "publicationCheck" }
val throwawaySigningService: Provider<ThrowawaySigningService>? =
    if (publicationCheckRequested && !requireSignatures) {
        gradle.sharedServices.registerIfAbsent("wowThrowawaySigning", ThrowawaySigningService::class.java) {}
    } else {
        null
    }

configure(publishProjects) {
    val isBom = bomProjects.contains(this)
    // java-gradle-plugin creates the plugin's publications itself: `pluginMaven` (the jar) and the plugin marker
    // (`me.ahoo.wow:me.ahoo.wow.gradle.plugin`, which resolves `plugins { id("me.ahoo.wow") }` from Maven Central).
    val isGradlePlugin = path == ":gradle-plugin"
    apply<MavenPublishPlugin>()
    apply<SigningPlugin>()
    configure<PublishingExtension> {
        repositories {
            maven {
                name = "projectBuildRepo"
                url = uri(layout.buildDirectory.dir("repos"))
            }
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/Ahoo-Wang/Wow")
                credentials {
                    username = System.getenv("GITHUB_ACTOR")
                    password = System.getenv("GITHUB_TOKEN")
                }
            }
            val linyiUrl = providers.gradleProperty("linyiPackageReleaseUrl").orNull?.takeIf { it.isNotBlank() }
            if (linyiUrl != null) {
                maven {
                    name = "LinYiPackages"
                    url = uri(linyiUrl)
                    credentials {
                        username = providers.gradleProperty("linyiPackageUsername").orNull
                        password = providers.gradleProperty("linyiPackagePwd").orNull
                    }
                }
            }
        }
        publications {
            if (!isGradlePlugin) {
                val publishName = if (isBom) "mavenBom" else "mavenLibrary"
                val publishComponentName = if (isBom) "javaPlatform" else "java"
                create<MavenPublication>(publishName) {
                    from(components[publishComponentName])
                }
            }
            withType<MavenPublication>().configureEach {
                // The plugin marker's coordinates are the plugin id's; every other publication is the module's artifact.
                if (name in setOf("mavenBom", "mavenLibrary", "pluginMaven")) {
                    artifactId = project.artifactName()
                }
                // A library's POM and module metadata name the versions the build resolved (D287): the build's
                // platform is not published, and the slim :wow-dependencies does not manage every library.
                if (name in setOf("mavenLibrary", "pluginMaven")) {
                    versionMapping {
                        allVariants {
                            fromResolutionResult()
                        }
                    }
                }
                pom {
                    name.set(rootProject.name)
                    description.set(getPropertyOf("description"))
                    url.set(getPropertyOf("website"))
                    issueManagement {
                        system.set("GitHub")
                        url.set(getPropertyOf("issues"))
                    }
                    scm {
                        url.set(getPropertyOf("website"))
                        connection.set(getPropertyOf("vcs"))
                    }
                    licenses {
                        license {
                            name.set(getPropertyOf("license_name"))
                            url.set(getPropertyOf("license_url"))
                            distribution.set("repo")
                        }
                    }
                    developers {
                        developer {
                            id.set("ahoo-wang")
                            name.set("ahoo wang")
                            organization {
                                url.set(getPropertyOf("website"))
                            }
                        }
                    }
                }
            }
        }
    }
    configure<SigningExtension> {
        val releasePublication = project in publicationProjects
        if (releasePublication && throwawaySigningService != null) {
            useInMemoryPgpKeys(throwawaySigningService.get().secretKey, "")
        } else if (isInCI) {
            val signingKeyId = System.getenv("SIGNING_KEYID")
            val signingKey = System.getenv("SIGNING_SECRETKEY")
            val signingPassword = System.getenv("SIGNING_PASSWORD")
            useInMemoryPgpKeys(signingKeyId, signingKey, signingPassword)
        }
        // A signature artifact of a publication is published only while its Sign task is required or has a signatory
        // (the signing plugin's `shouldBePublished`). The deploy jobs (`-Pwow.publication.prebuilt=true`) have no key
        // and leave the Sign tasks out (settings.gradle.kts), so they require the signatures: the publications then
        // upload the `.asc` files the preflight made beside the files it signed, and a missing one fails the publish.
        if (releasePublication) {
            isRequired = requireSignatures || throwawaySigningService != null || prebuiltPublication
        }
        sign(extensions.getByType(PublishingExtension::class).publications)
    }
    if (throwawaySigningService != null && project in publicationProjects) {
        tasks.withType<Sign>().configureEach {
            usesService(throwawaySigningService)
        }
    }
}

// A module's test fixtures (`:runtime`'s, say) are for Wow's own modules and stay unpublished: the published TCKs are
// `:tck`, `:query-tck` and `:tck-containers`. `java-test-fixtures` would add them to the `java` component, so the release
// would build and ship a `-test-fixtures` jar.
configure(releaseProjects) {
    pluginManager.withPlugin("java-test-fixtures") {
        val java = components["java"] as AdhocComponentWithVariants
        listOf("testFixturesApiElements", "testFixturesRuntimeElements").forEach {
            java.withVariantsFromConfiguration(configurations[it]) { skip() }
        }
    }
}

// The release rehearsal of the publications (R.1): `./gradlew publicationCheck` builds and
// signs every release module and :wow-dependencies as the release's preflight does (with the release key and
// `-Pwow.publication.signed=true` there, with a throwaway key elsewhere, see Signatures), publishes them into
// build/publication-check/repo, then checks that each library has its jar, sources and javadoc jars, POM and
// Gradle module metadata, each with its signature; that every POM carries what Maven Central requires; that no
// published POM depends on a Wow module the release leaves out, or on another version; that the BOM constrains
// exactly the published libraries; and that nothing else was published.
//
// A release's deploy jobs (package-deploy.yml) publish again with `-Pwow.publication.prebuilt=true`
// (settings.gradle.kts): they upload the files the preflight's run of this check built and signed, and leave out every
// task that makes one. The check walks this build's task graph the way that exclusion does, from each publish task
// (any repository's publish depends on the same tasks: `publishToSonatype`'s and the GitHub Packages publish's too),
// and requires that only publish tasks remain: a published variant whose files the left-out tasks do not make (as
// `:query`'s test fixtures did, compiled against the left-out `jar`) would be rebuilt there, or fail as 10.0.0-alpha.1's
// deploy jobs did, so it fails here first. Then it runs that publish: a Gradle build of its own, as the deploy jobs run
// it (`-Pwow.publication.prebuilt=true`, CI set, no SIGNING_* key), into build/publication-check/deploy, and
// requires that it uploads exactly the files this build published, byte for byte, and that every signature verifies.
// 10.0.0-alpha.2's deploy jobs uploaded no signature at all, which Maven Central refused.
val publicationCheckRepository: Provider<Directory> = layout.buildDirectory.dir("publication-check/repo")
val deployCheckRepository: Provider<Directory> = layout.buildDirectory.dir("publication-check/deploy")
val cleanPublicationCheck = tasks.register<Delete>("cleanPublicationCheck") {
    delete(publicationCheckRepository, deployCheckRepository)
}
configure(publicationProjects) {
    configure<PublishingExtension> {
        repositories {
            maven {
                name = "publicationCheck"
                url = uri(publicationCheckRepository)
            }
            maven {
                name = "deployCheck"
                url = uri(deployCheckRepository)
            }
        }
    }
    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name.endsWith("ToPublicationCheckRepository")) mustRunAfter(cleanPublicationCheck)
    }
}
@Suppress("UNCHECKED_CAST")
val prebuiltPublicationTasks = gradle.extensions.extraProperties["wowPublicationPrebuiltTasks"] as List<String>
val deployGraphProblems = mutableListOf<String>()
tasks.register("publicationCheck") {
    description = "Publishes the release modules into a scratch repository and checks what a release would ship."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    val publishTasks = publicationProjects.map {
        it.tasks.named("publishAllPublicationsToPublicationCheckRepository")
    }
    dependsOn(cleanPublicationCheck)
    dependsOn(publishTasks)
    val repository = publicationCheckRepository.get().asFile
    // The deploy jobs' graph: the publish tasks' dependencies, minus the left-out tasks and what only they need.
    gradle.taskGraph.whenReady {
        if (!hasTask(this@register)) return@whenReady
        val graph = this
        val deployed = mutableSetOf<Task>()
        fun visit(task: Task) {
            if (task.name in prebuiltPublicationTasks || !deployed.add(task)) return
            graph.getDependencies(task).forEach(::visit)
        }
        allTasks.filter { it is PublishToMavenRepository && it.name.endsWith("ToPublicationCheckRepository") }
            .forEach(::visit)
        deployed.filter { it !is PublishToMavenRepository && !it.name.startsWith("publishAllPublicationsTo") }
            .map { it.path }.sorted()
            .forEach { deployGraphProblems += "$it: a deploy job (-Pwow.publication.prebuilt=true) would run it" }
    }
    val groupId = project.group.toString()
    val releaseVersion = project.version.toString()
    val libraries = publicationProjects.filter { it !in bomProjects }.map { it.artifactName() }.toSortedSet()
    val apis = publicationProjects.filter { it.pluginManager.hasPlugin("me.ahoo.wow.api") }.map { it.artifactName() }
    val platforms = publicationProjects.filter { it in bomProjects }.map { it.artifactName() }.toSortedSet()
    val bomArtifactId = bomProject.artifactName()
    val bomConstrained = bomConstrainedProjects.map { it.artifactName() }.toSortedSet()
    // D287: a published module imports the slim :wow-dependencies, and the host the Spring Boot BOM too; no other
    // platform (the build's test and lint platforms above all) reaches a POM.
    val dependenciesArtifactId = dependenciesProject.artifactName()
    val contractArtifactIds = coreContractProjects.map { it.artifactName() }.toSortedSet()
    val apiPluginArtifactIds = publicationProjects.filter { it.pluginManager.hasPlugin("me.ahoo.wow.api") }
        .map { it.artifactName() }.toSortedSet()
    val coroutinesBom = "org.jetbrains.kotlinx:kotlinx-coroutines-bom"
    val hostArtifactId = project(":spring-boot").artifactName()
    val springBootBom = "org.springframework.boot:spring-boot-dependencies"
    val deployRepository = deployCheckRepository.get().asFile
    val rootDirectory = rootDir
    val offline = gradle.startParameter.isOffline
    val throwawaySigning = throwawaySigningService
    if (throwawaySigning != null) {
        usesService(throwawaySigning)
    }
    // The release key, to verify its signatures with, from where this build's signatory takes it.
    val releaseKey = if (isInCI) {
        System.getenv("SIGNING_SECRETKEY")
    } else {
        providers.gradleProperty("signing.secretKeyRingFile").orNull
    }
    val releaseKeyPassword = if (isInCI) {
        System.getenv("SIGNING_PASSWORD")
    } else {
        providers.gradleProperty("signing.password").orNull
    }
    // The markers java-gradle-plugin publishes beside wow-gradle-plugin, one per plugin id (D363 ①), each under the
    // group of its id: `me.ahoo.wow.api:me.ahoo.wow.api.gradle.plugin`, in the directory `api` of the group's.
    val pluginIds = listOf("me.ahoo.wow", "me.ahoo.wow.api", "me.ahoo.wow.service")
    val pluginMarkers = pluginIds.associate { id ->
        val directory = "${id.removePrefix(groupId).replace('.', '/')}/$id.gradle.plugin".removePrefix("/")
        directory to "$id.gradle.plugin"
    }
    doLast {
        val problems = mutableListOf<String>()
        val groupDir = File(repository, groupId.replace('.', '/'))
        // The directory of [artifactId] under the group's: a plugin marker's under its id's group.
        fun dirOf(artifactId: String) = pluginMarkers.entries.firstOrNull { it.value == artifactId }?.key ?: artifactId
        fun file(artifactId: String, suffix: String) =
            File(groupDir, "${dirOf(artifactId)}/$releaseVersion/$artifactId-$releaseVersion$suffix")
        fun requireFiles(artifactId: String, suffixes: List<String>) {
            suffixes.flatMap { listOf(it, "$it.asc") }.forEach { suffix ->
                if (!file(artifactId, suffix).isFile) problems += "$artifactId: no $artifactId-$releaseVersion$suffix"
            }
        }
        // An api module's contract is its feature, the jars of classifiers contract and contract-sources (D435).
        val suffixes = libraries.associateWith { listOf(".jar", "-sources.jar", "-javadoc.jar", ".pom", ".module") +
            (if (it in apis) listOf("-contract.jar", "-contract-sources.jar") else emptyList()) } +
            platforms.associateWith { listOf(".pom", ".module") } + pluginMarkers.values.associateWith { listOf(".pom") }
        suffixes.forEach { (artifactId, expected) -> requireFiles(artifactId, expected) }
        // Nothing else: no further classifier (a `-test-fixtures` jar), only these files, their signatures and checksums.
        val checksums = listOf("", ".md5", ".sha1", ".sha256", ".sha512")
        fun allowedFiles(artifactId: String, suffixes: List<String>) = suffixes
            .flatMap { listOf(it, "$it.asc") }
            .flatMap { suffix -> checksums.map { "$artifactId-$releaseVersion$suffix$it" } }
        suffixes.mapValues { (artifactId, expected) -> allowedFiles(artifactId, expected) }.forEach { (artifactId, allowed) ->
            File(groupDir, "${dirOf(artifactId)}/$releaseVersion").listFiles().orEmpty().map { it.name }
                .filter { it !in allowed }.sorted()
                .forEach { problems += "$artifactId: publishes $it, which a release does not ship" }
        }
        problems += deployGraphProblems

        // The deploy jobs' publish, run as package-deploy.yml runs it: a build of its own, with the prebuilt files,
        // CI set and no SIGNING_* key (github-deploy and central-deploy have none).
        val deploy = ProcessBuilder(
            listOf(
                File(rootDirectory, "gradlew").path, "--no-daemon", "--quiet",
                "-Pwow.publication.prebuilt=true", "-Pversion=$releaseVersion",
                "publishAllPublicationsToDeployCheckRepository",
            ) + listOfNotNull("--offline".takeIf { offline }),
        ).directory(rootDirectory).inheritIO()
        deploy.environment().keys.removeAll { it.startsWith("SIGNING_") }
        deploy.environment()["CI"] = "true"
        if (deploy.start().waitFor() != 0) {
            problems += "the deploy jobs' publish (-Pwow.publication.prebuilt=true) failed: see its output above"
        }
        fun repositoryFiles(root: File) = root.walkTopDown()
            .filter { it.isFile && !it.name.startsWith("maven-metadata") }
            .associateBy { it.relativeTo(root).invariantSeparatorsPath }
        val built = repositoryFiles(repository)
        val uploaded = repositoryFiles(deployRepository)
        (built.keys - uploaded.keys).sorted()
            .forEach { problems += "$it: built and signed here, but a deploy job would not upload it" }
        (uploaded.keys - built.keys).sorted()
            .forEach { problems += "$it: a deploy job would upload it, but this build did not publish it" }
        built.keys.intersect(uploaded.keys).sorted()
            .filter { !built.getValue(it).readBytes().contentEquals(uploaded.getValue(it).readBytes()) }
            .forEach { problems += "$it: a deploy job would upload other bytes than this build published" }

        // Every signature a deploy job uploads verifies against the key this build signed with.
        val ownedVerifying = if (throwawaySigning == null) {
            releaseKey?.let { key ->
                GnupgHome().apply {
                    val keyFile = File(key).takeIf { it.isFile } ?: File(directory, "key.asc").apply { writeText(key) }
                    gpg(
                        "--pinentry-mode", "loopback", "--passphrase-fd", "0", "--import", keyFile.path,
                        stdin = releaseKeyPassword.orEmpty(),
                    )
                }
            }
        } else {
            null
        }
        val verifying = throwawaySigning?.get()?.home ?: ownedVerifying
        try {
            val signatures = uploaded.filterKeys { it.endsWith(".asc") }.toSortedMap()
            if (verifying == null) {
                problems += "no key to verify the signatures with (SIGNING_SECRETKEY or signing.secretKeyRingFile)"
            }
            signatures.forEach { (path, signature) ->
                val signed = File(signature.path.removeSuffix(".asc"))
                verifying?.runCatching { gpg("--verify", signature.path, signed.path) }?.onFailure {
                    problems += "$path: does not verify: ${it.message.orEmpty().trim().lines().last()}"
                }
            }
        } finally {
            ownedVerifying?.close()
        }

        // A marker of another group is a directory of the group's, `api` or `service`.
        val expected = (libraries + platforms + pluginMarkers.keys.map { it.substringBefore('/') }).toSortedSet()
        val published = groupDir.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.toSortedSet()
        (published - expected).forEach { problems += "$it: published, but not a release module" }

        val documents = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        fun Element.children(tag: String): List<Element> =
            (0 until childNodes.length).map(childNodes::item).filterIsInstance<Element>().filter { it.tagName == tag }
        fun Element.text(tag: String): String? = children(tag).firstOrNull()?.textContent?.trim()
        fun Element?.dependencies(): List<Element> =
            this?.children("dependencies")?.flatMap { it.children("dependency") }.orEmpty()
        expected.intersect(published).forEach { artifactId ->
            val pomFile = file(artifactId, ".pom")
            if (!pomFile.isFile) return@forEach
            val pom = documents.parse(pomFile).documentElement
            listOf("name", "description", "url").filter { pom.text(it).isNullOrEmpty() }
                .forEach { problems += "$artifactId: the POM has no <$it>" }
            listOf("licenses", "developers", "scm").filter { pom.children(it).isEmpty() }
                .forEach { problems += "$artifactId: the POM has no <$it>" }
            val managed = pom.children("dependencyManagement").firstOrNull().dependencies()
            (pom.dependencies() + managed).filter { it.text("groupId") == groupId }.forEach { dependency ->
                val dependencyId = dependency.text("artifactId")
                val dependencyVersion = dependency.text("version")
                if (dependencyId !in expected) {
                    problems += "$artifactId: depends on $groupId:$dependencyId, which the release does not publish"
                }
                if (dependencyVersion != releaseVersion) {
                    problems += "$artifactId: depends on $groupId:$dependencyId:$dependencyVersion, not $releaseVersion"
                }
            }
            // A contract module imports the coroutines BOM at most, not even :wow-dependencies (G8).
            val contract = artifactId in contractArtifactIds
            val imports = managed.filter { it.text("scope") == "import" }
                .map { "${it.text("groupId")}:${it.text("artifactId")}" }
                .filterNot { !contract && it == "$groupId:$dependenciesArtifactId" }
                .toSortedSet()
            val allowedImports = when (artifactId) {
                hostArtifactId -> setOf(springBootBom)
                dependenciesArtifactId -> setOf(coroutinesBom)
                in contractArtifactIds -> setOf(coroutinesBom)
                // A published api module applies `me.ahoo.wow.api`, which imports wow-bom of its version, as it does
                // in a user's api module (D363 ④).
                in apiPluginArtifactIds -> setOf("$groupId:${bomProject.artifactName()}")
                else -> emptySet()
            }
            val metadata = file(artifactId, ".module")
            if (contract && metadata.isFile && "\"module\": \"$dependenciesArtifactId\"" in metadata.readText()) {
                problems += "$artifactId: its module metadata depends on the platform $dependenciesArtifactId (G8)"
            }
            if (!allowedImports.containsAll(imports)) {
                problems += "$artifactId: imports the platforms ${imports - allowedImports}, beyond $allowedImports"
            }
            pom.dependencies().filter { it.text("version").isNullOrEmpty() }.forEach { dependency ->
                problems += "$artifactId: depends on ${dependency.text("groupId")}:${dependency.text("artifactId")} " +
                    "without a version"
            }
            if (artifactId == bomArtifactId) {
                val constrained = managed.mapNotNull { it.text("artifactId") }.toSortedSet()
                if (constrained != bomConstrained) {
                    problems += "$artifactId: constrains $constrained, not the published libraries $bomConstrained"
                }
            }
        }
        check(problems.isEmpty()) {
            "The publications of $releaseVersion are not ready to release:\n" + problems.joinToString("\n")
        }
        logger.lifecycle("Checked the publications of $releaseVersion in $repository: ${expected.joinToString()}")
    }
}

// The consumer of a release (D363, G10): the three-module layout of the docs (test/publication-consumer, whose module
// build files are the samples of start/existing-project.md), built against
// what `publicationCheck` published into its scratch repository, as a user's build resolves a release from Maven
// Central: the plugins by their markers, the modules and the BOM by their coordinates. It records the service's
// baseline, builds and checks it with the configuration cache, builds it again from that cache, and checks that the
// api module's contract jar carries the contract and the service's Manifest holds the context. Then, when a release
// publishes api modules of Wow's own (none now: the platform's stay unpublished),
// test/publication-consumer/contracts resolves the feature contract of each by its coordinates, with no Wow plugin: an
// api module published under another name than its project's offered no capability of that name (10.0.0-beta.8).
tasks.register("publicationConsumerCheck") {
    description = "Builds the documented three-module layout against the release publicationCheck published."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    dependsOn("publicationCheck")
    val fixture = layout.projectDirectory.dir("test/publication-consumer").asFile
    val consumer = layout.buildDirectory.dir("publication-check/consumer").get().asFile
    val gradlew = rootDir.resolve("gradlew").path
    val apis = publicationProjects.filter { it.pluginManager.hasPlugin("me.ahoo.wow.api") }.map { it.artifactName() }
    val group = project.group.toString()
    val consumerKotlin = providers.gradleProperty("wow.consumer.kotlin").orElse(libs.versions.kotlin.asProvider()).get()
    val properties = listOf(
        "-Pwow.consumer.repository=${publicationCheckRepository.get().asFile.toURI()}",
        "-Pwow.consumer.version=$version",
        "-Pwow.consumer.kotlin=$consumerKotlin",
    )
    inputs.dir(fixture).withPropertyName("fixture")
    doLast {
        consumer.deleteRecursively()
        fixture.copyRecursively(consumer)
        fun gradle(vararg tasks: String): String = runProcess(
            listOf(gradlew, "-p", consumer.path, "--no-daemon", "--configuration-cache", "--stacktrace") +
                properties + tasks,
        )
        gradle("updateWowManifestBaseline")
        gradle("build")
        val again = gradle("build")
        if ("Configuration cache entry reused" !in again) {
            throw GradleException("The consumer's second build did not reuse its configuration cache:\n$again")
        }
        val apiJar = consumer.resolve("catalog-api/build/libs").listFiles().orEmpty()
            .single { it.name.endsWith("-contract.jar") }
        ZipFile(apiJar).use {
            if (it.getEntry("META-INF/wow/contract.json") == null) {
                throw GradleException("${apiJar.name} carries no META-INF/wow/contract.json")
            }
        }
        val manifest = consumer.resolve("catalog-server/build/wow/manifest.json").readText()
        if ("\"catalog\"" !in manifest) throw GradleException("The consumer's Manifest holds no context catalog")
        // Wow's own api modules' contracts, by their feature, as an outside build asks: `<group>:<artifactId>-contract`.
        // With none published there is nothing to ask for: an empty `wow.consumer.apis` would name an artifact "".
        if (apis.isNotEmpty()) {
            val asked = apis.map { "$group:$it-contract" }
            val contracts = try {
                runProcess(
                    listOf(gradlew, "-p", consumer.resolve("contracts").path, "--no-daemon", "-q") + properties +
                        listOf("-Pwow.consumer.apis=${apis.joinToString(",")}", "contracts"),
                )
            } catch (e: GradleException) {
                // Gradle's refusal lists the capabilities each variant offers.
                throw GradleException("Resolving the feature contract by coordinates asks for $asked:\n${e.message}", e)
            }.lines().single { it.startsWith("CONTRACTS=") }.removePrefix("CONTRACTS=").split(',')
            val missing = apis.map { "$it-$version-contract.jar" } - contracts.toSet()
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "Resolving the feature contract by coordinates asks for $asked, and gave $contracts",
                )
            }
        } else {
            logger.lifecycle("Skipped feature-contract coordinate check: no release module applies me.ahoo.wow.api.")
        }
    }
}

// The JVM ABI of every published library but :migrate-data and :manifest-tools (`abiProjects`) is kept in its
// `api/<module>.api`; `check` and `:check` run `checkKotlinAbi` against it, so a public signature cannot change
// unnoticed (D216). `./gradlew updateKotlinAbi` rewrites the dumps; read what it changed before committing it. A
// removed or changed line takes the `breaking-change` label (`.github/scripts/breaking-label.mjs`), and what each API
// level promises from 10.0.0 on is in `documentation/docs/en/reference/api-levels.md`.
configure(abiProjects) {
    configure<KotlinJvmProjectExtension> {
        @OptIn(ExperimentalAbiValidation::class)
        abiValidation {
            // Declarations Wow's own modules share but promise nothing about (see its KDoc). Known gap (KGP 2.4.21):
            // a class whose `@InternalWowApi` primary constructor takes a value class (`kotlin.time.Duration`) and has
            // default arguments keeps its synthetic default-argument constructor
            // (`<init>(…, I, DefaultConstructorMarker)`) in the dump, since only the constructor itself carries the
            // annotation (WaitPlan and the *Options, D216 F.5). Those lines are accepted; Wow's users never call them.
            filters.exclude.annotatedWith.add("me.ahoo.wow.api.annotation.InternalWowApi")
        }
    }
}

nexusPublishing {
    this.repositories {
        sonatype {
            nexusUrl.set(uri("https://ossrh-staging-api.central.sonatype.com/service/local/"))
            username.set(System.getenv("SONATYPE_USERNAME"))
            password.set(System.getenv("SONATYPE_PASSWORD"))
        }
    }
}

fun getPropertyOf(name: String) = project.properties[name]?.toString()

dependencies {
    libraryProjects.forEach {
        dokka(it)
    }
}

dokka {
    moduleName.set("Wow")
    dokkaPublications.html {
        suppressInheritedMembers.set(true)
        failOnWarning.set(true)
    }
    pluginsConfiguration.html {
        homepageLink.set(getPropertyOf("website")!!)
        customAssets.from("documentation/docs/public/images/logo.svg")
        footerMessage.set(getPropertyOf("website")!!)
    }
}

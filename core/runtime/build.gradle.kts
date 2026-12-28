// The test fixtures: the in-process cluster channel the tests of Wow's modules run nodes over (LoopbackClusterChannel).
plugins {
    `java-test-fixtures`
}

description = "Wow Runtime: gateway, router, cluster channel, executor, subscriptions, waits and lifecycle"

dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    // TenantScopePathsTest: one command decides its tenant and scope alike through the gateway and the test DSL.
    testImplementation(project(":test-dsl"))
    // ContractWaitHopsTest: every hop the contract generator names for a context is one its own node and a peer accept.
    testImplementation(project(":manifest-tools"))
    // The version matrix (#7611) on the frame every matrix shares.
    testImplementation(project(":test-matrix"))
    api(project(":kernel"))
    // The Manifest the node is built from: its contexts, routes and contracts (decision D231 ③: the kernel does not
    // bring it).
    api(project(":manifest"))
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("io.github.oshai:kotlin-logging-jvm")
}

dependencies {
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
}

// Most :runtime unit tests coordinate in-process coroutines and wait rather than saturate CPU. Preserve the root
// build's default fork count (CPUs/2, capped by wow.test.maxParallelForks) when unset, and allow runners to raise
// concurrency up to one fork per CPU via -Pwow.runtime.test.maxParallelForks or WOW_RUNTIME_TEST_MAX_PARALLEL_FORKS.
val requestedRuntimeTestForks = providers.gradleProperty("wow.runtime.test.maxParallelForks").orNull?.toIntOrNull()
    ?: providers.environmentVariable("WOW_RUNTIME_TEST_MAX_PARALLEL_FORKS").orNull?.toIntOrNull()

// ChartGracePeriodTest reads the wow-service chart's shutdown values and the grace periods its unit tests assert;
// ProtocolSamplesTest holds the wire protocols reference pages to every wire class's fields and Kafka headers.
tasks.named<Test>("test") {
    inputs.files(
        rootProject.fileTree("deploy/helm/wow-service") { include("values.yaml", "tests/deployment_test.yaml") },
    ).withPropertyName("chartGracePeriods").withPathSensitivity(PathSensitivity.RELATIVE)
}
tasks.withType<Test>().configureEach {
    if (requestedRuntimeTestForks != null && (name == "test" || name == "testOnSpringdocJackson")) {
        maxParallelForks = requestedRuntimeTestForks.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
    }
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/protocols.md") })
        .withPropertyName("protocolsReference").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    inputs.files(
        rootProject.files(
            "core/spi/src/test/resources/protocols/partitioner-golden.json",
            "backends/postgres/src/test/resources/frozen/postgres-ddl.sql",
            "backends/postgres/src/test/resources/frozen/postgres-rows.json",
            "backends/mongo/src/test/resources/frozen/mongo-documents.json",
            "backends/mongo/src/test/resources/frozen/mongo-indexes.json",
        ),
    ).withPropertyName("protocolFrozenSamples").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("gradle.properties"))
        .withPropertyName("projectVersion").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(rootDir.toPath()).toString())
}

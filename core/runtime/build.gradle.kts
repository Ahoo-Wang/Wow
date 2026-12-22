import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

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

// A test that hangs fails by itself and says where (#10317), instead of holding `:check` until the CI job is cancelled,
// which may keep no log. JUnit fails a test or lifecycle method that runs past five minutes (the slowest takes one) and
// prints the stacks of the platform threads before it interrupts the one it timed out; the test runs in a thread of its
// own, so one that ignores the interrupt is left behind and the next tests run. JUnit does not bound a dynamic test:
// `boundedTest` does. The task's own timeout ends what neither bounds, before the CI job's limit. Both suites have them,
// `test` and the one on springdoc's Jackson; a debugger turns JUnit's off.
tasks.withType<Test>().configureEach {
    systemProperty("junit.jupiter.execution.timeout.default", "5 m")
    systemProperty("junit.jupiter.execution.timeout.mode", "disabled_on_debug")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
    timeout = Duration.ofMinutes(30)
    // Gradle keeps a test's output in its report: the threads go to the build log too, where a CI job shows them.
    val hung = ConcurrentHashMap.newKeySet<String>()
    addTestOutputListener { test, output ->
        val name = "${test.className} > ${test.displayName}"
        if (output.message.contains(" will be interrupted.")) hung += name
        if (name in hung) logger.lifecycle(output.message.trimEnd())
    }
}

// ChartGracePeriodTest reads the wow-service chart's shutdown values and the grace periods its unit tests assert.
tasks.named<Test>("test") {
    inputs.files(
        rootProject.fileTree("deploy/helm/wow-service") { include("values.yaml", "tests/deployment_test.yaml") },
    ).withPropertyName("chartGracePeriods").withPathSensitivity(PathSensitivity.RELATIVE)
}

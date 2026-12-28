description = "Wow simulation: several writers' nodes over one log, on a seeded virtual-time scheduler, checked from their history"

// The simulation of several writers (#8447): its scheduler, the tape every choice of a run is drawn from, the shrinker
// of a failing tape, the history a run records, and ids that are the same in every run of a tape. Its nodes are the
// kernel and the runtime's executor and state cache; what lies outside a node (the log's timing, who holds a
// partition, the forward between nodes, the clocks) is faked, and each call into a fake draws its latency and its
// faults from the tape. Never published.
dependencies {
    api(project(":kernel"))
    api(project(":runtime"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    // The simulation's log is held to the event log's contract.
    testImplementation(project(":tck"))
}

// One seed (`-Pwow-test.sim.seed=<n>`), or random seeds for a while (`-Pwow-test.sim.budget=10m`), in place of the
// fixed list; `-Pwow-test.sim.shrink=false` reports failing seeds without shrinking them.
tasks.named<Test>("test") {
    listOf("wow-test.sim.seed", "wow-test.sim.budget", "wow-test.sim.shrink").forEach { name ->
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
    // A run's report (its history, its tape, its shrunk scenario) is written under the build directory.
    val reportsDir = layout.buildDirectory.dir("simulation").get().asFile
    systemProperty("wow-test.sim.reports", projectDir.toPath().relativize(reportsDir.toPath()).toString())
}

description = "Wow simulation: several writers' nodes on a seeded virtual-time scheduler, checked from their history"

// The simulation of several writers (#8447): its scheduler, the tape every choice of a run is drawn from, the shrinker
// of a failing tape, the history a run records, and ids that are the same in every run of a tape. The nodes it runs
// come with the kernel cluster. Never published.
dependencies {
    api(project(":api"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-test")
}

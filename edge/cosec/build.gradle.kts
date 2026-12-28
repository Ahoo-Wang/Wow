description = "Wow CoSec: the caller from CoSec's security context, and command authorization; experimental in 10.0: " +
    "it may change within 10.x until a 10.x minor release drops the marker"

dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    api(project(":http"))
    // CoSec itself is the host's: its WebFilter authorizes by path and method, and this module reads what it resolved.
    compileOnly(libs.cosec.webflux)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    testImplementation(libs.cosec.webflux)
    // CoSecTestBindings: the test kit's from CoSec 8.0.0-beta.5, no longer cosec-webflux's.
    testImplementation(libs.cosec.testkit)
    testImplementation("org.springframework:spring-test")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
}

// A service's updateWowManifestBaseline writes the baseline.json CoSecServiceRouteMapsTest reads (serviceManifests,
// below): order test after any baseline update named in the same invocation without triggering updates from test runs.
val baselineUpdates = provider {
    rootProject.subprojects.filter { "updateWowManifestBaseline" in it.tasks.names }
        .map { it.tasks.named("updateWowManifestBaseline") }
}

// CoSecServiceRouteMapsTest reads the route map of every service of the repository from its Manifest baseline.
tasks.named<Test>("test") {
    val root = rootDir
    inputs.files(
        fileTree(root) {
            include("**/manifest/baseline.json")
            exclude("**/build/**", "**/node_modules/**", ".claude/**", ".git/**", "**/.gradle/**", "**/.kotlin/**")
        },
    ).withPropertyName("serviceManifests").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(root.toPath()).toString())
    mustRunAfter(baselineUpdates)
}

description = "Wow CoSec: the caller from CoSec's security context, and command authorization; experimental in 10.0: " +
    "it may change within 10.x until a 10.x minor release drops the marker"

dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    // CoSecRelayedCallersTest: two nodes over in-memory topics, as the runtime's own relay rows run them.
    testImplementation(testFixtures(project(":runtime")))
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

// CoSecServiceRouteMapsTest reads the route map of every service of the repository from its Manifest baseline.
tasks.named<Test>("test") {
    val root = rootDir
    inputs.files(
        fileTree(root) {
            include("**/manifest/baseline.json")
            exclude("**/build/**", "**/node_modules/**", ".claude/**", ".git/**", ".gradle/**")
        },
    ).withPropertyName("serviceManifests").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("wow-test.repository.root", root.path)
}

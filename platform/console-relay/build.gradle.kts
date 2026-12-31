description = "Wow platform console relay: runtime /console-config.json and /view-store/** relay for console servers"

// Shared runtime console configuration (`GET /console-config.json`) and optional server-side `/view-store/**` relay
// used by the platform's console servers (`:ops-server` and `:analytics-catalog-server`, #9102). Never published.
dependencies {
    implementation("me.ahoo.wow:wow-spring-boot")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation("me.ahoo.wow:wow-test-spring-boot")
    // The generator of the configuration metadata of the console's own keys.
    testImplementation(testFixtures(project(":spring-boot")))
    integrationTestImplementation(sourceSets["test"].output)
}

tasks.named<Test>("test") {
    inputs.file(rootProject.file("edge/client/src/test/resources/same-origin-paths.json"))
        .withPropertyName("sameOriginPaths")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// The console relay's integration suite (ConsoleViewStoreRelayIntegrationTest) runs against the view store service of
// this build, in a JVM of its own, as the view store contract job runs it.
val viewStoreLib = rootDir.resolve("platform/view-store/view-store-server/build/install/view-store-server/lib")
tasks.named<Test>("integrationTest") {
    dependsOn(":view-store-server:installDist")
    inputs.dir(viewStoreLib).withPropertyName("viewStoreLib").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("test.view-store.lib", projectDir.toPath().relativize(viewStoreLib.toPath()).toString())
}

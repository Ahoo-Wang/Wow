description = "Wow Insights: thin data consumption portal hosting the SPA, federated dataset BFF, and view-store relay"

plugins {
    application
}

application {
    mainClass.set("me.ahoo.wow.analytics.insights.server.AnalyticsInsightsServerKt")
    // Silence JDK 25's restricted native-access warning from Netty (System::loadLibrary in unnamed module).
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// The Insights SPA, served as static resources from the distribution's ui/ folder
// (`spring.web.resources.static-locations`): `pnpm --filter wow-analytics-insights-console... build` first, or ui/ is empty.
distributions {
    main {
        contents {
            from(rootProject.file("platform/analytics/insights/console/dist")) {
                into("ui")
            }
        }
    }
}

dependencies {
    implementation(project(":console-relay"))
    implementation("me.ahoo.wow:wow-spring-boot")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.boot:spring-boot-health")
    implementation("org.springframework.boot:spring-boot-actuator-autoconfigure")
    implementation("me.ahoo.wow:wow-cosec")
    implementation(libs.cosec.spring.boot)
    implementation(libs.cosec.webflux)
    implementation("me.ahoo.wow:wow-observability")
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation("me.ahoo.wow:wow-test-spring-boot")
    testImplementation(testFixtures(project(":spring-boot")))
    testImplementation("org.springframework:spring-test")
}

tasks.named<Test>("test") {
    inputs.file(rootProject.file("edge/client/src/test/resources/same-origin-paths.json"))
        .withPropertyName("sameOriginPaths")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.named<JavaExec>("run") {
    systemProperty("spring.profiles.include", "dev")
}

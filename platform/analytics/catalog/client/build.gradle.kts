// The test fixtures: what becomes of a publication the node's datasets refuse or fail to follow, one table that this
// module's subscriber and the catalog's own watcher are both held to (PublicationConformance).
plugins {
    `java-test-fixtures`
}

description = "Wow analytics catalog client: a node subscribes to the datasets an analytics catalog publishes"

dependencies {
    testFixturesImplementation("org.junit.jupiter:junit-jupiter-api")
    testFixturesImplementation("me.ahoo.test:fluent-assert-core")
    api(project(":query"))
    // The node the subscription runs on, and the host's beans its auto-configuration is ordered after. The host knows
    // nothing of the catalog (#10485).
    implementation(project(":spring-boot"))
    implementation("io.github.oshai:kotlin-logging-jvm")
    // The subscription's health in Actuator, when the application has Spring Boot Actuator.
    compileOnly("org.springframework.boot:spring-boot-health")

    testImplementation("org.springframework.boot:spring-boot-health")
    testImplementation("org.springframework.boot:spring-boot-actuator-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-reactor-netty")
    testImplementation("org.springframework.boot:spring-boot-test")
    // MockEnvironment.
    testImplementation("org.springframework:spring-test")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    // The generator of this module's configuration metadata, and the host's check of the keys against it (D302).
    testImplementation(testFixtures(project(":spring-boot")))
    integrationTestImplementation(sourceSets["test"].output)
    // The warehouse the published datasets are read from, and its container.
    integrationTestImplementation(project(":clickhouse"))
    integrationTestImplementation(project(":tck-containers"))
}

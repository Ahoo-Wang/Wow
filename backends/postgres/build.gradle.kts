description = "Wow PostgreSQL: log, snapshots, query, checkpoints, leases, failure ledger and reservations on PostgreSQL"

dependencies {
    api(project(":spi"))
    // The snapshot query backend (decision D131).
    api(project(":query"))
    api("org.postgresql:postgresql")
    implementation("tools.jackson.core:jackson-databind")
    testImplementation(project(":query-tck"))
    // The test DSL classifies with the kernel's classification, the runtime's too, which takes this module's classifier.
    testImplementation(project(":test-dsl"))
    integrationTestImplementation(project(":tck"))
    integrationTestImplementation(project(":tck-containers"))
    integrationTestImplementation(project(":query-tck"))
    integrationTestImplementation("com.zaxxer:HikariCP")
}

// Spike H1 measures throughput only on demand: ./gradlew :postgres:integrationTest -Dwow-test.spike.h1=true
tasks.named<Test>("integrationTest") {
    systemProperty("wow-test.spike.h1", providers.systemProperty("wow-test.spike.h1").orElse("false").get())
    inputs.file(rootProject.file("gradle.properties"))
        .withPropertyName("projectVersion")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The query backend contract specs hold rounding declarations to the reference page (ReferenceRoundingTable).
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") })
        .withPropertyName("queryLanguageReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
}

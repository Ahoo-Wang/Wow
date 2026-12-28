description = "Wow MongoDB: log, snapshots, query, checkpoints, leases, failure ledger and reservations on MongoDB"

dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    api(project(":spi"))
    // The snapshot query backend (decision D131).
    api(project(":query"))
    // The log and the stores run on the sync driver and virtual threads, like wow-postgres (D27).
    api("org.mongodb:mongodb-driver-sync")
    implementation("tools.jackson.core:jackson-databind")
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation(project(":query-tck"))
    integrationTestImplementation(project(":tck"))
    // A kernel over the store's own log and reservations, as :postgres's tests reach it (#8436).
    integrationTestImplementation(project(":test-dsl"))
    integrationTestImplementation(project(":tck-containers"))
    integrationTestImplementation(project(":query-tck"))
}

val dialectGolden = rootProject.layout.projectDirectory.dir("compiler/manifest-tools/src/test/resources/dialect/golden")
tasks.named<Test>("test") {
    systemProperty(
        "wow-test.manifest-tools.dialect-golden",
        projectDir.toPath().relativize(dialectGolden.asFile.toPath()).toString(),
    )
    inputs.dir(dialectGolden)
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("dialectGolden")
}

// Spike H1 (MongoDB) measures throughput only on demand: ./gradlew :mongo:integrationTest -Dwow-test.spike.h1=true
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
    // A MongoDB cluster to run against in place of the single-member container:
    // test/mongo-cluster/cluster.sh test rs|sharded
    providers.systemProperty("wow-test.mongo.url").orNull?.let { systemProperty("wow-test.mongo.url", it) }
    providers.systemProperty("wow-test.mongo.container").orNull?.let { systemProperty("wow-test.mongo.container", it) }
}

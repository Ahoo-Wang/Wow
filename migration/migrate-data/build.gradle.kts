description = "Wow data migration: imports 9.x event streams into the V10 log and verifies them"

plugins {
    // The command-line entry point: ./gradlew :migrate-data:run --args="check --config <file>" (MigrateData.kt).
    application
}

application {
    mainClass.set("me.ahoo.wow.migrate.MigrateDataKt")
}

dependencies {
    implementation(project(":kernel"))
    // The V10 log the import writes to, on either first-class backend (decisions D11, D162, D177). The 9.x MongoDB
    // event store is read with the same sync driver :mongo builds on, by its storage format: no 9.x module (D85).
    implementation(project(":postgres"))
    implementation(project(":mongo"))
    // The PostgreSQL target's connection pool (version from the Spring Boot BOM): one connection per call would exhaust
    // the client's ports on a large log (R4-Q2c).
    implementation("com.zaxxer:HikariCP")
    // The node's own assembly of a service's Manifest from its modules' fragments (ManifestLoader), for a configuration
    // that names no manifests: the services' libs on the class path are all a Kubernetes Job copies in.
    implementation(project(":runtime"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    testImplementation(project(":manifest"))
    integrationTestImplementation(project(":tck-containers"))
    // The ops API's reading of the imported parked entries: ParkedOps over a subscription runtime.
    integrationTestImplementation(project(":runtime"))
    // The imported service and a peer of it as nodes, on one loopback cluster channel (X-38).
    integrationTestImplementation(testFixtures(project(":runtime")))
    // The 9.x example's fixtures and its V10 port, shared with the unit tests.
    integrationTestImplementation(sourceSets.test.get().output)
}

// Every declaration here is internal (finding R5.C-6): the CLI's arguments and configuration are the contract, not a
// JVM signature. The integration tests share the unit tests' fixtures, so they see the unit tests' internals too.
kotlin {
    target.compilations.named("integrationTest") {
        associateWith(target.compilations.getByName("test"))
    }
}

// A MongoDB cluster to run the 9.x source and the V10 target on in place of the single-member container, as the
// MongoDB backend's tests do, on a cluster fresh for the run (its databases have fixed names):
// test/mongo-cluster/cluster.sh up sharded, then
// ./gradlew :migrate-data:integrationTest -Dwow-test.mongo.url=$(test/mongo-cluster/cluster.sh url sharded)
tasks.named<Test>("integrationTest") {
    providers.systemProperty("wow-test.mongo.url").orNull?.let { systemProperty("wow-test.mongo.url", it) }
}

// DocumentationSamplesTest reads the Kubernetes recipe's configuration, migration map and Job manifest in
// deploy/migrate-data (#6984): declared, so a changed recipe runs it instead of reusing a cached result.
tasks.named<Test>("test") {
    inputs.files(
        rootProject.fileTree("deploy/migrate-data") {
            include("migrate-data.json", "migration-map.json", "job/job.yaml")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("deployRecipe")
}

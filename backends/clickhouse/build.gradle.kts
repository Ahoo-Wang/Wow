description = "Wow ClickHouse: the ClickHouse Sink and the dataset query backend"

// The Sink of work package 6.4b (decisions D142, D164) and the dataset query backend of 6.4a.
dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    api(project(":spi"))
    api(project(":query"))
    api(libs.clickhouse.client.v2)
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    testImplementation(project(":query-tck"))
    // DatasetQueryBackendSpec, the dataset backend contract.
    integrationTestImplementation(project(":query-tck"))
    // SinkSpec, the Sink contract.
    integrationTestImplementation(project(":tck"))
    integrationTestImplementation(sourceSets["test"].output)
    // The shared ClickHouse container (decision D196).
    integrationTestImplementation(project(":tck-containers"))
}

tasks.test {
    // ScaleCheckDdlTest holds the access scale check's hand-made `_state` (bench.sh measure) to the Sink's.
    val scaleCheck = rootProject.file("test/benchmarks/harness/measure/dataset-access.sql")
    inputs.file(scaleCheck).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("scaleCheckSql")
    systemProperty("wow-test.clickhouse.scale-check-sql", projectDir.toPath().relativize(scaleCheck.toPath()).toString())
    // And the codec check's `_state_events` (bench.sh measure --program=clickhouse-insert) to the Sink's.
    val codecCheck = rootProject.file("test/benchmarks/harness/measure/clickhouse-codecs.sql")
    inputs.file(codecCheck).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("codecCheckSql")
    systemProperty("wow-test.clickhouse.codec-check-sql", projectDir.toPath().relativize(codecCheck.toPath()).toString())
    // ScaleCheckDatasetTest holds the scale check's dataset file to the dataset checks (#7424).
    val scaleCheckDataset = rootProject.file("test/benchmarks/harness/measure/transfer.account_rows.json")
    inputs.file(scaleCheckDataset).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("scaleCheckDataset")
    systemProperty(
        "wow-test.clickhouse.scale-check-dataset",
        projectDir.toPath().relativize(scaleCheckDataset.toPath()).toString(),
    )
    // ClickHouseDatasetSettingsTest holds the operations pages' dataset settings to the ones accepted.
    val docs = rootProject.file("documentation/docs")
    inputs.files(rootProject.fileTree(docs) { include("*/operate/clickhouse.md") })
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("operationsPages")
    systemProperty("wow-test.clickhouse.docs", projectDir.toPath().relativize(docs.toPath()).toString())
}

// ClickHouseDatasetQueryBackendTest holds rounding declarations to the reference page (ReferenceRoundingTable).
tasks.named<Test>("integrationTest") {
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") })
        .withPropertyName("queryLanguageReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
}

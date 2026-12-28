description = "Wow Query TCK: the contract specs every query backend runs (snapshots, events, datasets)"

// The query backend contract specs (review R3.3-2), out of :query's test fixtures so that a backend outside Wow runs
// them too; they build on the query engine only, as :tck builds on the SPI only.
dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    api(project(":query"))
    api("org.junit.jupiter:junit-jupiter-api")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    implementation("me.ahoo.test:fluent-assert-core")
}

// The contract specs hold the in-memory backend's rounding to the reference page (ReferenceRoundingTable).
tasks.named<Test>("test") {
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") })
        .withPropertyName("queryLanguageReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(rootDir.toPath()).toString())
}

// BackendNumbersReferenceTest reads the query language reference and each query backend's contract subclass: declare
// them as inputs, so a changed page or list runs it again instead of reusing a cached result.
tasks.named<Test>("auditTest") {
    val scannedModules = listOf(
        "query/query",
        "backends/postgres",
        "backends/mongo",
        "backends/elasticsearch",
        "backends/clickhouse",
    )
    inputs.files(
        rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") },
        scannedModules.map { module ->
            rootProject.fileTree(module) { include("src/test/**/*.kt", "src/integrationTest/**/*.kt") }
        },
        rootProject.fileTree("backends") {
            include(
                "postgres/src/main/kotlin/**/PostgresSnapshotStorageAdapter.kt",
                "mongo/src/main/kotlin/**/MongoQuerySchemaAdapter.kt",
                "elasticsearch/src/main/kotlin/**/ElasticsearchQuerySchemaAdapter.kt",
                "elasticsearch/src/main/kotlin/**/ElasticsearchValueFacts.kt",
                "clickhouse/src/main/kotlin/**/ClickHouseQuerySchemaAdapter.kt",
            )
        },
    ).withPropertyName("backendNumbers").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(rootDir.toPath()).toString())
}

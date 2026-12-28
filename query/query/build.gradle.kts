description = "Wow Query: the query engine over the snapshot, event and dataset models, and its backend SPI"

// The coroutine port of 9.x wow-query (decision D126).
dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    api(project(":query-api"))
    api(project(":spi"))
    api(project(":manifest"))
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    // QueryBackendSpec, the backend contract every query backend passes, run against the in-memory reference backend
    // (main code, decision D209).
    testImplementation(project(":query-tck"))
}

// The manifest-tools snapshots the Manifest fixtures copy, which ManifestFixturesTest holds them to.
val manifestToolsSnapshots = rootProject.layout.projectDirectory.dir("compiler/manifest-tools/src/test/resources/query-keywords")
val dialectGolden = rootProject.layout.projectDirectory.dir("compiler/manifest-tools/src/test/resources/dialect/golden")
tasks.named<Test>("test") {
    systemProperty(
        "wow-test.manifest-tools.snapshots",
        projectDir.toPath().relativize(manifestToolsSnapshots.asFile.toPath()).toString(),
    )
    inputs.dir(manifestToolsSnapshots)
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("manifestToolsSnapshots")
    systemProperty(
        "wow-test.manifest-tools.dialect-golden",
        projectDir.toPath().relativize(dialectGolden.asFile.toPath()).toString(),
    )
    inputs.dir(dialectGolden)
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("dialectGolden")
    // TypeScriptMemorySourceCasesTest holds wow-view-engine's memorySource fixture to the in-memory reference (#10459).
    inputs.file(rootProject.file("typescript/wow-view-engine/test/fixtures/memory-source-cases.json"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("typeScriptMemorySourceCases")
    // TypeScriptDatasetDescriptorTest holds wow-client's dataset-descriptor fixture to the query route (#8975).
    inputs.file(rootProject.file("typescript/wow-client/test/fixtures/dataset-descriptor.json"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("typeScriptDatasetDescriptor")
    // The contract specs hold the in-memory backend's rounding to the reference page (ReferenceRoundingTable).
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") })
        .withPropertyName("queryLanguageReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
}

// BackendHelperGuardrailTest counts the shared query helpers' uses in the backends' sources (#6984).
tasks.named<Test>("auditTest") {
    inputs.files(
        listOf("postgres", "mongo", "elasticsearch").map {
            rootProject.fileTree("backends/$it/src/main/kotlin") { include("**/*.kt") }
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("backendSources")
}

description = "Wow HTTP: routes materialized from the Manifest, problem+json, SSE and the signal entry"

dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    // HeldDeadlines: the tests that time a wait out after a hop pass its deadline themselves.
    testImplementation(testFixtures(project(":runtime")))
    // The entry and read matrices on the frame every matrix shares.
    testImplementation(project(":test-matrix"))
    api(project(":runtime"))
    // The query routes (decision D127) run the query engine's gateways and read its protocol with QueryJson.
    api(project(":query"))
    // GET /wow/openapi: the OpenAPI document of the routes, from the same Manifest.
    implementation(project(":openapi"))
    api("org.springframework:spring-webflux")
    // Spring's validation results, which a @Valid body's and a method's failures carry (#6591).
    implementation("org.springframework:spring-context")
    // The internal port's own server (decisions D89, D109), whose security floor every host gets (review R5.C-2).
    implementation("io.projectreactor.netty:reactor-netty-http")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    // The wait signal's wire form on the internal port, read like the cluster messages (decision D105).
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("io.github.oshai:kotlin-logging-jvm")
    // The Jakarta Bean Validation adapter of CommandValidator; the host enables it where a provider is present (D106).
    compileOnly("jakarta.validation:jakarta.validation-api")
    testImplementation("jakarta.validation:jakarta.validation-api")
    // WebTestClient, bound to a router function or to a Reactor Netty server.
    testImplementation("org.springframework:spring-test")
    testImplementation("io.projectreactor:reactor-test")
    // The default handler strategies of a router function served without Spring Boot read the locale context.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    // The in-memory reference query backend, behind the snapshot query routes.
    testImplementation(project(":query-tck"))
    // The typed clients, as a peer calls the routes (the main code shares only the wire grammar of `:api`, D286).
    testImplementation(project(":client"))
    testImplementation(project(":manifest"))
    // CallerFactsPathsTest: a command of one caller records the same facts through the routes and the test DSL.
    testImplementation(project(":test-dsl"))
    // The answers of the routes, checked against the schemas of the document GET /wow/openapi serves.
    testImplementation(libs.json.schema.validator)
    // The shape matrix's build column (#7613): what the build accepts is what the start and every read take.
    testImplementation(project(":manifest-tools"))
    // GeneratedCorpusTest compiles the fixtures it generates (#10368).
    testImplementation(libs.kotlin.compile.testing)
}

// The compile-testing harness (kctfork) brings the KSP it was built against; every KSP artifact is the catalog's, as in
// the compiler's tests, so the test class path holds one release of it.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "com.google.devtools.ksp") {
            useVersion(libs.versions.ksp.get())
            because("KSP's artifacts are one release")
        }
    }
}

// DocumentedQueriesTest reads the query examples of the user documentation, the skills and the READMEs, and
// HttpReferenceTest the HTTP API reference among them: declare them as inputs, so a changed page runs both again
// instead of reusing a cached result.
tasks.named<Test>("auditTest") {
    inputs.files(
        rootProject.fileTree("documentation/docs") { include("**/*.md") },
        rootProject.fileTree("skills") { include("**/*.md") },
        rootProject.fileTree("examples") { include("**/README.md"); exclude("**/node_modules/**", "**/build/**") },
        rootProject.fileTree("platform") { include("**/README.md"); exclude("**/node_modules/**", "**/build/**") },
        rootProject.fileTree("typescript") { include("**/README.md"); exclude("**/node_modules/**", "**/build/**") },
    ).withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories().withPropertyName("documentedQueries")
}

tasks.named<Test>("test") {
    // StorybookOrdersDescriptorTest holds the Storybook stories' orders descriptor to the one the edge answers (#6984).
    inputs.file(rootProject.file("typescript/storybook/stories/view-engine/integration/ordersDescriptor.json"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("storybookOrdersDescriptor")
    // TypeScriptProblemMembersTest holds wow-client's Problem members fixture to Problem.members() (#7500).
    inputs.file(rootProject.file("typescript/wow-client/test/fixtures/problem-members.json"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("typeScriptProblemMembers")
    // ShapeMatrixTest holds wow-generator's shape-matrix fixture to the started Manifest (#7613).
    inputs.file(rootProject.file("typescript/wow-generator/test/fixtures/shape-matrix.json"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("typeScriptShapeMatrix")
}

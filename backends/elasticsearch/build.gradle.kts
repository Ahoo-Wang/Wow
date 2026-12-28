description = "Wow Elasticsearch: snapshots, their queries and the event search Sink on Elasticsearch"

// Work package 6.7 (decisions D13, D131, D167): no log on Elasticsearch, only snapshots, their queries and event search.
dependencies {
    api(project(":spi"))
    // The snapshot query backend (decision D131).
    api(project(":query"))
    // The official client, managed by the build platform (wowBuildPlatform: the Spring Boot BOM, raised by a constraint
    // of the root build), which wow-dependencies does not import; the published POM names the version it resolved.
    // 9.x's wow-elasticsearch used it through Spring Data. A store opens over the application's low-level Rest5Client.
    api("co.elastic.clients:elasticsearch-java")
    implementation("tools.jackson.core:jackson-databind")
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation(project(":query-tck"))
    integrationTestImplementation(project(":tck"))
    integrationTestImplementation(project(":tck-containers"))
    integrationTestImplementation(project(":query-tck"))
}

tasks.named<Test>("integrationTest") {
    // ElasticsearchImageTest holds the GA end-to-end cluster's Elasticsearch image to the tests' one.
    val gaE2e = rootProject.file(".github/ga-e2e/backends/elasticsearch.yaml")
    inputs.file(gaE2e).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("gaE2eYaml")
    systemProperty("wow-test.elasticsearch.ga-e2e-yaml", projectDir.toPath().relativize(gaE2e.toPath()).toString())
    // ElasticsearchFrozenSamplesTest reads gradle.properties to distinguish pre-releases from released minors (#10425).
    inputs.file(rootProject.file("gradle.properties"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("projectVersion")
    // The query backend contract specs hold rounding declarations to the reference page (ReferenceRoundingTable).
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") })
        .withPropertyName("queryLanguageReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
}

// SkillEvalDescriptorsTest holds the descriptors in the view and query Skills' evaluation prompts to the query routes'
// (#6984): declared, so a changed prompt runs it instead of reusing a cached result.
tasks.named<Test>("test") {
    inputs.files(
        rootProject.fileTree("skills") {
            include("wow-view-definition/evals/**/prompt.md", "wow-data-query/evals/**/prompt.md")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("skillEvalPrompts")
}

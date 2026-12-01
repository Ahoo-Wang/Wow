description = "Wow V10 architecture rules: module graph, forbidden dependencies and compatibility markers"

// The rules scan the build scripts and production sources of the V10 modules, and the settings and every build script
// for the module graph; declare them as inputs so a change there re-runs the tests instead of reusing a cached result.
val moduleDirs = listOf(
    "api/annotations", "api/api", "api/manifest", "api/query-api", "core/spi", "core/kernel", "core/runtime",
    "core/reactor", "query/query", "backends/postgres", "backends/mongo", "backends/kafka", "backends/clickhouse",
    "backends/elasticsearch",
    "edge/openapi", "edge/http", "edge/client", "edge/cosec", "edge/observability", "host/spring-boot", "extensions/spring-cloud", "extensions/cosid", "extensions/cocache-api", "extensions/cocache", "extensions/models", "migration/migrate-data", "compiler/compiler",
    "compiler/gradle-plugin", "compiler/manifest-tools", "test/test-dsl", "test/test-query", "test/test-spring-boot", "test/tck", "query/query-tck", "test/tck-containers", "test/matrix",
) + listOf("catalog", "basket", "ordering", "inventory", "payment").flatMap { context ->
    listOf("api", "domain", "server").map { "examples/eshop/$context/$context-$it" }
} + listOf("examples/eshop/e2e", "examples/quickstart", "examples/java-smoke", "test/benchmarks/server") +
    // The migration rehearsal's host, whose configuration the 9.x-key rule reads too (review R5.C-10).
    listOf("test/migration-rehearsal") +
    // The third-party store, an application tool the user rules read.
    listOf("test/spi-consumer") +
    listOf("ops-api", "ops-domain", "ops-server").map { "platform/ops/$it" } +
    listOf("api", "domain", "server").map { "platform/view-store/view-store-$it" } +
    listOf("api", "domain", "server").map { "platform/analytics/catalog/$it" }
tasks.named<Test>("test") {
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(rootDir.toPath()).toString())
    inputs.files(
        moduleDirs.flatMap {
            listOf(
                rootProject.layout.projectDirectory.dir("$it/src/main"),
                rootProject.layout.projectDirectory.file("$it/build.gradle.kts"),
            )
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("moduleSources")
    // The third-party store opts in nowhere, its tests included.
    inputs.dir(rootProject.layout.projectDirectory.dir("test/spi-consumer/src/test"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("spiConsumerTests")
    // The ABI dumps: no data class in some (decisions D227, D228), no nested class without its outer one in any.
    inputs.files(moduleDirs.map { rootProject.layout.projectDirectory.dir("$it/api") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("abiDumps")
    // The design-ID rule reads every production source and README of the repository, wherever its project lives, and
    // the user documentation.
    inputs.files(
        rootProject.fileTree(rootDir) {
            include("**/src/main/**/*.kt", "**/src/main/**/*.java", "**/README.md", "documentation/docs/**/*.md")
            exclude("**/build/**", "**/node_modules/**", ".git/**", ".gradle/**", ".claude/**", "documentation/designs/**")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("designIdSources")
    // The switch rule reads every Kotlin and Java source, the tests' included, and every build script.
    inputs.files(
        rootProject.fileTree(rootDir) {
            include("**/src/**/*.kt", "**/src/**/*.java", "**/*.gradle.kts")
            exclude(
                "**/build/**", "**/node_modules/**", ".git/**", ".gradle/**", ".claude/**", "documentation/**",
                "skills/**",
            )
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("switchSources")
    // The included build of the Gradle plugin, which compiles :gradle-plugin's sources and has none of its own.
    inputs.files(
        rootProject.fileTree("build-logic/wow-gradle-plugin") { exclude("build/**", ".gradle/**", ".kotlin/**") },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("includedPlugin")
    // The configuration-key rule reads every module's configuration metadata, wherever its project lives, and the
    // application files of the modules, the examples and the platform services; hidden directories it does not enter.
    inputs.files(
        rootProject.fileTree(rootDir) {
            include(
                "**/src/main/resources/META-INF/spring-configuration-metadata.json",
                "**/src/main/resources/application*.yml",
                "**/src/main/resources/application*.yaml",
                "**/src/main/resources/application*.properties",
            )
            exclude("**/build/**", "**/node_modules/**", "**/.*/**")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("configurationFiles")
    inputs.files(rootProject.file("settings.gradle.kts"), rootProject.subprojects.map { it.buildFile })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("buildScripts")
}

// The Kotlin-signature closure rule (#7030) reads the compiled classes of every project with an ABI dump: the Kotlin
// types of its public members, a suspend function's return type and generic arguments included, which the dump erases.
// It runs in a test task of its own, which `check` depends on, so that `:architecture:test`, which the documentation-only
// CI job runs, keeps its inputs and its cost: it builds no other project.
val signatureTest: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.test.get().output + sourceSets.test.get().compileClasspath
    runtimeClasspath += output + compileClasspath + sourceSets.test.get().runtimeClasspath
}

dependencies {
    // Reads a class file's Kotlin metadata without loading the class.
    "signatureTestImplementation"(libs.asm)
    "signatureTestImplementation"(libs.kotlin.metadata.jvm)
}

val signatureTestTask = tasks.register<Test>("signatureTest") {
    description = "Checks the closure of the public API in Kotlin's signatures, over every project with an ABI dump."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = signatureTest.output.classesDirs
    classpath = signatureTest.runtimeClasspath
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(rootDir.toPath()).toString())
    val dumped = rootProject.subprojects.filter { File(it.projectDir, "api/${it.name}.api").isFile }
    // The compiled Kotlin classes alone, not `classes`: a project's resources (a generated chart, say) are no input.
    dependsOn(dumped.map { "${it.path}:compileKotlin" })
    inputs.files(dumped.map { it.layout.buildDirectory.dir("classes/kotlin/main") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("dumpedClasses")
    inputs.files(dumped.map { File(it.projectDir, "api") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("abiDumps")
}

tasks.named("check") { dependsOn(signatureTestTask) }

// detekt, which `check` runs, reads the signature rule's sources beside the unit tests'.
configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> { source.from("src/signatureTest/kotlin") }

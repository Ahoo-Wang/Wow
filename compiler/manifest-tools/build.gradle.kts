import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

description = "Wow Manifest tools: completes Manifest fragments with Jackson-introspected schemas and merges them; " +
    "run by wow-gradle-plugin in isolated workers, never at runtime"

dependencies {
    implementation(project(":manifest"))
    // generateWowOpenApi: the OpenAPI document of the merged Manifest, plain data like wow-manifest.
    implementation(project(":openapi"))
    // The state schema fingerprint, Wow's state JSON (StateJson), computed at build time as a snapshot carries it.
    implementation(project(":spi"))
    // The query field annotations it writes as the x-wow-* keywords of the state schema (decisions D125, D151).
    implementation(project(":query-api"))
    // Build time only (decision D73): schemas are introspected in the plugin's isolated workers (decision D83).
    implementation("com.github.victools:jsonschema-generator")
    implementation("com.github.victools:jsonschema-module-jackson")
    // The Jakarta constraints of commands, queries and states as validation keywords of their schemas (decision D380);
    // the module reads the annotations through the API, which it leaves to its user.
    implementation("com.github.victools:jsonschema-module-jakarta-validation")
    implementation("jakarta.validation:jakarta.validation-api")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation(kotlin("reflect"))
    testImplementation("com.fasterxml.jackson.core:jackson-annotations")
    testImplementation("com.fasterxml.jackson.core:jackson-databind")
    // Only for the fixtures that carry swagger's @Schema, which the tools read by name: the main code has none of it.
    // swagger-core 3's annotations, at the version the springdoc BOM of the build platform manages.
    testImplementation("io.swagger.core.v3:swagger-annotations")
    // StateViewNamesTest compiles the state views it generates.
    testImplementation(libs.kotlin.compile.testing)
    // AccessAttributeLayersTest runs the model processor and then the generation over one source, as a build does.
    testImplementation(project(":compiler"))
    testImplementation(libs.ksp.symbol.processing)
    // Only to show that the fingerprint it writes is the one the kernel checks a snapshot against.
    testImplementation(project(":kernel"))
    // Only to validate what the writer writes in $defs against the meta-schema of the dialect (SchemaDialectTest).
    testImplementation(libs.json.schema.validator)
}

// The compile-testing harness (kctfork) brings the KSP it was built against; every KSP artifact is the catalog's, so
// AccessAttributeLayersTest runs the KSP a user's build does, as the compiler's tests do.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "com.google.devtools.ksp") {
            useVersion(libs.versions.ksp.get())
            because("KSP's artifacts are one release")
        }
    }
}

// The fixtures of the state schema's computed properties, compiled in each of Kotlin's JVM default modes: as Wow
// compiles its own classes (`no-compatibility`), and as Kotlin compiles an application's by default (`enable`), where a
// class repeats each default getter of its interfaces as a bridge of its own. The tests read each mode's classes from a
// class loader of their own, their directories named by `wow-test.jvm-default.<mode>`.
mapOf("noCompatibility" to JvmDefaultMode.NO_COMPATIBILITY, "enable" to JvmDefaultMode.ENABLE).forEach { (mode, jvmDefault) ->
    val fixtures = sourceSets.create("jvmDefault${mode.replaceFirstChar(Char::uppercase)}")
    the<KotlinJvmProjectExtension>().sourceSets.named(fixtures.name) {
        kotlin.setSrcDirs(listOf("src/jvmDefault/kotlin"))
    }
    tasks.named<KotlinCompile>(fixtures.getCompileTaskName("kotlin")) {
        compilerOptions.jvmDefault.set(jvmDefault)
    }
    tasks.named<Test>("test") {
        val classes = fixtures.output.classesDirs
        inputs.files(classes).withPropertyName("jvmDefault.$mode")
            .withPathSensitivity(PathSensitivity.RELATIVE)
            .ignoreEmptyDirectories()
        jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dwow-test.jvm-default.$mode=${classes.asPath}") })
    }
}

// SelfComparisonTest compares every Manifest of the repository with itself: its baselines, fragments and contracts.
tasks.named<Test>("test") {
    val root = rootDir
    inputs.files(
        fileTree(root) {
            include("**/manifest/baseline.json", "**/META-INF/wow/manifest/*.json", "**/META-INF/wow/contract.json")
            exclude("**/build/**", "**/node_modules/**", ".claude/**", ".git/**", "**/.gradle/**", "**/.kotlin/**")
        },
    ).withPropertyName("repositoryManifests").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    // WireScalarsTest compares the JSON values reference with the scalars the Manifest describes.
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/json-values.md") })
        .withPropertyName("jsonValuesReference").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    // ContractNameCollisionsTest holds the aggregates the contract refuses as one object to the table of cases the
    // TypeScript generator's refusal reads too.
    inputs.file(root.resolve("typescript/wow-generator/test/fixtures/name-rules.json"))
        .withPropertyName("typeScriptNameRules").withPathSensitivity(PathSensitivity.RELATIVE)
    // ContractWaitHopsTest holds Kotlin ContractSources to the shared subscription wait-hops table wow-generator reads.
    inputs.file(root.resolve("typescript/wow-generator/test/fixtures/wait-hops.json"))
        .withPropertyName("typeScriptWaitHops").withPathSensitivity(PathSensitivity.RELATIVE)
    // TypeScriptManifestDefinitionsTest holds the definitions wow-ai-tools' tests read to what the writer writes.
    inputs.file(root.resolve("typescript/wow-ai-tools/test/fixtures/manifest-definitions.json"))
        .withPropertyName("typeScriptManifestDefinitions").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("wow-test.repository.root", root.path)
}

// A service's updateWowManifestBaseline writes the baseline.json these tests read (repositoryManifests, above), and
// nothing ordered them: named in one invocation, a test could read a baseline before or while its update writes it,
// which Gradle refuses as an undeclared dependency. Every test task, testOnSpringdocJackson included (it copies
// test's inputs), runs after each update in the invocation; mustRunAfter, never dependsOn: running the tests must not
// rewrite the baselines. Resolved when the task graph is built, once every project has registered its tasks.
val baselineUpdates = provider {
    rootProject.subprojects.filter { "updateWowManifestBaseline" in it.tasks.names }
        .map { it.tasks.named("updateWowManifestBaseline") }
}
tasks.withType<Test>().configureEach {
    // Several tests intentionally trigger StackOverflowError inside Jackson on a small stack; under the default 512m
    // heap, GC can evict kotlin-reflect's WeakReference<RuntimeModuleData> mid-overflow so its LockBasedStorageManager
    // lazy scope gets interrupted in COMPUTING state and poisons subsequent tests in the same JVM (#8276).
    maxHeapSize = "2g"
    mustRunAfter(baselineUpdates)
}

// detekt (and so :check) covers the fixtures, which no other check reads.
tasks.named<io.gitlab.arturbosch.detekt.Detekt>("detekt") {
    source(files("src/jvmDefault/kotlin"))
}

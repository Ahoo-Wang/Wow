description = "Wow V10 architecture rules: module graph, forbidden dependencies and compatibility markers"

// The rules scan the build scripts, production sources and ABI dumps of every included subproject, and the settings
// and every build script for the module graph; derive them from rootProject.subprojects so a new project never misses
// cache invalidation.
val scannedProjects = rootProject.subprojects
    .filter { it != project }
    .sortedBy { it.path }
tasks.named<Test>("test") {
    systemProperty("wow-test.repository.root", projectDir.toPath().relativize(rootDir.toPath()).toString())
    // GradleNetworkRetryTest holds gradle.properties' retry to the Gradle that runs the build: its distribution, by its
    // version (the home's path differs by machine, so it is no input itself).
    inputs.file(rootProject.layout.projectDirectory.file("gradle.properties"))
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("gradleProperties")
    inputs.property("gradleVersion", gradle.gradleVersion)
    val gradleHome = gradle.gradleHomeDir?.absolutePath.orEmpty()
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dwow-test.gradle.home=$gradleHome") })
    inputs.files(
        scannedProjects.flatMap { subproject ->
            listOf(
                subproject.layout.projectDirectory.dir("src/main"),
                subproject.layout.projectDirectory.file("build.gradle.kts"),
            )
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("moduleSources")
    // The third-party store opts in nowhere, its tests included.
    inputs.dir(rootProject.layout.projectDirectory.dir("test/spi-consumer/src/test"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("spiConsumerTests")
    // The ABI dumps: no data class in some (decisions D227, D228), no nested class without its outer one in any.
    inputs.files(scannedProjects.map { it.layout.projectDirectory.dir("api") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("abiDumps")
    // The design-ID rule reads every production source and README of the repository, wherever its project lives, and
    // the user documentation.
    inputs.files(
        rootProject.fileTree(rootDir) {
            include("**/src/main/**/*.kt", "**/src/main/**/*.java", "**/README.md", "documentation/docs/**/*.md")
            exclude(
                "**/build/**", "**/node_modules/**", ".git/**", "**/.gradle/**", "**/.kotlin/**", ".claude/**",
                "documentation/designs/**",
            )
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories().withPropertyName("designIdSources")
    // The switch rule reads every Kotlin and Java source, the tests' included, and every build script.
    inputs.files(
        rootProject.fileTree(rootDir) {
            include("**/src/**/*.kt", "**/src/**/*.java", "**/*.gradle.kts")
            exclude(
                "**/build/**", "**/node_modules/**", ".git/**", "**/.gradle/**", "**/.kotlin/**", ".claude/**",
                "documentation/**", "skills/**",
            )
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories().withPropertyName("switchSources")
    // The included build of the Gradle plugin, which compiles :gradle-plugin's sources and has none of its own.
    inputs.files(
        rootProject.fileTree("build-logic/wow-gradle-plugin") { exclude("build/**", ".gradle/**", ".kotlin/**") },
    ).withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories().withPropertyName("includedPlugin")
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
    ).withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories().withPropertyName("configurationFiles")
    inputs.files(
        rootProject.file("settings.gradle.kts"),
        rootProject.buildFile,
        rootProject.subprojects.map { it.buildFile },
    )
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("buildScripts")
}

// PortableTestInputsTest checks that no Test task embeds an absolute or machine-specific path in its configured
// systemProperties or jvmArgs (which Gradle hashes into the build cache key). Capture a raw snapshot once every
// project and afterEvaluate block (including testOnSpringdocJackson) has configured its tasks, redacting only
// machine-specific directory prefixes so the snapshot stays identical across checkouts and runners. All violation
// detection lives in PortableTestInputsRules (exercised on both real tasks and canary entries).
val architectureTest = tasks.named<Test>("test")
val portableTestInputsSnapshotFile = layout.buildDirectory.file("portable-test-inputs/snapshot.tsv")
val portableTestInputsSnapshotContent = objects.property<String>()
val writePortableTestInputsSnapshot = tasks.register("writePortableTestInputsSnapshot") {
    inputs.property("snapshot", portableTestInputsSnapshotContent)
    outputs.file(portableTestInputsSnapshotFile)
    doLast {
        portableTestInputsSnapshotFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(portableTestInputsSnapshotContent.get())
        }
    }
}
architectureTest.configure {
    dependsOn(writePortableTestInputsSnapshot)
    inputs.file(portableTestInputsSnapshotFile)
        .withPathSensitivity(PathSensitivity.NONE)
        .withPropertyName("portableTestInputsSnapshot")
    systemProperty(
        "wow-test.portable-inputs.snapshot",
        projectDir.toPath().relativize(portableTestInputsSnapshotFile.get().asFile.toPath()).toString(),
    )
}
gradle.projectsEvaluated {
    val machinePrefixes = listOfNotNull(
        "<rootDir>" to rootDir.absolutePath,
        "<rootDir>" to rootDir.canonicalPath,
        "<gradleUserHome>" to gradle.gradleUserHomeDir.absolutePath,
        "<gradleUserHome>" to gradle.gradleUserHomeDir.canonicalPath,
        gradle.gradleHomeDir?.let { "<gradleHome>" to it.absolutePath },
        gradle.gradleHomeDir?.let { "<gradleHome>" to it.canonicalPath },
        System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let { "<javaHome>" to it },
        System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { "<userHome>" to it },
    ).filter { (_, prefix) -> prefix.length > 1 && File(prefix).parentFile != null }
        .distinctBy { it.second }
        .sortedByDescending { it.second.length }

    val boundaryAfter = charArrayOf('/', '\\', ':', ';', ' ', '"', '\'')
    fun redact(value: String): String = machinePrefixes.fold(value) { text, (label, prefix) ->
        var result = text
        var searchFrom = 0
        while (true) {
            val index = result.indexOf(prefix, searchFrom)
            if (index < 0) break
            val end = index + prefix.length
            val beforeOk = index == 0 || !result[index - 1].isLetterOrDigit()
            val afterOk = end == result.length || result[end] in boundaryAfter
            if (beforeOk && afterOk) {
                result = result.substring(0, index) + label + result.substring(end)
                searchFrom = index + label.length
            } else {
                searchFrom = index + 1
            }
        }
        result
    }

    fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    val rows = mutableListOf<String>()
    fun record(taskPath: String, kind: String, key: String, rawValue: String) {
        rows += listOf(taskPath, kind, escape(key), escape(redact(rawValue))).joinToString("\t")
    }

    // Positive control canaries built from this checkout's real rootDir and gradleUserHomeDir: PortableTestInputsTest
    // requires PortableTestInputsRules to catch both.
    record("<canary>", "systemProperty", "canary.rootDir", rootDir.absolutePath)
    record("<canary>", "systemProperty", "canary.gradleUserHome", gradle.gradleUserHomeDir.absolutePath)

    rootProject.allprojects.sortedBy { it.path }.forEach { sub ->
        sub.tasks.withType<Test>().sortedBy { it.name }.forEach { testTask ->
            rows += listOf(testTask.path, "task", "", "").joinToString("\t")
            testTask.systemProperties.toSortedMap().forEach { (key, rawValue) ->
                record(testTask.path, "systemProperty", key, rawValue?.toString().orEmpty())
            }
            testTask.jvmArgs.orEmpty().forEachIndexed { index, arg ->
                record(testTask.path, "jvmArg", index.toString(), arg)
            }
        }
    }
    portableTestInputsSnapshotContent.set(rows.joinToString("\n", postfix = "\n"))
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

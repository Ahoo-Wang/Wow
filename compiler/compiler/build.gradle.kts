description = "Wow symbol processing: aggregate models and Manifest fragments from the annotations"

dependencies {
    implementation(project(":api"))
    implementation(project(":manifest"))
    implementation(libs.ksp.symbol.processing.api)
    testImplementation("tools.jackson.module:jackson-module-kotlin")
    testImplementation(libs.kotlin.compile.testing)
    testImplementation(libs.ksp.symbol.processing)
    // The tests compile the generated models; the 9.x types they reject are stubs (NineXStubs), never 9.x wow-api.
    testImplementation(project(":kernel"))
    testImplementation(project(":reactor"))
    // Only for the test sources that carry swagger's @Schema, which the compiler reads by name: the main code has
    // none of it. swagger-core 3's annotations, at the version the springdoc BOM of the build platform manages.
    testImplementation("io.swagger.core.v3:swagger-annotations")
}

// The compile-testing harness (kctfork) brings the KSP it was built against (its symbol-processing-aa-embeddable and
// symbol-processing-common-deps); every KSP artifact is the catalog's, so the tests run the KSP a user's build does.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "com.google.devtools.ksp") {
            useVersion(libs.versions.ksp.get())
            because("KSP's artifacts are one release")
        }
    }
}

tasks.withType<Test>().all {
    jvmArgs(
        "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
    )
}

description = "Wow OpenAPI: the OpenAPI 3.1 document of a service's public routes, from its Manifest alone; plain data"

dependencies {
    // The guard of the hand-written equals (finding R5.B-13).
    testImplementation(project(":tck"))
    api(project(":manifest"))
    // The tests write the document as JSON, and check its schemas against the JSON Schema 2020-12 meta-schema.
    testImplementation("tools.jackson.module:jackson-module-kotlin")
    testImplementation(libs.json.schema.validator)
    // The snapshot tests document the eShop's services from their Manifest fragments (decision D159).
    testImplementation(project(":eshop-catalog-domain"))
    testImplementation(project(":eshop-basket-domain"))
    testImplementation(project(":eshop-ordering-domain"))
    testImplementation(project(":eshop-inventory-domain"))
    testImplementation(project(":eshop-payment-domain"))
}

val dialectGolden = rootProject.layout.projectDirectory.dir("compiler/manifest-tools/src/test/resources/dialect/golden")
tasks.named<Test>("test") {
    systemProperty(
        "wow-test.manifest-tools.dialect-golden",
        projectDir.toPath().relativize(dialectGolden.asFile.toPath()).toString(),
    )
    inputs.dir(dialectGolden)
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("dialectGolden")
}

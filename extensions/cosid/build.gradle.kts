description = "Wow CosId: CosId's generators as a node's aggregate id generators"

dependencies {
    api(project(":spi"))
    api("me.ahoo.cosid:cosid-core")
    // The auto-configuration (AutoConfiguration.imports) runs only in an application that has Spring Boot: the module
    // compiles against its binder and conditions, and the published POM brings none of it (06-modules.md §3).
    compileOnly("org.springframework:spring-context")
    compileOnly("org.springframework.boot:spring-boot-autoconfigure")
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation("org.springframework:spring-context")
    // CosId's runtime from its configuration, as an application starts it.
    testImplementation("me.ahoo.cosid:cosid-spring-boot-starter")
    // ApplicationContextRunner, and the import selector that reads this module's auto-configuration metadata.
    testImplementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-test")
    // The generator of this module's configuration metadata, and the host's check of the keys against it (D302).
    testImplementation(testFixtures(project(":spring-boot")))
}

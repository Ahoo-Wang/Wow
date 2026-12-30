description = "Wow CoCache: another context's aggregate states shared through CoCache, kept by the context " +
    "that owns them and read as their generated views (StateViewCache)"

dependencies {
    api(project(":cocache-api"))
    // The sink subscriptions that write the states, the node's typed queries that read a miss, Wow's JSON.
    api(project(":runtime"))
    // The views the peer contracts on the class path name.
    implementation(project(":manifest"))
    // The caches, their factory and their suspending views (CoCache 8 has them all in its core).
    api("me.ahoo.cocache:cocache-core")
    // A cache that cannot serve says so once per outage.
    implementation("io.github.oshai:kotlin-logging-jvm")
    // The auto-configuration (AutoConfiguration.imports) runs only in an application that has Spring Boot: the module
    // compiles against its binder and conditions, and the published POM brings none of it (06-modules.md §3).
    // CoCache's starter, when the application has it, gives the runtime and the CoCacheFactory that applies `cocache.*`
    // to the caches this module creates.
    compileOnly("org.springframework:spring-context")
    compileOnly("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework:spring-context")
    testImplementation("me.ahoo.cocache:cocache-spring-boot-starter")
    // CoCache's backend with faults to inject (HookedBackend): a Redis whose reads fail.
    testImplementation("me.ahoo.cocache:cocache-test")
    // ApplicationContextRunner, and the import selector that reads this module's auto-configuration metadata.
    testImplementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-test")
    // The generator of this module's configuration metadata, and the host's check of the keys against it (D302).
    testImplementation(testFixtures(project(":spring-boot")))
    // The owner's node in memory, whose log a test restores to an earlier point.
    testImplementation(testFixtures(project(":runtime")))
    // The owner's gateway in a test: the real query engine over snapshots in memory.
    testImplementation(project(":test-query"))
    integrationTestImplementation("me.ahoo.cocache:cocache-redis")
    integrationTestImplementation("org.testcontainers:testcontainers")
}

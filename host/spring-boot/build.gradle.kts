// The test fixtures: the generator of the configuration metadata, which the platform services' tests use too.
plugins {
    `java-test-fixtures`
}

description = "Wow Spring Boot: auto-configuration by classpath; wiring only"

dependencies {
    // The Spring Boot BOM goes with the host alone (D287): an application on wow-spring-boot is a Spring Boot
    // application and takes its versions; a module that depends on another Wow module does not.
    api(platform(libs.spring.boot.dependencies))
    api(project(":runtime"))
    api(project(":http"))
    // The typed clients of the peers (decision D257) and the sagas' synchronous calls (decision D193).
    api(project(":client"))
    // The OpenAPI document of the public routes, and the security schemes an application declares for it (D233).
    api(project(":openapi"))
    // The starter, as every Spring Boot starter has: auto-configuration, logging and SnakeYAML, so an application that
    // depends on the host alone reads its `application.yaml` (eShop DX gap G2).
    api("org.springframework.boot:spring-boot-starter")
    // The public routes are served by the application's WebFlux server (decision D30), the internal port by a Reactor
    // Netty server of the host's own (D89).
    api("org.springframework.boot:spring-boot-webflux")
    implementation("org.springframework.boot:spring-boot-reactor-netty")
    implementation("io.projectreactor.netty:reactor-netty-http")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("io.github.oshai:kotlin-logging-jvm")
    // The backend follows what the application puts on the classpath (`wow.backend`, D110): each backend's store
    // provider is found by ServiceLoader (review R3.3-1), so the host neither brings nor compiles against them.
    // A topic transport, a Sink and a dataset backend are found the same way, by their providers (finding R5.B-5),
    // so the host compiles against none of Kafka and ClickHouse. The query plane comes with wow-http.
    // The application's DataSource and MongoClient from its properties alone (decisions D310, D318), when it has
    // HikariCP or wow-mongo and no Spring Boot JDBC or MongoDB of its own.
    compileOnly("com.zaxxer:HikariCP")
    compileOnly("org.mongodb:mongodb-driver-sync")
    // The MongoDB store's pool gauge, added to the client the host or Spring Boot makes when the application
    // has wow-mongo; Spring Boot's through its settings customizer.
    compileOnly(project(":mongo"))
    compileOnly("org.springframework.boot:spring-boot-mongodb")
    // Shared ClickHouse Client auto-configuration when the application has wow-clickhouse and sets wow.clickhouse.endpoint.
    compileOnly(project(":clickhouse"))
    // CoSec is wired when the application has wow-cosec and CoSec's WebFlux module (review R5.C-12).
    compileOnly(project(":cosec"))
    compileOnly(libs.cosec.webflux)
    // Tracing and metrics are wired when the application has wow-observability (decision D174).
    compileOnly(project(":observability"))
    // Activated only when the application has it: a Bean Validation provider (D106). CosId's ids come from wow-cosid,
    // which wires itself (D171).
    compileOnly("jakarta.validation:jakarta.validation-api")
    // The node's health in Actuator (review R3.5-3): its contributors and probe groups when the application has
    // Spring Boot Actuator.
    compileOnly("org.springframework.boot:spring-boot-health")
    // The springdoc bridge (decision D233): the Wow routes join springdoc's documents when the application has it.
    compileOnly("org.springdoc:springdoc-openapi-starter-common")
    // swagger-core 3, which springdoc's BOM manages: Jackson 3, as Wow is.
    compileOnly("io.swagger.core.v3:swagger-core")
    testImplementation("org.springframework.boot:spring-boot-test")
    testImplementation(testFixtures(project(":runtime")))
    testImplementation("org.springframework.boot:spring-boot-health")
    testImplementation("org.springframework.boot:spring-boot-actuator-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-starter-validation")
    testImplementation("org.springframework.boot:spring-boot-jackson")
    testImplementation("org.springframework:spring-test")
    testImplementation("org.springdoc:springdoc-openapi-starter-webflux-api")
    testImplementation(libs.json.schema.validator)
    testImplementation(project(":manifest"))
    // The host's DataSource (decision D310).
    testImplementation("com.zaxxer:HikariCP")
    testImplementation(project(":postgres"))
    // StoreTck, the memory store's whole contract.
    testImplementation(project(":tck"))
    testImplementation(project(":mongo"))
    testImplementation(project(":kafka"))
    testImplementation(project(":cosec"))
    testImplementation(libs.cosec.webflux)
    // The real CoSec, for the public port's authorization; off in every other test (CoSecStarterSwitch).
    testImplementation(libs.cosec.spring.boot)
    testImplementation(project(":clickhouse"))
    testImplementation(project(":observability"))
    // The metadata of the Elasticsearch store's options (`wow.elasticsearch.*`), which the host's metadata lists.
    testRuntimeOnly(project(":elasticsearch"))
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    integrationTestImplementation(sourceSets["test"].output)
    integrationTestImplementation(project(":tck-containers"))
    // The store combinations with Elasticsearch (DG-6): snapshots and events search beside a log elsewhere.
    integrationTestImplementation(project(":elasticsearch"))
    integrationTestImplementation("com.zaxxer:HikariCP")
}

// Spring Boot MongoDB is the host's to compile against, never on its tests' classpaths: there its auto-configuration
// would make a MongoClient in every host test, and MongoDB would back each beside PostgreSQL. The integration test
// layer runs on its compile classpath, so the module is kept off that too.
configurations.matching { it.name.startsWith("integrationTest") }.configureEach {
    exclude(group = "org.springframework.boot", module = "spring-boot-mongodb")
}

// ConfigurationKeysTest, KeyLevelTest and KeyNamingTest read shipped manifests, configs and configuration metadata
// (#6983, #10497, #6984): a change of them alone runs the tests again, rather than leaving the cached result of the
// files before it.
tasks.named<Test>("auditTest") {
    inputs.files(rootProject.fileTree("deploy") { include("**/*.yaml", "**/*.yml", "**/*.tpl", "**/*.properties") })
        .withPropertyName("deployManifests").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    inputs.files(
        listOf("examples", "platform").map { dir ->
            rootProject.fileTree(dir) {
                include("**/*.yaml", "**/*.yml", "**/*.properties", "**/*.tpl")
                exclude(
                    "**/build/**",
                    "**/node_modules/**",
                    "**/test/**",
                    "**/tests/**",
                    "**/integrationTest/**",
                    "**/clusterTest/**",
                    "**/.*/**",
                )
            }
        },
    ).withPropertyName("shippedConfigs").withPathSensitivity(PathSensitivity.RELATIVE).ignoreEmptyDirectories()
    // KeyNamingTest and KeyLevelTest read the configuration metadata of the modules that ship their own keys, none of
    // which is on these tests' classpath (#6984): committed files, not a build's outputs, so declared as files.
    val metadataFiles = rootProject.subprojects
        .filter { it != project }
        .map { it.file("src/main/resources/META-INF/spring-configuration-metadata.json") }
        .filter { it.isFile }
    inputs.files(metadataFiles).withPropertyName("moduleMetadata").withPathSensitivity(PathSensitivity.RELATIVE)
}

// Every test class in :spring-boot:integrationTest owns ephemeral Testcontainers (random ports, no reuse),
// and the `host` CI shard runs `:spring-boot` alone. Default to 1 fork so standard 4-vCPU runners stay
// within 16 GiB RAM; wide high-memory runners can opt into parallel forks via
// -Pwow.integrationTest.maxParallelForks or WOW_INTEGRATION_TEST_MAX_PARALLEL_FORKS (still capped at CPUs/4
// and forced to 1 whenever an external MongoDB cluster is passed via -Dwow-test.mongo.url).
tasks.named<Test>("integrationTest") {
    val hasExternalMongo = !providers.systemProperty("wow-test.mongo.url").orNull.isNullOrBlank()
    val requestedForks = providers.gradleProperty("wow.integrationTest.maxParallelForks").orNull?.toIntOrNull()
        ?: providers.environmentVariable("WOW_INTEGRATION_TEST_MAX_PARALLEL_FORKS").orNull?.toIntOrNull()
        ?: 1
    val cap = if (hasExternalMongo) 1 else (Runtime.getRuntime().availableProcessors() / 4).coerceAtLeast(1)
    maxParallelForks = requestedForks.coerceIn(1, cap)
    // How many times PostgresCrashedSnapshotTest crashes PostgreSQL in each way; a drill asks for more than CI does.
    systemProperty("wow-test.crash.rounds", providers.systemProperty("wow-test.crash.rounds").orElse("2").get())
}

description = "Wow view store: the view store service on the Spring Boot host"

// The 9.x standalone view store server (view-store/wow-view-store-server) on 10.x: `./gradlew :view-store-server:run`
// starts it on the memory backend, `--args='--spring.profiles.active=postgres'` on PostgreSQL, `postgres,kafka` with the
// commands of other contexts from Kafka on localhost. Wow modules are not published before M8 (decision D88).
plugins {
    application
    id("me.ahoo.wow.service")
}

// KSP reads the `@ServiceRoute` functions of the server, lists them in the module's Manifest fragment and binds them
// in its model provider, as the domain module's aggregates and routes are (#10493).
wow {
    context = "view-store"
}

application {
    mainClass.set("me.ahoo.wow.viewstore.server.ViewStoreServerKt")
    // Silence JDK 25's restricted native-access warning from Netty (System::loadLibrary in unnamed module).
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// The service module (decision D363 ①): `me.ahoo.wow.service` merges the service's Manifest from its class path,
// writes its OpenAPI document and gates `check` on manifest/baseline.json (decision D76).
dependencies {
    implementation(project(":view-store-domain"))
    implementation("me.ahoo.wow:wow-spring-boot")
    // A Bean Validation provider: the host checks each command's constraints with it (decision D106).
    implementation("org.springframework.boot:spring-boot-starter-validation")
    // Swagger UI over the service's routes (/swagger-ui.html): the host merges Wow's document into springdoc's.
    implementation("org.springdoc:springdoc-openapi-starter-webflux-ui")
    // Actuator's health endpoint, which the host gives the node's readiness and liveness (review R3.5-3): the
    // deployment's probes read /actuator/health/readiness and /actuator/health/liveness.
    implementation("org.springframework.boot:spring-boot-health")
    implementation("org.springframework.boot:spring-boot-actuator-autoconfigure")
    // The `mongo` profile: the host runs on MongoDB when the Mongo URI is set (decision D318).
    implementation("me.ahoo.wow:wow-mongo")
    // The `postgres` profile: the host keeps the views on PostgreSQL and serves their snapshot queries there.
    implementation("me.ahoo.wow:wow-postgres")
    // The `kafka` profile: the commands other contexts send the view store (a saga's derived commands, a service's
    // command client) come in on wow.view-store.commands. Without wow.kafka.bootstrap-servers the node takes no Kafka
    // transport: in development its topics are in the JVM, elsewhere it needs none (decision D322).
    implementation("me.ahoo.wow:wow-kafka")
    // The `cosec` profile (decision D229 G-3): CoSec reads the identity the CoSec gateway forwards, and
    // the edge reads the user and the app of its scope from CoSec's security context (decisions D232, D236); CoSec
    // itself is the application's to bring.
    implementation("me.ahoo.wow:wow-cosec")
    implementation(libs.cosec.spring.boot)
    implementation(libs.cosec.webflux)
    // Traces and metrics on the node's seams (decision D174), through the OpenTelemetry Java agent when the
    // deployment attaches one, a no-op otherwise.
    implementation("me.ahoo.wow:wow-observability")
    // The pool the host makes of `spring.datasource.*` in the postgres profile (decision D310).
    runtimeOnly("com.zaxxer:HikariCP")
    implementation("io.github.oshai:kotlin-logging-jvm")
    testImplementation("me.ahoo.wow:wow-test-spring-boot")
    // CoSec's statement, for a test of the `cosec` profile, that only the gateway reaches it (IdentityHeader).
    testImplementation(libs.cosec.testkit)
    // ViewStoreDevelopmentCallersTest resolves callers of a MockServerRequest.
    testImplementation("org.springframework:spring-test")
    // The generator of the configuration metadata of the service's own keys.
    testImplementation(testFixtures(project(":spring-boot")))
    // The same contract on PostgreSQL in a container (decision D196).
    integrationTestImplementation(sourceSets["test"].output)
    integrationTestImplementation("me.ahoo.wow:wow-tck-containers")
}

// `./gradlew :view-store-server:run` is a local run: the `dev` profile joins whatever profiles `--args` activates
// (#7057), so the callers are named in the Wow-* identity headers, which the host reads in development alone (review
// A3-4), and the internal port binds the loopback interface; a deployment uses CoSec instead.
tasks.named<JavaExec>("run") {
    systemProperty("spring.profiles.include", "dev")
}

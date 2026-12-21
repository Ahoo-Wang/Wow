description = "Wow Gateway Affinity: passive mismatch-hint partition affinity LoadBalancer plugin for Spring Cloud Gateway"

dependencies {
    // Spring Cloud's versions for this module alone (D396): aligns with SCG / LoadBalancer 5.1.x.
    "wowBuildPlatform"(platform(libs.spring.cloud.dependencies))
    // Zero-allocation Partitioner.slotOf / slotOfRequest and WowHeaders / Caller constants.
    api(project(":spi"))
    // Supplied at runtime by cosec-gateway-server (or a custom Spring Cloud Gateway host).
    compileOnly("org.springframework.cloud:spring-cloud-gateway-server-webflux")
    compileOnly("org.springframework.cloud:spring-cloud-loadbalancer")
    compileOnly("org.springframework.cloud:spring-cloud-commons")
    compileOnly("org.springframework:spring-context")
    compileOnly("org.springframework:spring-webflux")
    compileOnly(libs.cosec.webflux)
    implementation("io.github.oshai:kotlin-logging-jvm")

    testImplementation(project(":runtime"))
    testImplementation(project(":http"))
    testImplementation(project(":cosec"))
    testImplementation("org.springframework.cloud:spring-cloud-gateway-server-webflux")
    testImplementation("org.springframework.cloud:spring-cloud-loadbalancer")
    testImplementation("org.springframework.cloud:spring-cloud-commons")
    testImplementation("org.springframework:spring-context")
    testImplementation("org.springframework:spring-webflux")
    testImplementation("org.springframework:spring-test")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("io.projectreactor.netty:reactor-netty-http")
    testImplementation(libs.cosec.webflux)
    testImplementation(libs.cosec.gateway)
    testImplementation(libs.cosec.jwt)
    testImplementation(libs.cosec.testkit)
    testImplementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-test")
}

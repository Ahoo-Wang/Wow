description = "Wow Reactor: Reactor adapters for the user programming model"

dependencies {
    implementation(project(":spi"))
    api("io.projectreactor:reactor-core")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    testImplementation(project(":kernel"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
}

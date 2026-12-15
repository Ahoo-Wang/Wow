/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.gradle

import me.ahoo.test.asserts.assert
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * End-to-end Gradle TestKit verification for automatic aggregate `decide`-purity detekt rules (#9279):
 * - detects clock (`Instant.now()`) and random (`kotlin.random.Random`) reads in domain sources via `detektMain`;
 * - passes on pure domain code and reuses the configuration cache;
 * - respects `wow { detektPurity = false }` opt-out;
 * - lets the project's own `detekt { config }` override individual rules without conflict.
 */
class DetektPurityFunctionalTest {
    @TempDir
    lateinit var projectDir: File

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(path: String, content: String) {
        File(projectDir, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent() + "\n")
    }

    private fun detektPluginClasspath(): List<File> =
        requireNotNull(System.getProperty("wow-test.fixture.detektPluginClasspath")) {
            "System property wow-test.fixture.detektPluginClasspath is not set."
        }.split(File.pathSeparator).filter(String::isNotBlank).map(::File)

    private fun runner(vararg tasks: String): GradleRunner {
        val base = GradleRunner.create().withPluginClasspath()
        return base
            .withProjectDir(projectDir)
            .withPluginClasspath(base.pluginClasspath + detektPluginClasspath())
            .withArguments(*tasks, "--offline", "--stacktrace")
            .forwardOutput()
    }

    private fun writeBuild(extra: String = "") {
        val daemonJdk = File(
            requireNotNull(System.getProperty("wow-test.jdk.daemon")) {
                "System property wow-test.jdk.daemon is not set."
            },
        )
        write("settings.gradle.kts", """rootProject.name = "shop"""")
        write(
            "gradle.properties",
            """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
            org.gradle.java.home=${daemonJdk.invariantSeparatorsPath}
            """,
        )
        write(
            "build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow")
                id("io.gitlab.arturbosch.detekt")
            }

            java {
                sourceCompatibility = JavaVersion.VERSION_21
                targetCompatibility = JavaVersion.VERSION_21
            }

            kotlin {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
                }
            }

            tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
                jvmTarget = "21"
            }

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                ksp(files(${classpath("wow-test.fixture.processorClasspath")}))
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
            }

            $extra
            """,
        )
    }

    private fun writeDomain(imports: String = "", body: String) {
        write(
            "src/main/kotlin/sample/Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            $imports

            @BoundedContext(name = "shop")
            object ShopContext

            @CreateAggregate
            data class AddItem(val productId: String)

            data class ItemAdded(val productId: String)

            @AggregateRoot
            class Cart(val id: String) {
                var productId: String? = null

                fun onCommand(command: AddItem): ItemAdded = ItemAdded(command.productId)

                fun onSourcing(event: ItemAdded) {
                    $body
                }
            }
            """,
        )
    }

    @Test
    @Suppress("LongMethod") // End-to-end TestKit lifecycle for #9279.
    fun `detektMain should enforce decide-purity rules automatically, support opt-out, and respect user overrides`() {
        writeBuild()

        // 1. Clock read in domain state fails detektMain automatically without any manual detekt.yml.
        writeDomain(
            imports = "import java.time.Instant",
            body = """
                productId = event.productId + Instant.now().toEpochMilli()
            """.trimIndent(),
        )
        val clockFailure = runner("detektMain").buildAndFail()
        clockFailure.task(":${DetektPurity.WRITE_CONFIG_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        clockFailure.output.assert().contains(
            "ForbiddenMethodCall",
            "A state reads no clock: the time comes from the event or the commit.",
        )

        // 2. Random import in domain state also fails detektMain via ForbiddenImport.
        writeDomain(
            imports = "import kotlin.random.Random",
            body = """
                productId = event.productId + Random.nextInt()
            """.trimIndent(),
        )
        val randomFailure = runner("detektMain").buildAndFail()
        randomFailure.output.assert().contains(
            "ForbiddenImport",
            "A state reads no random source: the event carries the value.",
        )

        // 3. Pure domain state passes detektMain and reuses the configuration cache.
        writeDomain(body = "productId = event.productId")
        val pureFirst = runner("detektMain", "--configuration-cache").build()
        pureFirst.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val pureSecond = runner("detektMain", "--configuration-cache").build()
        pureSecond.output.assert().contains("Configuration cache entry reused")

        // 4. Opting out via `wow { detektPurity = false }` disables Wow's purity rules cleanly.
        write(
            "config/empty-detekt.yml",
            """
            style:
              MaxLineLength:
                active: false
            """,
        )
        writeBuild(
            extra = """
            wow {
                detektPurity = false
            }
            extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/empty-detekt.yml"))
            }
            """.trimIndent(),
        )
        writeDomain(
            imports = "import java.time.Instant",
            body = """
                productId = event.productId + Instant.now().toEpochMilli()
            """.trimIndent(),
        )
        val optedOut = runner("detektMain").build()
        optedOut.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        optedOut.task(":${DetektPurity.WRITE_CONFIG_TASK}").assert().isNull()

        // 5. A project's own detekt.yml overrides individual rules (disabling ForbiddenMethodCall while keeping
        //    ForbiddenImport active from Wow's bundled purity config).
        write(
            "config/detekt.yml",
            """
            style:
              ForbiddenMethodCall:
                active: false
            """,
        )
        writeBuild(
            extra = """
            extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/detekt.yml"))
            }
            """.trimIndent(),
        )
        // Instant.now() is now allowed by the user's override.
        runner("detektMain").build().task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // ForbiddenImport from Wow's purity config still fires because the user config did not disable it.
        writeDomain(
            imports = "import kotlin.random.Random",
            body = """
                productId = event.productId + Random.nextInt()
            """.trimIndent(),
        )
        runner("detektMain").buildAndFail().output.assert().contains("ForbiddenImport")
    }
}

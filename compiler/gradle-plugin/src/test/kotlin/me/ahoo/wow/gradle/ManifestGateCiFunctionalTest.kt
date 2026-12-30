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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * One checkout's Manifest gate without and with the `CI` variable (Gradle TestKit): it says who writes a missing
 * baseline, whatever configuration the build reuses, and nothing about a gate that has its baseline. That a relocated
 * CI build takes the gate from a local build's cache is in [PluginRolesFunctionalTest].
 */
class ManifestGateCiFunctionalTest {
    @TempDir
    lateinit var root: File

    private val local = System.getenv() - "CI"
    private val ci = local + ("CI" to "true")
    private val baseline get() = File(root, WowPlugin.BASELINE_FILE)

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(path: String, content: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    private fun runner(environment: Map<String, String>, vararg arguments: String): GradleRunner = GradleRunner.create()
        .withProjectDir(root)
        .withPluginClasspath()
        .withEnvironment(environment)
        .withArguments(*arguments, "--offline", "--stacktrace")
        .forwardOutput()

    /** A service of one aggregate, its baseline recorded. */
    @BeforeEach
    fun service() {
        write("settings.gradle.kts", """rootProject.name = "shop"""")
        write("gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
        write(
            "build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow.service")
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
            """,
        )
        write(
            "src/main/kotlin/sample/Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "shop")
            object ShopContext

            @CreateAggregate
            data class AddItem(val productId: String)
            data class ItemAdded(val productId: String)

            @AggregateRoot
            class Cart(val id: String) {
                fun onCommand(command: AddItem): ItemAdded = ItemAdded(command.productId)
                fun onSourcing(event: ItemAdded) = Unit
            }
            """,
        )
        runner(local, WowPlugin.UPDATE_BASELINE_TASK).build()
        baseline.isFile.assert().isTrue()
    }

    @Test
    fun `a gate that passed in a local build should be up to date in CI`() {
        runner(local, "check").build().task(":${WowPlugin.CHECK_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        runner(ci, "check").build().task(":${WowPlugin.CHECK_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.UP_TO_DATE)
    }

    @Test
    fun `a configuration a local build cached should not write a missing baseline in CI`() {
        runner(local, "check", "--configuration-cache").build().output.assert()
            .contains("Configuration cache entry stored")
        baseline.delete()

        val missing = runner(ci, "check", "--configuration-cache").buildAndFail()

        // ServiceRole reads `CI` via providers.environmentVariable, so changing CI invalidates the cached
        // configuration rather than silently reusing autoInitializeBaseline=true in CI.
        missing.output.assert()
            .contains("environment variable 'CI' has changed", "project ':' has no Manifest baseline (")
            .doesNotContain("wrote the initial baseline")
        baseline.exists().assert().isFalse()
    }
}

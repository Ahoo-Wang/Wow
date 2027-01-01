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
import me.ahoo.wow.manifest.tools.ManifestJson
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Verifies #7862 item 6 in a real Gradle `generateWowManifestFragment` worker (`workers.processIsolation`):
 * all five building value-class member shapes (`F15`, `F16`, `F20`, `F32`, `S54c`) complete without any
 * `DeptId.box-impl` `IllegalAccessException`, and `F17` (`@JsonUnwrapped` on a value class) fails with Wow's
 * named refusal.
 */
class ValueClassFragmentFunctionalTest {
    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(root: File, path: String, content: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    private fun configureModule(root: File, name: String) {
        write(
            root,
            "$name/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("${WowPlugin.ID}")
            }

            version = "1.0.0"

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
    }

    @Test
    fun `generateWowManifestFragment completes all five value-class shapes and names refusal for unwrapped`(
        @TempDir root: File,
    ) {
        write(root, "settings.gradle.kts", """rootProject.name = "vc"; include("valid", "unwrapped")""")
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g\n")
        configureModule(root, "valid")
        configureModule(root, "unwrapped")
        write(root, "valid/src/main/kotlin/office/ValueClassAggregates.kt", VALID_SHAPES)
        write(root, "unwrapped/src/main/kotlin/office/UnwrappedAggregate.kt", UNWRAPPED_SHAPE)

        val valid = GradleRunner.create()
            .withProjectDir(root)
            .withPluginClasspath()
            .withArguments(":valid:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--offline", "--stacktrace")
            .build()
        valid.task(":valid:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val fragment = File(root, "valid/build/${DomainRole.FRAGMENT_DIRECTORY}").walkTopDown()
            .single { it.isFile && it.extension == "json" }
        val aggregates = ManifestJson.read(fragment).contexts.single().aggregates.map { it.name }
        aggregates.assert().containsExactlyInAnyOrder("f15_doc", "f16_doc", "f20_doc", "f32_doc", "s54c_doc")

        val unwrapped = GradleRunner.create()
            .withProjectDir(root)
            .withPluginClasspath()
            .withArguments(":unwrapped:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--offline", "--stacktrace")
            .buildAndFail()
        unwrapped.output.assert().contains(
            "office.F17State.dept",
            "is a member flattened into its owner by @JsonUnwrapped",
            "take @JsonUnwrapped off",
        )
        unwrapped.output.assert().doesNotContain("box-impl")
    }

    private companion object {
        val VALID_SHAPES = """
            package office

            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "office")
            object OfficeContext

            @JvmInline
            value class DeptId(val value: String)
            interface Owned<T> { val key: T }
            abstract class AbstractOwned<T> { abstract val key: T }

            @CreateAggregate data class Draft(val department: String)
            data class Drafted(val department: String)

            class F15State {
                @Access var dept: DeptId = DeptId("d")
                fun onSourcing(event: Drafted) = Unit
            }
            @AggregateRoot class F15Doc(private val state: F15State) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }

            class F16State(@Access internal val dept: DeptId = DeptId("d")) {
                fun onSourcing(event: Drafted) = Unit
            }
            @AggregateRoot class F16Doc(private val state: F16State) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }

            class F20State(@Access override val key: DeptId = DeptId("d")) : Owned<DeptId> {
                fun onSourcing(event: Drafted) = Unit
            }
            @AggregateRoot class F20Doc(private val state: F20State) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }

            class F32State {
                var department: String = "d"
                @Access val dept: DeptId get() = DeptId(department)
                fun onSourcing(event: Drafted) { department = event.department }
            }
            @AggregateRoot class F32Doc(private val state: F32State) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }

            class S54cState : AbstractOwned<DeptId>() {
                var department: String = "d"
                @Access override val key: DeptId get() = DeptId(department)
                fun onSourcing(event: Drafted) { department = event.department }
            }
            @AggregateRoot class S54cDoc(private val state: S54cState) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }
        """.trimIndent()

        val UNWRAPPED_SHAPE = """
            package office

            import com.fasterxml.jackson.annotation.JsonUnwrapped
            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "unwrapped")
            object UnwrappedContext

            @JvmInline
            value class DeptId(val value: String)
            @CreateAggregate data class Draft(val department: String)
            data class Drafted(val department: String)

            class F17State {
                var department: String = "d"
                @Access @get:JsonUnwrapped val dept: DeptId get() = DeptId(department)
                fun onSourcing(event: Drafted) { department = event.department }
            }
            @AggregateRoot class F17Doc(private val state: F17State) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }
        """.trimIndent()
    }
}

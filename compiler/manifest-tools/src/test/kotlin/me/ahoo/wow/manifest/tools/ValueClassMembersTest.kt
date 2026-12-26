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

package me.ahoo.wow.manifest.tools

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.StateQueryFields
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.net.URLClassLoader

/**
 * The six value-class member shapes noted in #7862 item 6 (`F15`, `F16`, `F17`, `F20`, `F32`, `S54c`): each builds
 * cleanly and serializes with [StateJson.mapper] and [WowJson.mapper] (with `F17` giving Wow's named refusal of
 * `@JsonUnwrapped` on a value class) when each dynamically compiled test classloader uses a distinct package so
 * sibling child loaders do not trip `ValueClassBoxConverter`'s JVM `'app'` loader constraint on a repeated FQN.
 */
@OptIn(ExperimentalCompilerApi::class)
class ValueClassMembersTest {
    private data class Shape(
        val id: String,
        val supertypes: String = "",
        val members: String = "",
        val extra: String = "",
        val field: String = "dept",
    )

    private fun compile(shape: Shape): Pair<URLClassLoader, Manifest> {
        val pkg = "vc.${shape.id.lowercase()}"
        val source = """
            package $pkg

            import com.fasterxml.jackson.annotation.JsonUnwrapped
            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "office")
            object OfficeContext

            @JvmInline
            value class DeptId(val value: String)

            @CreateAggregate
            data class Draft(val department: String)
            data class Drafted(val department: String)

            @AggregateRoot
            class Document(private val state: DocumentState) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }

            class DocumentState${shape.supertypes} {
                var department: String = "d"
                fun onSourcing(event: Drafted) {
                    department = event.department
                }
                ${shape.members}
            }
            ${shape.extra}
        """.trimIndent()
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Document.kt", source))
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        return loader to ManifestJson.read(fragment)
    }

    @Test
    fun `body var, internal ctor, generic overrides and computed value-class members complete and serialize`() {
        val shapes = listOf(
            Shape("F15", members = "@Access var dept: DeptId = DeptId(\"d\")"),
            Shape("F16", supertypes = "(@Access internal val dept: DeptId = DeptId(\"d\"))"),
            Shape(
                "F20",
                supertypes = "(@Access override val key: DeptId = DeptId(\"d\")) : Owned<DeptId>",
                extra = "interface Owned<T> { val key: T }",
                field = "key",
            ),
            Shape("F32", members = "@Access val dept: DeptId get() = DeptId(department)"),
            Shape(
                "S54c",
                supertypes = " : Owned<DeptId>()",
                members = "@Access override val key: DeptId get() = DeptId(department)",
                extra = "abstract class Owned<T> { abstract val key: T }",
                field = "key",
            ),
        )
        shapes.forEach { shape ->
            val (loader, fragment) = compile(shape)
            val completed = SchemaIntrospector(loader).complete(fragment)
            SchemaReferences.check(completed, "${shape.id}.json")
            StateQueryFields.problems(completed, loader).assert().describedAs(shape.id).isEmpty()
            val stateClass = loader.loadClass("vc.${shape.id.lowercase()}.DocumentState")
            val instance = stateClass.getDeclaredConstructor().newInstance()
            val expected = setOf("department", shape.field)
            StateJson.mapper.valueToTree<JsonNode>(instance).propertyNames().toSet()
                .assert().describedAs("${shape.id} StateJson").containsExactlyInAnyOrderElementsOf(expected)
            WowJson.mapper.valueToTree<JsonNode>(instance).propertyNames().toSet()
                .assert().describedAs("${shape.id} WowJson").containsExactlyInAnyOrderElementsOf(expected)
        }
    }

    @Test
    fun `unwrapped value-class getter fails with Wow named refusal rather than box-impl linkage error`() {
        val shape = Shape("F17", members = "@Access @get:JsonUnwrapped val dept: DeptId get() = DeptId(department)")
        val (loader, fragment) = compile(shape)
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(loader).complete(fragment)
        }.hasMessageContaining("Jackson does not unwrap", "DeptId")
    }
}

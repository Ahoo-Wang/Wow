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
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.io.File
import java.net.URLClassLoader

/**
 * A state that holds a Jackson tree, as a domain module's build meets it (#7940): one source run through the model
 * processor, then the generation over the processor's own fragment, constants and classes. The schema describes a
 * Jackson 3 tree as the JSON it holds, an `ObjectNode` an object, an `ArrayNode` an array, any other `JsonNode` any
 * value, with no path below the property, and the compiler's `<State>Properties` ends the property's path there too:
 * every constant names a path the state's schema holds, and the fragment completes. A Jackson 2 tree stops the
 * generation with its own remedy, not the query fields' `@JsonIgnore`. The compiler's `QueryPropertiesTreesTest` holds
 * the constants of the same shapes.
 */
@OptIn(ExperimentalCompilerApi::class)
class JacksonTreeFieldsTest {
    /** A compiled source: the classes as compiled, [loader], and the fragment the processor wrote. */
    private class Compiled(val loader: ClassLoader, val fragment: File) {
        /** The paths of the constants of [state]'s `<State>Properties`, in declaration order. */
        fun constants(state: String): List<String> {
            val type = loader.loadClass("sample.${state}Properties")
            val instance = type.getField("INSTANCE").get(null)
            return type.declaredFields.filter { it.type.name == QUERY_FIELD }.map { field ->
                field.isAccessible = true
                field.type.getMethod("getPath").invoke(field.get(instance)) as String
            }
        }

        /** The definitions of the fragment as `ManifestTools.completeFragment` completes it, checked as it checks it. */
        fun complete(): Map<String, Any?> {
            val completed = SchemaIntrospector(loader).complete(ManifestJson.read(fragment))
            SchemaReferences.check(completed, fragment.name)
            val unqueryable = StateQueryFields.problems(completed, loader)
            check(unqueryable.isEmpty()) { StateQueryFields.problem(unqueryable) }
            return completed.defs
        }
    }

    private fun compile(source: String): Compiled {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Templates.kt", source))
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        return Compiled(loader, fragment)
    }

    @Test
    fun `the fragment of a state holding Jackson trees completes, with no constant below a tree`() {
        val compiled = compile(context("TemplateState", TEMPLATE))
        val defs = compiled.complete()
        val constants = compiled.constants("TemplateState")
        constants.assert().containsExactly(
            "state.id",
            "state.audience",
            "state.optional",
            "state.tags",
            "state.tree",
            "state.text",
            "state.audiences",
            "state.lists",
            "state.own",
            "state.filter",
            "state.filter.audience",
            "state.filter.label",
        )
        StateFields.of(Manifest.schemaRef("sample.TemplateState"), defs).map { it.path }.assert()
            .containsExactlyInAnyOrderElementsOf(constants)
    }

    @Test
    fun `a state holding a Jackson 2 tree stops the generation on the tree, its constant the property's alone`() {
        val compiled = compile(context("LegacyState", LEGACY))
        compiled.constants("LegacyState").assert().containsExactly("state.id", "state.audience")
        assertThrownBy<IllegalStateException> { compiled.complete() }
            .hasMessageContaining("com.fasterxml.jackson.databind.node.ObjectNode, a Jackson 2 tree")
            .hasMessageNotContaining("@JsonIgnore")
    }

    private companion object {
        const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"

        /** The state of #7940 and the other trees, held directly, nullable, as an element, extended and nested. */
        val TEMPLATE = """
            import tools.jackson.databind.JsonNode
            import tools.jackson.databind.node.ArrayNode
            import tools.jackson.databind.node.JsonNodeFactory
            import tools.jackson.databind.node.ObjectNode
            import tools.jackson.databind.node.StringNode

            class Audience : ObjectNode(JsonNodeFactory.instance)

            class Filter {
                var audience: ObjectNode = JsonNodeFactory.instance.objectNode()
                var label: String = ""
            }

            interface ITemplateContent {
                val audience: ObjectNode
            }

            class TemplateState(val id: String) : ITemplateContent {
                override var audience: ObjectNode = JsonNodeFactory.instance.objectNode()
                    private set
                var optional: ObjectNode? = null
                var tags: ArrayNode = JsonNodeFactory.instance.arrayNode()
                var tree: JsonNode? = null
                var text: StringNode = JsonNodeFactory.instance.stringNode("")
                var audiences: List<ObjectNode> = emptyList()
                var lists: Set<ArrayNode?> = emptySet()
                var own: Audience? = null
                var filter: Filter = Filter()
                fun onSourcing(event: Drafted) = Unit
            }
        """.trimIndent()

        /** A state holding Jackson 2's tree, which Wow's JSON, Jackson 3's, writes as a bean of its getters. */
        val LEGACY = """
            import com.fasterxml.jackson.databind.node.ObjectNode

            class LegacyState(val id: String) {
                var audience: ObjectNode? = null
                fun onSourcing(event: Drafted) = Unit
            }
        """.trimIndent()

        /** A context of one aggregate whose state is [state], declared in [declarations]. */
        fun context(state: String, declarations: String): String {
            val imports = declarations.lines().takeWhile { it.startsWith("import ") || it.isBlank() }
            val body = declarations.lines().drop(imports.size)
            return """
                |package sample
                |
                |import me.ahoo.wow.api.annotation.AggregateRoot
                |import me.ahoo.wow.api.annotation.BoundedContext
                |import me.ahoo.wow.api.annotation.CreateAggregate
                |${imports.filter { it.isNotBlank() }.joinToString("\n|")}
                |
                |@BoundedContext(name = "templates")
                |object TemplatesContext
                |
                |@CreateAggregate
                |data class Draft(val title: String)
                |data class Drafted(val title: String)
                |
                |@AggregateRoot
                |class Template(private val state: $state) {
                |    fun onCommand(command: Draft): Drafted = Drafted(command.title)
                |}
                |
                |${body.joinToString("\n|")}
            """.trimMargin()
        }
    }
}

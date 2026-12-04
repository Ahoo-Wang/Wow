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

package me.ahoo.wow.compiler.model

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * `<State>Properties` ends a path at a property of a Jackson tree (#7940): a class whose supertypes reach Jackson's
 * `JsonNode`, a concrete `ObjectNode`, `ArrayNode` or value node as much as the abstract `JsonNode`, decided by the
 * type relation and not by a package. Jackson 3 writes a tree as the JSON it holds, which the state's schema describes
 * with no path below the property; a Jackson 2 tree is a leaf too, where the Manifest's generator stops. The property
 * keeps its own constant, and none names a bean getter of the tree (`empty`, `nodeType`). The manifest tools'
 * `JacksonTreeFieldsTest` runs the same shapes through the processor and the generation.
 */
@OptIn(ExperimentalCompilerApi::class)
class QueryPropertiesTreesTest {
    /**
     * Jackson 2's tree, stubbed by its names: the compiler's class path holds Jackson 3 alone, and the processor
     * reads a tree by its supertypes' names, which the stubs carry as Jackson 2's own classes do.
     */
    private val jackson2 = listOf(
        SourceFile.java(
            "JsonNode.java",
            """
            package com.fasterxml.jackson.databind;

            public abstract class JsonNode {
                public boolean isEmpty() { return true; }
                public String getNodeType() { return "OBJECT"; }
            }
            """.trimIndent(),
        ),
        SourceFile.java(
            "ObjectNode.java",
            """
            package com.fasterxml.jackson.databind.node;

            public class ObjectNode extends com.fasterxml.jackson.databind.JsonNode {}
            """.trimIndent(),
        ),
    )

    private val states = SourceFile.kotlin(
        "States.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import tools.jackson.databind.JsonNode
        import tools.jackson.databind.node.ArrayNode
        import tools.jackson.databind.node.JsonNodeFactory
        import tools.jackson.databind.node.ObjectNode
        import tools.jackson.databind.node.StringNode

        typealias Raw = ObjectNode

        /** An application's class extending a tree is a tree: its supertypes reach JsonNode. */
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
            var raw: Raw? = null
            var own: Audience? = null
            var filter: Filter = Filter()
            var legacy: com.fasterxml.jackson.databind.node.ObjectNode? = null
            fun onSourcing(event: TemplateDone) = Unit
        }

        data class TemplateDo(val n: Int)
        data class TemplateDone(val n: Int)

        @AggregateRoot
        class Template(private val state: TemplateState) {
            fun onCommand(command: TemplateDo): TemplateDone = TemplateDone(1)
        }
        """.trimIndent(),
    )

    private val result: JvmCompilationResult by lazy {
        val (_, result) = compileModelAgainst(
            "generate",
            listOf(compileLibrary(*jackson2.toTypedArray())),
            ManifestFragmentFixtures.context,
            states,
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result
    }

    @Test
    fun `a Jackson tree ends its property's path, held directly, nullable, as an element, aliased or nested`() {
        result.paths("sample.TemplateStateProperties").assert().isEqualTo(
            listOf(
                "state.id",
                "state.audience",
                "state.optional",
                "state.tags",
                "state.tree",
                "state.text",
                "state.audiences",
                "state.lists",
                "state.raw",
                "state.own",
                "state.filter",
                "state.filter.audience",
                "state.filter.label",
                "state.legacy",
            ),
        )
    }

    /** The paths of the generated object's own constants, in declaration order. */
    private fun JvmCompilationResult.paths(name: String): List<String> {
        val type = classLoader.loadClass(name)
        val instance = type.getField("INSTANCE").get(null)
        val queryField = classLoader.loadClass("me.ahoo.wow.api.query.QueryField")
        val path = queryField.getMethod("getPath")
        return type.declaredFields.filter { it.type == queryField }.map { field ->
            field.isAccessible = true
            path.invoke(field.get(instance)) as String
        }
    }
}

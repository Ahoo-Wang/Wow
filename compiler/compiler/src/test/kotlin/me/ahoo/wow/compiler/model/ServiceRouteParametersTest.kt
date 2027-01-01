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

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * A service route's parameters are bound as the Manifest describes them and as the aggregate side resolves its own
 * (#7518): a nullable body is read as nullable, a default the generated binding cannot honour is refused, and a
 * Jackson 2 tree, which Wow's JSON cannot read or write as the JSON it holds, is refused as everywhere else.
 */
@OptIn(ExperimentalCompilerApi::class)
class ServiceRouteParametersTest {
    private val options = modelOptions(module = "shop-server")

    /** Routes of a nullable body and of a non-null one. */
    private val bodyRoutes = SourceFile.kotlin(
        "BodyRoutes.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.ServiceRoute

        data class Item(val id: String)

        class BodyRoutes {
            @ServiceRoute(method = RouteMethod.POST, path = "find")
            suspend fun find(item: Item?): Item? = item

            @ServiceRoute(method = RouteMethod.POST, path = "add")
            suspend fun add(item: Item): Item = item
        }
        """.trimIndent(),
    )

    /** A call of each, its body read as the edge reads one: JSON null, a nullable type's value, else malformed. */
    private val bodyScenario = SourceFile.kotlin(
        "BodyScenario.kt",
        """
        package sample

        import kotlinx.coroutines.runBlocking
        import me.ahoo.wow.kernel.Dependencies
        import me.ahoo.wow.kernel.route.MalformedRouteRequestException
        import kotlin.reflect.KClass
        import kotlin.reflect.KType

        @OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)
        object NullCall : me.ahoo.wow.api.route.RouteCall {
            @OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)
            override val caller = me.ahoo.wow.api.caller.Caller(tenantId = "t1")
            override val tenantId: String = "t1"
            override val scope = me.ahoo.wow.api.aggregate.Scope.NONE
            override val requestId: String = "r1"
            override val commands: me.ahoo.wow.api.client.CommandClient get() = error("no commands")
            override val queries: me.ahoo.wow.api.read.Queries get() = error("no queries")
            override val freshness: me.ahoo.wow.api.read.FreshnessListener = me.ahoo.wow.api.read.FreshnessListener { }
        }

        object NullBody : me.ahoo.wow.kernel.route.RouteRequest {
            override fun <T : Any> path(name: String, type: KClass<T>): T = error("no path")
            override fun <T : Any> query(name: String, type: KClass<T>): T? = null
            @Suppress("UNCHECKED_CAST")
            override fun <T> body(type: KType): T =
                if (type.isMarkedNullable) null as T
                else throw MalformedRouteRequestException("body", "null for ${'$'}type")
        }

        fun run(): String = runBlocking {
            val handlers = ShopServerModelProvider().routes(Dependencies.of(BodyRoutes())).associateBy { it.name }
            val answers = mutableListOf<String>()
            for (name in listOf("find", "add")) {
                answers += try {
                    "${'$'}name: " + handlers.getValue(name).handle(NullCall, NullBody)
                } catch (malformed: MalformedRouteRequestException) {
                    "${'$'}name: ${'$'}{malformed.message}"
                }
            }
            answers.joinToString(" | ")
        }
        """.trimIndent(),
    )

    @Test
    fun `a nullable body should be read as nullable, so a JSON null reaches the function`() {
        val (_, result) = compileModel("generate", options, bodyRoutes, bodyScenario)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.classLoader.loadClass("sample.BodyScenarioKt").getMethod("run").invoke(null).assert()
            .isEqualTo("find: null | add: null for sample.Item")
    }

    /** The messages of compiling one route, `@ServiceRoute(<route>) suspend fun <function>`, which should fail. */
    private fun refused(route: String, function: String): String {
        val routes = SourceFile.kotlin(
            "DefaultRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.RouteQuery
            import me.ahoo.wow.api.annotation.ServiceRoute
            import me.ahoo.wow.api.route.RouteCall

            data class Item(val id: String)

            class DefaultRoutes {
                @ServiceRoute($route)
                suspend fun $function
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, routes)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        return result.messages
    }

    @Test
    fun `a default value on a query parameter should fail the compilation, saying how to take one`() {
        refused(
            "method = RouteMethod.GET, path = \"items\"",
            "list(@RouteQuery size: Int = 20): List<Item> = emptyList()",
        )
            .assert()
            .contains("service route DefaultRoutes.list: query parameter size has a default value")
            .contains("declare it nullable and take the default in the function (size ?: …)")
    }

    @Test
    fun `a default value on a path variable should fail the compilation, saying to remove it`() {
        refused("method = RouteMethod.GET, path = \"items/{id}\"", "one(id: String = \"a\"): Item = Item(id)")
            .assert()
            .contains("service route DefaultRoutes.one: path variable {id} has a default value")
            .contains("a path variable is always given: remove the default")
    }

    @Test
    fun `a default value on the body should fail the compilation, saying how to take one`() {
        refused("method = RouteMethod.POST, path = \"items\"", "add(item: Item = Item(\"a\")): Item = item")
            .assert()
            .contains("service route DefaultRoutes.add: body item has a default value")
            .contains("declare it nullable and take the default in the function (item ?: …)")
    }

    @Test
    fun `a default value on the RouteCall should fail the compilation, saying to remove it`() {
        refused(
            "method = RouteMethod.GET, path = \"me\"",
            "me(call: RouteCall = error(\"no call\")): Item = Item(\"a\")",
        )
            .assert()
            .contains("service route DefaultRoutes.me: the RouteCall call has a default value")
            .contains("the call is always given: remove the default")
    }

    @Test
    fun `a Jackson 2 tree as a body or an answer should fail the compilation, as it does everywhere else`() {
        // Jackson 2's tree, by its name alone: the resolver reads the type's qualified name.
        val jackson2 = SourceFile.kotlin(
            "Jackson2.kt",
            """
            package com.fasterxml.jackson.databind.node

            class ObjectNode
            """.trimIndent(),
        )
        val routes = SourceFile.kotlin(
            "TreeRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute

            data class Item(val id: String)

            class TreeRoutes {
                @ServiceRoute(method = RouteMethod.POST, path = "relay")
                suspend fun relay(body: com.fasterxml.jackson.databind.node.ObjectNode): Item = Item("a")

                @ServiceRoute(method = RouteMethod.GET, path = "tree")
                suspend fun tree(): com.fasterxml.jackson.databind.node.ObjectNode = error("no")

                @ServiceRoute(method = RouteMethod.PUT, path = "trees")
                suspend fun trees(body: List<com.fasterxml.jackson.databind.node.ObjectNode>): Item = Item("b")
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, jackson2, routes)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        val tree = "com.fasterxml.jackson.databind.node.ObjectNode"
        result.messages.assert()
            .contains("service route TreeRoutes.relay: its body is a $tree, a Jackson 2 tree")
            .contains("service route TreeRoutes.tree: its answer is a $tree, a Jackson 2 tree")
            // An item of a collection is one too.
            .contains("service route TreeRoutes.trees: its body is a kotlin.collections.List<$tree>, a Jackson 2 tree")
    }
}

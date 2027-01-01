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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * Decision D359: a `@ServiceRoute` function is listed in its context's fragment, with its parameters and the schema
 * references of its body and its answer, and bound in the module's model provider, which calls it on the instance
 * the host's dependencies hold with each parameter read as the function's type.
 */
@OptIn(ExperimentalCompilerApi::class)
class ServiceRouteTest {
    private val options = modelOptions(module = "shop-server")

    private val routes = SourceFile.kotlin(
        "Routes.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.RouteQuery
        import me.ahoo.wow.api.annotation.ServiceRoute
        import me.ahoo.wow.api.route.RouteCall

        enum class Period { DAY, WEEK }
        data class Summary(val day: String, val period: Period?, val limit: Int)
        data class Note(val text: String)

        /** The shop's own routes. */
        class ShopRoutes {
            /** The summary of a day. */
            @ServiceRoute(method = RouteMethod.GET, path = "summaries/{day}", errors = ["shop.summary.closed"])
            suspend fun summary(call: RouteCall, day: String, @RouteQuery period: Period?, @RouteQuery limit: Int): Summary =
                Summary(day + "@" + call.tenantId, period, limit)

            @ServiceRoute(method = RouteMethod.POST, path = "notes", name = "addNote")
            suspend fun add(note: Note) = Unit

            @ServiceRoute(method = RouteMethod.PUT, path = "notes")
            suspend fun replace(notes: Set<Note>): List<Note> = notes.sortedBy { it.text }

            @ServiceRoute(method = RouteMethod.POST, path = "relay")
            suspend fun relay(body: tools.jackson.databind.node.ObjectNode): tools.jackson.databind.node.ObjectNode = body
        }
        """.trimIndent(),
    )

    private val scenario = SourceFile.kotlin(
        "Scenario.kt",
        """
        package sample

        import kotlin.reflect.KClass
        import kotlin.reflect.KType
        import kotlinx.coroutines.runBlocking
        import me.ahoo.wow.api.aggregate.Scope
        import me.ahoo.wow.api.caller.Caller
        import me.ahoo.wow.api.client.CommandClient
        import me.ahoo.wow.api.route.RouteCall
        import me.ahoo.wow.kernel.Dependencies
        import me.ahoo.wow.kernel.route.RouteRequest

        class Request(private val values: Map<String, String>) : RouteRequest {
            @Suppress("UNCHECKED_CAST")
            private fun <T : Any> read(value: String, type: KClass<T>): T = when (type) {
                Int::class -> value.toInt() as T
                Period::class -> Period.valueOf(value) as T
                else -> value as T
            }
            override fun <T : Any> path(name: String, type: KClass<T>): T = read(values.getValue(name), type)
            override fun <T : Any> query(name: String, type: KClass<T>): T? = values[name]?.let { read(it, type) }
            @Suppress("UNCHECKED_CAST")
            override fun <T> body(type: KType): T = Note(values.getValue("body")) as T
        }

        // A call of the test's own: implementing RouteCall is Wow's, so the fake opts in.
        @OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)
        object Call : RouteCall {
            @OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)
            override val caller: Caller = Caller(tenantId = "t1")
            override val tenantId: String = "t1"
            override val scope: Scope = Scope.NONE
            override val requestId: String = "r1"
            override val commands: CommandClient get() = error("no commands")
            override val queries: me.ahoo.wow.api.read.Queries get() = error("no queries")
            override val freshness: me.ahoo.wow.api.read.FreshnessListener = me.ahoo.wow.api.read.FreshnessListener { }
        }

        fun run(): String = runBlocking {
            val handlers = ShopServerModelProvider().routes(Dependencies.of(ShopRoutes()))
            val summary = handlers.single { it.name == "summary" }
            listOf(
                handlers.map { it.context + "." + it.name }.toString(),
                summary.handle(Call, Request(mapOf("day" to "mon", "period" to "WEEK", "limit" to "3"))).toString(),
                summary.handle(Call, Request(mapOf("day" to "mon", "limit" to "3"))).toString(),
                runCatching { summary.handle(Call, Request(mapOf("day" to "mon"))) }.exceptionOrNull()?.message.toString(),
                handlers.single { it.name == "addNote" }.handle(Call, Request(mapOf("body" to "hi"))).toString(),
            ).joinToString("\n")
        }
        """.trimIndent(),
    )

    @Test
    fun `a service route is listed in the fragment and bound in the model provider`() {
        val (compilation, result) = compileModel("generate", options, routes, scenario)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.classLoader.loadClass("sample.ScenarioKt").getMethod("run").invoke(null).assert().isEqualTo(
            listOf(
                "[shop.addNote, shop.relay, shop.replace, shop.summary]",
                "Summary(day=mon@t1, period=WEEK, limit=3)",
                "Summary(day=mon@t1, period=null, limit=3)",
                "The query parameter limit is required.",
                "kotlin.Unit",
            ).joinToString("\n"),
        )
        val file = compilation.workingDir.walkTopDown().first { it.isFile && it.name == "shop-server.json" }
        val context = ManifestFragmentFixtures.read(file).contexts.single()
        context.aggregates.assert().isEmpty()
        context.routes.assert().containsExactly(
            ServiceRouteManifest(
                name = "addNote",
                route = RouteManifest("POST", "/shop/notes"),
                request = Manifest.refSchema("sample.Note"),
            ),
            ServiceRouteManifest(
                name = "relay",
                route = RouteManifest("POST", "/shop/relay"),
                request = mapOf("type" to "object"),
                response = mapOf("type" to "object"),
            ),
            ServiceRouteManifest(
                name = "replace",
                route = RouteManifest("PUT", "/shop/notes"),
                request = Manifest.arraySchema(Manifest.refSchema("sample.Note"), unique = true),
                response = Manifest.arraySchema(Manifest.refSchema("sample.Note")),
            ),
            ServiceRouteManifest(
                name = "summary",
                route = RouteManifest("GET", "/shop/summaries/{day}"),
                parameters = listOf(
                    RouteParameterManifest("day", RouteParameterManifest.Location.PATH, mapOf("type" to "string")),
                    RouteParameterManifest(
                        "period",
                        RouteParameterManifest.Location.QUERY,
                        mapOf("type" to "string", "enum" to listOf("DAY", "WEEK")),
                        required = false,
                    ),
                    RouteParameterManifest(
                        "limit",
                        RouteParameterManifest.Location.QUERY,
                        mapOf("type" to "integer", "format" to "int32"),
                        required = true,
                    ),
                ),
                response = Manifest.refSchema("sample.Summary"),
                errors = listOf("shop.summary.closed"),
                description = "The summary of a day.",
            ),
        )
    }

    /** Routes of nullable bodies, items and answers, and a call of one that echoes a list holding null. */
    private val itemRoutes = SourceFile.kotlin(
        "NullableRoutes.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.ServiceRoute

        data class Item(val id: String)

        class ItemRoutes {
            @ServiceRoute(method = RouteMethod.POST, path = "echo")
            suspend fun echo(items: List<Item?>): List<Item?> = items

            @ServiceRoute(method = RouteMethod.PUT, path = "tags")
            suspend fun tags(items: Set<Item?>?): Set<Item> = items.orEmpty().filterNotNull().toSet()

            @ServiceRoute(method = RouteMethod.POST, path = "find")
            suspend fun find(item: Item?): Item? = item
        }
        """.trimIndent(),
    )
    private val itemScenario = SourceFile.kotlin(
        "NullableScenario.kt",
        """
        package sample

        import kotlinx.coroutines.runBlocking
        import me.ahoo.wow.kernel.Dependencies
        import kotlin.reflect.KClass
        import kotlin.reflect.KType

        @OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)
        object ItemCall : me.ahoo.wow.api.route.RouteCall {
            @OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)
            override val caller = me.ahoo.wow.api.caller.Caller(tenantId = "t1")
            override val tenantId: String = "t1"
            override val scope = me.ahoo.wow.api.aggregate.Scope.NONE
            override val requestId: String = "r1"
            override val commands: me.ahoo.wow.api.client.CommandClient get() = error("no commands")
            override val queries: me.ahoo.wow.api.read.Queries get() = error("no queries")
            override val freshness: me.ahoo.wow.api.read.FreshnessListener = me.ahoo.wow.api.read.FreshnessListener { }
        }

        object Items : me.ahoo.wow.kernel.route.RouteRequest {
            override fun <T : Any> path(name: String, type: KClass<T>): T = error("no path")
            override fun <T : Any> query(name: String, type: KClass<T>): T? = null
            @Suppress("UNCHECKED_CAST")
            override fun <T> body(type: KType): T = listOf(null, Item("one")) as T
        }

        fun run(): String = runBlocking {
            val echo = ShopServerModelProvider().routes(Dependencies.of(ItemRoutes())).single { it.name == "echo" }
            echo.handle(ItemCall, Items).toString()
        }
        """.trimIndent(),
    )

    @Test
    fun `a nullable body or item should accept null in the fragment, and a nullable answer be its value's`() {
        val (compilation, result) = compileModel("generate", options, itemRoutes, itemScenario)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.classLoader.loadClass("sample.NullableScenarioKt").getMethod("run").invoke(null).assert()
            .isEqualTo("[null, Item(id=one)]")
        val file = compilation.workingDir.walkTopDown().first { it.isFile && it.name == "shop-server.json" }
        val routes = ManifestFragmentFixtures.read(file).contexts.single().routes
            .associateBy { it.name }
        val item = Manifest.refSchema("sample.Item")
        val nullableItem = mapOf("anyOf" to listOf(mapOf("type" to "null"), item))
        routes.getValue("echo").request.assert().isEqualTo(Manifest.arraySchema(nullableItem))
        routes.getValue("echo").response.assert().isEqualTo(Manifest.arraySchema(nullableItem))
        routes.getValue("tags").request.assert().isEqualTo(
            mapOf("type" to listOf("array", "null"), "items" to nullableItem, "uniqueItems" to true),
        )
        // A non-null item keeps its non-null contract.
        routes.getValue("tags").response.assert().isEqualTo(Manifest.arraySchema(item, unique = true))
        // A body of JSON null reads as null; a null answer is 204, no body: the response is optional.
        routes.getValue("find").request.assert().isEqualTo(nullableItem)
        routes.getValue("find").response.assert().isEqualTo(item)
        routes.getValue("find").responseOptional.assert().isTrue()
        routes.getValue("echo").responseOptional.assert().isFalse()
        routes.getValue("tags").responseOptional.assert().isFalse()
    }

    @Test
    fun `a collection of ObjectNode should emit the inline object tree schema, never a dangling ref`() {
        val treeRoutes = SourceFile.kotlin(
            "TreeCollectionRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute
            import tools.jackson.databind.node.ObjectNode

            class TreeCollectionRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "list")
                suspend fun listItems(): List<ObjectNode> = emptyList()

                @ServiceRoute(method = RouteMethod.POST, path = "set")
                suspend fun uniqueItems(body: Set<ObjectNode>): Set<ObjectNode> = body

                @ServiceRoute(method = RouteMethod.PUT, path = "bag")
                suspend fun bagItems(body: Collection<ObjectNode?>): Collection<ObjectNode> = body.filterNotNull()
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, treeRoutes)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val file = compilation.workingDir.walkTopDown().first { it.isFile && it.name == "shop-server.json" }
        file.readText().assert().doesNotContain("tools.jackson.databind.node.ObjectNode")
        val parsed = ManifestFragmentFixtures.read(file)
        parsed.defs.assert().isEmpty()
        val routes = parsed.contexts.single().routes.associateBy { it.name }
        val tree = mapOf("type" to "object")
        routes.getValue("listItems").response.assert().isEqualTo(Manifest.arraySchema(tree))
        routes.getValue("uniqueItems").request.assert().isEqualTo(Manifest.arraySchema(tree, unique = true))
        routes.getValue("uniqueItems").response.assert().isEqualTo(Manifest.arraySchema(tree, unique = true))
        routes.getValue("bagItems").request.assert().isEqualTo(
            Manifest.arraySchema(mapOf("type" to listOf("object", "null"))),
        )
        routes.getValue("bagItems").response.assert().isEqualTo(Manifest.arraySchema(tree))
    }

    @Test
    fun `a route that binds wrongly, streams or answers a collection should fail the compilation`() {
        val broken = SourceFile.kotlin(
            "Broken.kt",
            """
            package sample

            import kotlinx.coroutines.flow.Flow
            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.RouteQuery
            import me.ahoo.wow.api.annotation.ServiceRoute

            data class Item(val id: String)

            class Broken {
                @ServiceRoute(method = RouteMethod.GET, path = "items/{id}")
                suspend fun unbound(other: String): Item = Item(other)

                @ServiceRoute(method = RouteMethod.GET, path = "items")
                suspend fun list(): Map<String, Item> = emptyMap()

                @ServiceRoute(method = RouteMethod.GET, path = "stream")
                suspend fun stream(): Flow<Item> = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "names")
                suspend fun names(): List<String> = emptyList()

                @ServiceRoute(method = RouteMethod.GET, path = "tree")
                suspend fun tree(): tools.jackson.databind.JsonNode = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "/lead")
                fun blocking(@RouteQuery item: Item): Item = item

                @ServiceRoute(method = RouteMethod.GET, path = "trail/")
                suspend fun trail(): Item = error("no")
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("path variable {id} binds no parameter")
            .contains("parameter other binds nothing, and a GET takes no body")
            .contains("its answer is a kotlin.collections.Map<kotlin.String, sample.Item>")
            .contains("its answer is a kotlinx.coroutines.flow.Flow<sample.Item>")
            // A collection of no class of its own: its items have no schema to refer to.
            .contains("its answer is a kotlin.collections.List<kotlin.String>")
            .contains("its answer is a tools.jackson.databind.JsonNode")
            .contains("Broken.blocking is not a suspend function")
            .contains("has path '/lead'")
            // A trailing slash is an empty last segment: a route CoSec would refuse every request of but one shape.
            .contains("has path 'trail/'")
            .contains("query parameter item is a sample.Item")
    }

    @Test
    fun `a route that is no member, misnamed, binds twice or is declared twice should fail the compilation`() {
        val broken = SourceFile.kotlin(
            "Twice.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute
            import me.ahoo.wow.api.route.RouteCall

            data class Item(val id: String)

            @ServiceRoute(method = RouteMethod.GET, path = "loose")
            suspend fun loose(): Item = Item("x")

            class Twice {
                @ServiceRoute(method = RouteMethod.POST, path = "items/{id}/{id}", name = "Bad_Name")
                suspend fun twice(id: String?, first: Item, second: Item, a: RouteCall, b: RouteCall): Item = first

                @ServiceRoute(method = RouteMethod.GET, path = "a")
                suspend fun same(): Item = Item("a")

                @ServiceRoute(method = RouteMethod.GET, path = "b", name = "same")
                suspend fun other(): Item = Item("b")

                @ServiceRoute(method = RouteMethod.GET, path = "c")
                suspend fun scalars(@me.ahoo.wow.api.annotation.RouteQuery n: Long, @me.ahoo.wow.api.annotation.RouteQuery d: Double?, @me.ahoo.wow.api.annotation.RouteQuery b: Boolean?): Item = Item("c")
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("is not a member of a class")
            .contains("is named Bad_Name")
            .contains("names the path variable {id} twice")
            .contains("path variable {id} is nullable")
            .contains("takes two bodies")
            .contains("takes two RouteCalls")
            .contains("service route same is declared twice")
            .doesNotContain("scalars")
    }

    @Suppress("LongMethod") // Aliased service route fixture and Manifest checks, whole.
    @Test
    fun `typealiases on service route bodies, answers, collections, trees and parameters should match their targets`() {
        val aliasedRoutes = SourceFile.kotlin(
            "AliasedRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.RouteQuery
            import me.ahoo.wow.api.annotation.ServiceRoute
            import me.ahoo.wow.api.route.RouteCall
            import tools.jackson.databind.node.ObjectNode

            data class RouteItem(val sku: String)

            typealias Items = List<RouteItem>
            typealias Boxed<T> = Set<T>
            typealias MaybeItem = RouteItem?
            typealias NullableItems = List<MaybeItem>?
            typealias TreeAlias = ObjectNode
            typealias TreeList = List<TreeAlias>
            typealias Amount = Int
            typealias OptionalAmount = Int?
            typealias MyCall = RouteCall
            typealias NoAnswer = Unit

            class AliasedRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "items")
                suspend fun listItems(): Items = emptyList()

                @ServiceRoute(method = RouteMethod.POST, path = "items")
                suspend fun addItems(items: Items): Items = items

                @ServiceRoute(method = RouteMethod.PUT, path = "boxed")
                suspend fun boxed(items: Boxed<RouteItem>): Boxed<MaybeItem> = items

                @ServiceRoute(method = RouteMethod.POST, path = "nullable")
                suspend fun nullable(items: NullableItems): NullableItems = items

                @ServiceRoute(method = RouteMethod.POST, path = "trees")
                suspend fun trees(body: TreeAlias): TreeList = listOf(body)

                @ServiceRoute(method = RouteMethod.GET, path = "count/{amount}")
                suspend fun count(call: MyCall, amount: Amount, @RouteQuery limit: OptionalAmount): NoAnswer = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, aliasedRoutes)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val file = compilation.workingDir.walkTopDown().first { it.isFile && it.name == "shop-server.json" }
        val routes = ManifestFragmentFixtures.read(file).contexts.single().routes.associateBy { it.name }
        val item = Manifest.refSchema("sample.RouteItem")
        val nullableItem = Manifest.nullableSchema(item)
        val tree = mapOf("type" to "object")

        routes.getValue("listItems").response.assert().isEqualTo(Manifest.arraySchema(item))
        routes.getValue("addItems").request.assert().isEqualTo(Manifest.arraySchema(item))
        routes.getValue("addItems").response.assert().isEqualTo(Manifest.arraySchema(item))
        routes.getValue("boxed").request.assert().isEqualTo(Manifest.arraySchema(item, unique = true))
        routes.getValue("boxed").response.assert().isEqualTo(Manifest.arraySchema(nullableItem, unique = true))
        routes.getValue("nullable").request.assert()
            .isEqualTo(Manifest.nullableSchema(Manifest.arraySchema(nullableItem)))
        routes.getValue("nullable").response.assert().isEqualTo(Manifest.arraySchema(nullableItem))
        routes.getValue("nullable").responseOptional.assert().isTrue()
        routes.getValue("trees").request.assert().isEqualTo(tree)
        routes.getValue("trees").response.assert().isEqualTo(Manifest.arraySchema(tree))
        val count = routes.getValue("count")
        count.response.assert().isNull()
        count.responseOptional.assert().isFalse()
        count.parameters.assert().containsExactly(
            RouteParameterManifest(
                "amount",
                RouteParameterManifest.Location.PATH,
                mapOf("type" to "integer", "format" to "int32")
            ),
            RouteParameterManifest(
                "limit",
                RouteParameterManifest.Location.QUERY,
                mapOf("type" to "integer", "format" to "int32"),
                required = false
            ),
        )
    }

    @Test
    fun `typealiases of forbidden route types should be refused as their target types are`() {
        val jackson2 = SourceFile.kotlin(
            "Jackson2Stub.kt",
            """
            package com.fasterxml.jackson.databind.node

            class ObjectNode
            """.trimIndent(),
        )
        val broken = SourceFile.kotlin(
            "ForbiddenAliasedRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute

            interface LooseAnswer
            typealias Amount = Int
            typealias LooseAlias = LooseAnswer
            typealias NullableId = String?
            typealias LegacyNode = com.fasterxml.jackson.databind.node.ObjectNode
            typealias LegacyList = List<LegacyNode>

            class ForbiddenAliasedRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "amount")
                suspend fun amount(): Amount = 1

                @ServiceRoute(method = RouteMethod.POST, path = "amount")
                suspend fun setAmount(amount: Amount) = Unit

                @ServiceRoute(method = RouteMethod.GET, path = "loose")
                suspend fun loose(): LooseAlias = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "by/{id}")
                suspend fun byId(id: NullableId) = Unit

                @ServiceRoute(method = RouteMethod.GET, path = "legacy")
                suspend fun legacy(): LegacyNode = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "legacy-list")
                suspend fun legacyList(): LegacyList = emptyList()
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, jackson2, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("ForbiddenAliasedRoutes.amount: its answer is a kotlin.Int")
            .contains("ForbiddenAliasedRoutes.setAmount: its body is a kotlin.Int")
            .contains("ForbiddenAliasedRoutes.loose: its answer is a sample.LooseAnswer")
            .contains("ForbiddenAliasedRoutes.byId: path variable {id} is nullable")
            .contains(
                "ForbiddenAliasedRoutes.legacy: its answer is a com.fasterxml.jackson.databind.node.ObjectNode, a Jackson 2 tree"
            )
            .contains(
                "ForbiddenAliasedRoutes.legacyList: its answer is a kotlin.collections.List<sample.LegacyNode>, a Jackson 2 tree"
            )
    }

    @Suppress("LongMethod") // Non-ObjectNode Jackson tree fixtures and assertions, whole.
    @Test
    fun `Jackson JsonNode subclasses other than ObjectNode should be refused bare, in collections, and through aliases`() {
        val broken = SourceFile.kotlin(
            "TreeNodeRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute
            import tools.jackson.databind.node.ArrayNode
            import tools.jackson.databind.node.BaseJsonNode
            import tools.jackson.databind.node.BooleanNode
            import tools.jackson.databind.node.IntNode
            import tools.jackson.databind.node.JsonNodeFactory
            import tools.jackson.databind.node.NullNode
            import tools.jackson.databind.node.ObjectNode
            import tools.jackson.databind.node.POJONode
            import tools.jackson.databind.node.StringNode
            import tools.jackson.databind.node.ValueNode

            typealias NodeArrayAlias = ArrayNode
            class CustomObjectNode : ObjectNode(JsonNodeFactory.instance)

            class TreeNodeRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "array-one")
                suspend fun arrayOne(): ArrayNode? = null

                @ServiceRoute(method = RouteMethod.GET, path = "array-many")
                suspend fun arrayMany(): List<ArrayNode> = emptyList()

                @ServiceRoute(method = RouteMethod.GET, path = "string-one")
                suspend fun stringOne(): StringNode? = null

                @ServiceRoute(method = RouteMethod.GET, path = "string-many")
                suspend fun stringMany(): Set<StringNode> = emptySet()

                @ServiceRoute(method = RouteMethod.POST, path = "int-node")
                suspend fun intNode(body: IntNode): BooleanNode = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "base-node")
                suspend fun baseNode(): BaseJsonNode = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "value-node")
                suspend fun valueNode(): Collection<ValueNode> = emptyList()

                @ServiceRoute(method = RouteMethod.GET, path = "null-node")
                suspend fun nullNode(): NullNode = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "pojo-node")
                suspend fun pojoNode(): POJONode = error("no")

                @ServiceRoute(method = RouteMethod.GET, path = "alias-node")
                suspend fun aliasNode(): List<NodeArrayAlias> = emptyList()

                @ServiceRoute(method = RouteMethod.GET, path = "custom-node")
                suspend fun customNode(): CustomObjectNode = error("no")
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        ManifestFragmentFixtures.fragments(compilation).assert().isEmpty()
        result.messages.assert()
            .contains("TreeNodeRoutes.arrayOne: its answer is a tools.jackson.databind.node.ArrayNode")
            .contains(
                "TreeNodeRoutes.arrayMany: its answer is a kotlin.collections.List<tools.jackson.databind.node.ArrayNode>"
            )
            .contains("TreeNodeRoutes.stringOne: its answer is a tools.jackson.databind.node.StringNode")
            .contains(
                "TreeNodeRoutes.stringMany: its answer is a kotlin.collections.Set<tools.jackson.databind.node.StringNode>"
            )
            .contains("TreeNodeRoutes.intNode: its body is a tools.jackson.databind.node.IntNode")
            .contains("TreeNodeRoutes.intNode: its answer is a tools.jackson.databind.node.BooleanNode")
            .contains("TreeNodeRoutes.baseNode: its answer is a tools.jackson.databind.node.BaseJsonNode")
            .contains(
                "TreeNodeRoutes.valueNode: its answer is a kotlin.collections.Collection<tools.jackson.databind.node.ValueNode>"
            )
            .contains("TreeNodeRoutes.nullNode: its answer is a tools.jackson.databind.node.NullNode")
            .contains("TreeNodeRoutes.pojoNode: its answer is a tools.jackson.databind.node.POJONode")
            .contains("TreeNodeRoutes.aliasNode: its answer is a kotlin.collections.List<sample.NodeArrayAlias>")
            .contains("TreeNodeRoutes.customNode: its answer is a sample.CustomObjectNode")
    }
}

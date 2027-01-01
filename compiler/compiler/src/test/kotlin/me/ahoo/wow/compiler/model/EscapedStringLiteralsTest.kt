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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.compiler.model.source.ModelProviderSource
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import me.ahoo.wow.kernel.route.RouteRequest
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URLClassLoader
import java.time.Clock
import kotlin.reflect.KClass
import kotlin.reflect.KType

/**
 * Generated Kotlin string literals escape line breaks, control characters, quotes, backslashes and `$` (#9425), so
 * `@RouteQuery(name)`, `@DependencyName`, `@AggregateId` JSON wire names, `@Alias`, and `@AggregateRoot(retiredEvents)`
 * compile cleanly and preserve the exact runtime value.
 */
@OptIn(ExperimentalCompilerApi::class, InternalWowApi::class)
class EscapedStringLiteralsTest {
    private val options = modelOptions(module = "shop-server")

    private object TestRouteCall : RouteCall {
        override val caller: Caller = Caller(tenantId = "t1")
        override val tenantId: String = "t1"
        override val scope: Scope = Scope.NONE
        override val requestId: String = "r1"
        override val commands: CommandClient get() = error("unused")
        override val queries: Queries get() = error("unused")
        override val freshness: FreshnessListener = FreshnessListener { }
    }

    @Test
    fun `escapedString should escape quotes, backslashes, dollars, line breaks, tabs, backspaces, and control chars`() {
        KotlinNames.escapedString("plain").assert().isEqualTo("plain")
        KotlinNames.escapedString("a\\b\"c\$d").assert().isEqualTo("a\\\\b\\\"c\\\$d")
        KotlinNames.escapedString("line1\nline2\rline3\r\n").assert().isEqualTo("line1\\nline2\\rline3\\r\\n")
        KotlinNames.escapedString("tab\tback\b").assert().isEqualTo("tab\\tback\\b")
        KotlinNames.escapedString("nul\u0000ff\u000cus\u001f").assert().isEqualTo("nul\\u0000ff\\u000cus\\u001f")
    }

    @Test
    fun `RouteQuery names with CR, LF, quote, dollar, backslash, tab and control chars should compile and preserve wire names`(): Unit =
        runBlocking {
            val source = SourceFile.kotlin(
                "ShopRoutes.kt",
                """
                package sample

                import me.ahoo.wow.api.annotation.RouteMethod
                import me.ahoo.wow.api.annotation.RouteQuery
                import me.ahoo.wow.api.annotation.ServiceRoute

                data class Entry(val id: String, val tag: String)

                class ShopRoutes {
                    @ServiceRoute(method = RouteMethod.GET, path = "entries/{id}")
                    suspend fun entry(
                        id: String,
                        @RouteQuery(name = "page\rX") crPage: Int?,
                        @RouteQuery(name = "page\nX") lfPage: Int,
                        @RouteQuery(name = "page \$\"\\\t\b\u000cX") special: String?,
                    ): Entry = Entry(id, "${'$'}crPage:${'$'}lfPage:${'$'}special")
                }
                """.trimIndent(),
            )
            val (compilation, result) = compileModel("generate", options, source)
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            val provider = loadProvider(compilation, result)
            val routesClass = result.classLoader.loadClass("sample.ShopRoutes")
            val routesInstance = routesClass.getDeclaredConstructor().newInstance()
            val dependencies = Dependencies { _, _ -> routesInstance }
            val handler = provider.routes(dependencies).single()
            val queried = mutableListOf<String>()
            val request = object : RouteRequest {
                override fun <T : Any> path(name: String, type: KClass<T>): T =
                    @Suppress("UNCHECKED_CAST")
                    ("e-1" as T)

                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> query(name: String, type: KClass<T>): T? {
                    queried += name
                    return when (name) {
                        "page\rX" -> 1 as T
                        "page\nX" -> 2 as T
                        "page \$\"\\\t\b\u000cX" -> "ok" as T
                        else -> null
                    }
                }

                override fun <T> body(type: KType): T = error("unused")
            }
            val answer = handler.handle(TestRouteCall, request)
            answer.toString().assert().isEqualTo("Entry(id=e-1, tag=1:2:ok)")
            queried.assert().containsExactly("page\rX", "page\nX", "page \$\"\\\t\b\u000cX")

            val missingRequired = object : RouteRequest {
                override fun <T : Any> path(name: String, type: KClass<T>): T =
                    @Suppress("UNCHECKED_CAST")
                    ("e-1" as T)

                override fun <T : Any> query(name: String, type: KClass<T>): T? = null
                override fun <T> body(type: KType): T = error("unused")
            }
            val ex = assertThrows<MalformedRouteRequestException> {
                handler.handle(TestRouteCall, missingRequired)
            }
            ex.parameter.assert().isEqualTo("page\nX")
        }

    @Test
    fun `DependencyName values with line breaks and special chars on processors and aggregates should compile and pass exact names`() {
        val source = SourceFile.kotlin(
            "OrderSaga.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty
            import me.ahoo.wow.api.annotation.*
            import me.ahoo.wow.api.subscribe.StateEvent
            import java.time.Clock

            @CreateAggregate
            @Alias("Old\nOpenOrder", "shop.order.Legacy\r\"\${'$'}OpenOrder")
            data class OpenOrder(@AggregateId @JsonProperty("order\r\nid") val owner: String)

            data class OrderOpened(val owner: String)

            @AggregateRoot(retiredEvents = ["Retired\nEvent"])
            class Order(private val state: OrderState) {
                fun onCommand(
                    command: OpenOrder,
                    @DependencyName("clock\r\nAgg") clock: Clock,
                ): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            @Saga
            class OrderSaga(
                @DependencyName("clock\rX") val crClock: Clock,
                @DependencyName("clock\n\"\${'$'}\\X") val specialClock: Clock,
            ) {
                @OnEvent
                fun onOpened(event: StateEvent<OrderState>) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val provider = loadProvider(compilation, result)
        val requested = mutableListOf<String?>()
        val dependencies = Dependencies { _, name ->
            requested += name
            Clock.systemUTC()
        }
        val models = provider.models(dependencies)
        models.single().idPropertyOf(result.classLoader.loadClass("sample.OpenOrder")).assert()
            .isEqualTo("order\r\nid")
        provider.processors(dependencies).assert().hasSize(1)
        requested.assert().containsExactly("clock\r\nAgg", "clock\rX", "clock\n\"\$\\X")
    }

    private fun loadProvider(compilation: KotlinCompilation, result: JvmCompilationResult): ModelProvider {
        val services = compilation.workingDir.walkTopDown()
            .first { it.isFile && it.name == ModelProviderSource.MODEL_PROVIDER }
        val loader = URLClassLoader(
            arrayOf(services.parentFile.parentFile.parentFile.toURI().toURL()),
            result.classLoader,
        )
        return ModelProvider.load(loader).single()
    }
}

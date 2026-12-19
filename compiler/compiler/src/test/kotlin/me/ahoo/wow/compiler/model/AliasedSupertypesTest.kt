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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * A supertype written through a type alias is the type it names at every explicit read of a class's supertypes
 * (#10006): KSP's `getAllSuperTypes()` gives it as the alias, whose declaration no compiled class keeps.
 */
@OptIn(ExperimentalCompilerApi::class)
class AliasedSupertypesTest {
    /**
     * A case: the module's [source] (after the shared imports), the processor's [errors] it expects (each a fragment
     * of one report, as many reports as fragments), warnings it does not give ([unwarned]), and fragments the generated
     * code [generates] or [omits]; [compileErrors] are Kotlin's own, which fail the build with none of the processor's.
     */
    class Row(
        val name: String,
        val source: String,
        val errors: List<String> = emptyList(),
        val generates: List<String> = emptyList(),
        val omits: List<String> = emptyList(),
        val unwarned: List<String> = emptyList(),
        val compileErrors: List<String> = emptyList(),
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a supertype written through a type alias is read as the type it names`(row: Row) {
        val (compilation, result) = compileModel(
            "generate",
            modelOptions(),
            SourceFile.kotlin("Cart.kt", IMPORTS + row.source.trimIndent()),
        )
        val errors = reports(result)
        errors.assert().withFailMessage { result.messages }.hasSize(row.errors.size)
        row.errors.forEach { error -> errors.assert().withFailMessage { result.messages }.anyMatch { error in it } }
        val warnings = result.messages.lines().filter { it.startsWith("w: [ksp] ") }
        row.unwarned.forEach { warning ->
            warnings.assert().withFailMessage { result.messages }.noneMatch { warning in it }
        }
        row.compileErrors.forEach { error -> result.messages.assert().contains(error) }
        val failed = row.errors.isNotEmpty() || row.compileErrors.isNotEmpty()
        val exit = if (failed) KotlinCompilation.ExitCode.COMPILATION_ERROR else KotlinCompilation.ExitCode.OK
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(exit)
        val generated = compilation.workingDir.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "json") && "ksp" in it.invariantSeparatorsPath }
            .joinToString("\n") { it.readText() }
        row.generates.forEach { generated.assert().withFailMessage { generated }.contains(it) }
        row.omits.forEach { generated.assert().withFailMessage { generated }.doesNotContain(it) }
    }

    companion object {
        private val IMPORTS = """
            package sample.shop

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnRejected
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.annotation.Retry
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.subscribe.CommandReceipt
            import me.ahoo.wow.api.subscribe.StateEvent

        """.trimIndent() + "\n"

        /** What the processor reported as errors, one entry a report, its location dropped. */
        private fun reports(result: JvmCompilationResult): List<String> = result.messages.lines()
            .filter { it.startsWith("e: [ksp] ") }
            .map { it.removePrefix("e: [ksp] ").replace(Regex("^\\S+\\.kt:\\d+: "), "") }

        /** A cart created by [command] (declared in [types]), decided by [decide] and evolved by [state]. */
        private fun cart(
            types: String = "@CreateAggregate data class OpenCart(@AggregateId val id: String)",
            decide: String = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)",
            state: String = "class CartState { fun onSourcing(event: CartOpened) = Unit }",
            more: String = "",
        ) = """
            |data class CartOpened(val id: String)
            |$types
            |
            |@AggregateRoot
            |class Cart(private val state: CartState) {
            |    $decide
            |}
            |
            |$state
            |$more
        """.trimMargin()

        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "a command function returning a class whose Iterable supertype is written through an alias yields its elements",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        typealias Opened = Iterable<CartOpened>
                        class Openings(private val items: List<CartOpened>) : Opened by items
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart): Openings = Openings(listOf(CartOpened(command.id)))",
                ),
                generates = listOf("produces = kotlin.collections.setOf(sample.shop.CartOpened::class.java)"),
            ),
            Row(
                "a receipt of a command supertype written through an alias is one the saga's commands send",
                cart(
                    types = """
                        sealed interface CartCommand
                        typealias CartCmd = CartCommand
                        @CreateAggregate data class OpenCart(@AggregateId val id: String) : CartCmd
                    """.trimIndent(),
                    more = """
                        @Saga
                        class Reopening {
                            @OnEvent fun onCart(event: StateEvent<CartState>): CommandRequest<OpenCart>? = null
                            @OnRejected fun onRefused(rejected: CommandReceipt.Rejected<CartCommand>) = Unit
                        }
                    """.trimIndent(),
                ),
                unwarned = listOf("which no handler of the saga derives or calls"),
            ),
            Row(
                "an interface carrying @Retry, implemented through an alias, is refused as when written unaliased",
                cart(
                    more = """
                        @Retry(maxAttempts = 3)
                        interface RetryingApi
                        typealias Api = RetryingApi

                        @Projection
                        class CartTotals : Api {
                            @OnEvent fun onCart(event: StateEvent<CartState>) = Unit
                        }
                    """.trimIndent(),
                ),
                errors = listOf("processor CartTotals implements sample.shop.RetryingApi, which is annotated @Retry"),
            ),
            Row(
                "a superclass's private @AggregateId, inherited through an alias, is refused as when written unaliased",
                cart(
                    types = """
                        abstract class Addressed { @AggregateId private val cartId: String = "" }
                        typealias AddressedAlias = Addressed
                        @CreateAggregate class OpenCart(val id: String) : AddressedAlias()
                    """.trimIndent(),
                ),
                errors = listOf(
                    "command OpenCart's @AggregateId property cartId is not visible to the generated model",
                ),
            ),
            Row(
                "a state property of a class whose Collection supertype is written through an alias is queried by its elements",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        data class Line(val sku: String = "")
                        typealias LineCollection = Collection<Line>
                        class Lines(private val items: List<Line> = emptyList()) : LineCollection by items
                    """.trimIndent(),
                    state = "class CartState {\n    var lines: Lines = Lines()\n    fun onSourcing(event: CartOpened) = Unit\n}",
                ),
                generates = listOf("QueryField.of(\"state.lines.sku\")"),
            ),
            Row(
                "a route answering a class whose JsonNode supertype is written through an alias is refused as unaliased",
                cart(
                    more = """
                        typealias Node = tools.jackson.databind.JsonNode
                        abstract class Summary : Node()
                        class CartRoutes {
                            @me.ahoo.wow.api.annotation.ServiceRoute(
                                method = me.ahoo.wow.api.annotation.RouteMethod.GET, path = "summary", name = "summary",
                            )
                            suspend fun summary(): Summary = TODO()
                        }
                    """.trimIndent(),
                ),
                errors = listOf("service route CartRoutes.summary: its answer is a sample.shop.Summary"),
            ),
            Row(
                "a state property typed through an alias of a type that does not resolve names no query field class",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        typealias Lost = MissingLine
                    """.trimIndent(),
                    state = "class CartState {\n    var line: Lost? = null\n    fun onSourcing(event: CartOpened) = Unit\n}",
                ),
                compileErrors = listOf("Unresolved reference 'MissingLine'"),
            ),
            Row(
                "a state property of a class whose supertype is an alias of a missing type is no collection",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        typealias LineBase = MissingLines
                        class Lines : LineBase()
                    """.trimIndent(),
                    state = "class CartState {\n    var lines: Lines? = null\n    fun onSourcing(event: CartOpened) = Unit\n}",
                ),
                compileErrors = listOf("Unresolved reference 'MissingLines'"),
            ),
            Row(
                "a @Retry interface two levels above, reached through an alias, is refused as unaliased",
                cart(
                    more = """
                        @Retry(maxAttempts = 3)
                        interface Base
                        interface RetryingApi : Base
                        typealias Api = RetryingApi

                        @Projection
                        class CartTotals : Api {
                            @OnEvent fun onCart(event: StateEvent<CartState>) = Unit
                        }
                    """.trimIndent(),
                ),
                errors = listOf("processor CartTotals implements sample.shop.Base, which is annotated @Retry"),
            ),
            Row(
                "a private @AggregateId two superclasses above, reached through an alias, is refused as unaliased",
                cart(
                    types = """
                        abstract class Addressed { @AggregateId private val cartId: String = "" }
                        abstract class Middle : Addressed()
                        typealias MiddleAlias = Middle
                        @CreateAggregate class OpenCart(val id: String) : MiddleAlias()
                    """.trimIndent(),
                ),
                errors = listOf(
                    "command OpenCart's @AggregateId property cartId is not visible to the generated model",
                ),
            ),
        )
    }
}

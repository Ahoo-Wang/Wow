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
 * A processor's declarations are judged by the types they resolve to, as Kotlin and the generated code read them, and
 * never by a type alias they are written through (#9844): its constructor's dependencies, its handlers' parameters and
 * returns, and the superclass it takes its `@Retry` from.
 */
@OptIn(ExperimentalCompilerApi::class)
class AliasedSubscriptionsTest {
    /**
     * A case: the [processor] declared beside the cart, the processor's [errors] and [warnings] it expects (each a
     * fragment of one report, as many errors as fragments), and fragments the generated code [generates] or [omits].
     */
    class Row(
        val name: String,
        val processor: String,
        val errors: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
        val generates: List<String> = emptyList(),
        val omits: List<String> = emptyList(),
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a processor declaration written through a type alias is read as the type it names`(row: Row) {
        val (compilation, result) = compileModel(
            "generate",
            modelOptions(),
            SourceFile.kotlin("Cart.kt", CART),
            SourceFile.kotlin("Processor.kt", IMPORTS + row.processor.trimIndent()),
        )
        val errors = reports(result, "e: [ksp] ")
        errors.assert().withFailMessage { result.messages }.hasSize(row.errors.size)
        row.errors.forEach { error -> errors.assert().withFailMessage { result.messages }.anyMatch { error in it } }
        val warnings = reports(result, "w: [ksp] ")
        row.warnings.forEach { warning ->
            warnings.assert().withFailMessage { result.messages }.anyMatch { warning in it }
        }
        val exit = if (row.errors.isEmpty()) KotlinCompilation.ExitCode.OK else KotlinCompilation.ExitCode.COMPILATION_ERROR
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(exit)
        val generated = compilation.workingDir.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "json") && "ksp" in it.invariantSeparatorsPath }
            .joinToString("\n") { it.readText() }
        row.generates.forEach { generated.assert().withFailMessage { generated }.contains(it) }
        row.omits.forEach { generated.assert().withFailMessage { generated }.doesNotContain(it) }
    }

    companion object {
        private val CART = """
            package sample.shop

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate data class OpenCart(@AggregateId val id: String)
            data class CartOpened(val id: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
            }

            class CartState { fun onSourcing(event: CartOpened) = Unit }
        """.trimIndent()

        private val IMPORTS = """
            package sample.shop

            import me.ahoo.wow.api.annotation.Blocking
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnRejected
            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.annotation.Retry
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.schedule.ScheduleTick
            import me.ahoo.wow.api.subscribe.CommandReceipt
            import me.ahoo.wow.api.subscribe.SagaContext
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.SubscriptionContext
            import reactor.core.publisher.Mono

        """.trimIndent() + "\n"

        /** The fragment's line saying that the saga handler [function] derives the cart's OpenCart. */
        private fun derived(function: String): String =
            "\"name\" : \"$function\"\n      },\n      \"derives\" : [ \"shop.cart.OpenCart\" ]"

        /** What the processor reported with [prefix], one entry a report, its location dropped. */
        private fun reports(result: JvmCompilationResult, prefix: String): List<String> = result.messages.lines()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).replace(Regex("^\\S+\\.kt:\\d+: "), "") }

        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#9844 a processor's dependency through an alias of a parameterized type is looked up by its full type",
                """
                interface Repo<T>
                class CartView
                typealias Carts = Repo<CartView>

                @Projection
                class CartTotals(private val carts: Carts) {
                    @OnEvent fun onCart(event: StateEvent<CartState>) = Unit
                }
                """,
                generates = listOf("Types.parameterized(sample.shop.Repo::class.java, sample.shop.CartView::"),
                omits = listOf("Carts::class"),
            ),
            Row(
                "a handler taking the state event through an alias",
                """
                typealias CartEvents = StateEvent<CartState>

                @Projection
                class CartTotals {
                    @OnEvent fun onCart(event: CartEvents) = Unit
                }
                """,
            ),
            Row(
                "a handler taking its context through an alias",
                """
                typealias Context = SubscriptionContext

                @Projection
                class CartTotals {
                    @OnEvent fun onCart(event: StateEvent<CartState>, context: Context) = Unit
                }
                """,
            ),
            Row(
                "a projection handler returning nothing through an alias of Unit",
                """
                typealias Nothing2 = Unit

                @Projection
                class CartTotals {
                    @OnEvent fun onCart(event: StateEvent<CartState>): Nothing2 = Unit
                }
                """,
            ),
            Row(
                "a projection handler returning a publisher through an alias of Mono<Void>",
                """
                typealias Done = Mono<Void>

                @Projection
                class CartTotals {
                    @OnEvent fun onCart(event: StateEvent<CartState>): Done = Mono.empty()
                }
                """,
            ),
            Row(
                "a @Blocking handler returning a publisher through an alias is warned of",
                """
                typealias Done = Mono<Void>

                @Projection
                class CartTotals {
                    @Blocking @OnEvent fun onCart(event: StateEvent<CartState>): Done = Mono.empty()
                }
                """,
                warnings = listOf("onCart is annotated @Blocking and returns a Reactor publisher"),
            ),
            Row(
                "a saga handler returning its command request through an alias",
                """
                typealias Reopen = CommandRequest<OpenCart>

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): Reopen = TODO()
                }
                """,
                generates = listOf(derived("onCart")),
            ),
            Row(
                "a saga handler returning a list of command requests through an alias",
                """
                typealias Reopens = List<CommandRequest<OpenCart>>

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): Reopens = emptyList()
                }
                """,
                generates = listOf(derived("onCart")),
            ),
            Row(
                "a receipt handler taking its receipt through an alias",
                """
                typealias Refused = CommandReceipt.Rejected<OpenCart>

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): CommandRequest<OpenCart>? = null

                    @OnRejected fun onRefused(rejected: Refused) = Unit
                }
                """,
                generates = listOf("\"rejected\" : [ \"shop.cart.OpenCart\" ]"),
            ),
            Row(
                "a schedule job taking its tick and context through aliases",
                """
                typealias Tick = ScheduleTick
                typealias Context = SagaContext

                @Saga
                class Sweeping {
                    @OnSchedule(name = "sweep", cron = "0 */5 * * * *")
                    fun sweep(tick: Tick, context: Context): List<CommandRequest<OpenCart>> = emptyList()
                }
                """,
            ),
            Row(
                "a processor takes the @Retry of a superclass written through an alias",
                """
                @Retry(maxAttempts = 3)
                abstract class Retrying
                typealias Base = Retrying

                @Projection
                class CartTotals : Base() {
                    @OnEvent fun onCart(event: StateEvent<CartState>) = Unit
                }
                """,
                generates = listOf("retry = "),
            ),
            Row(
                "a schedule job's tick through an alias of a type that does not resolve is named as written",
                """
                typealias Tick = MissingTick

                @Saga
                class Sweeping {
                    @OnSchedule(name = "sweep", cron = "0 */5 * * * *")
                    fun sweep(tick: Tick): List<CommandRequest<OpenCart>> = emptyList()
                }
                """,
                errors = listOf(
                    "Unresolved reference 'MissingTick'",
                    "must take a me.ahoo.wow.api.schedule.ScheduleTick first, not MissingTick",
                ),
            ),
            Row(
                "a receipt handler's receipt through an alias of a type that does not resolve is named as written",
                """
                typealias Lost = MissingReceipt

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): CommandRequest<OpenCart>? = null

                    @OnRejected fun onRefused(rejected: Lost) = Unit
                }
                """,
                errors = listOf(
                    "Unresolved reference 'MissingReceipt'",
                    "must take a CommandReceipt.Rejected first, not MissingReceipt",
                ),
            ),
            Row(
                "a schedule job taking nothing is told it takes nothing, as before",
                """
                @Saga
                class Sweeping {
                    @OnSchedule(name = "sweep", cron = "0 */5 * * * *")
                    fun sweep(): List<CommandRequest<OpenCart>> = emptyList()
                }
                """,
                errors = listOf("must take a me.ahoo.wow.api.schedule.ScheduleTick first, not nothing"),
            ),
            Row(
                "a processor's dependency through an alias of a type that does not resolve is refused, not a crash",
                """
                typealias Svc = MissingService

                @Projection
                class CartTotals(private val svc: Svc) {
                    @OnEvent fun onCart(event: StateEvent<CartState>) = Unit
                }
                """,
                errors = listOf(
                    "processor CartTotals's parameter svc is of MissingService, which does not resolve",
                    "Unresolved reference 'MissingService'",
                ),
            ),
            Row(
                "a processor's dependency through an alias of a type argument that does not resolve is refused",
                """
                interface Repo<T>
                typealias Carts = Repo<MissingView>

                @Projection
                class CartTotals(private val carts: Carts) {
                    @OnEvent fun onCart(event: StateEvent<CartState>) = Unit
                }
                """,
                errors = listOf(
                    "parameter carts is of sample.shop.Repo<MissingView>, which does not resolve",
                    "Unresolved reference 'MissingView'",
                ),
            ),
            Row(
                "a saga handler returning an alias of a request of a command that does not resolve is refused",
                """
                typealias Reopen = CommandRequest<MissingCommand>

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): Reopen = TODO()
                }
                """,
                errors = listOf(
                    "handler Reopening.onCart returns me.ahoo.wow.api.client.CommandRequest<MissingCommand>, which " +
                        "does not resolve",
                    "Unresolved reference 'MissingCommand'",
                ),
            ),
            Row(
                "a handler's context through an alias of a type that does not resolve is named as written",
                """
                typealias Context = MissingContext

                @Projection
                class CartTotals {
                    @OnEvent fun onCart(event: StateEvent<CartState>, context: Context) = Unit
                }
                """,
                errors = listOf(
                    "handler CartTotals.onCart takes MissingContext: a @Projection handler takes",
                    "Unresolved reference 'MissingContext'",
                ),
            ),
            Row(
                "a receipt handler's context through an alias of a type that does not resolve is named as written",
                """
                typealias Context = MissingContext

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): CommandRequest<OpenCart>? = null

                    @OnRejected fun onRefused(rejected: CommandReceipt.Rejected<OpenCart>, context: Context) = Unit
                }
                """,
                errors = listOf(
                    "handler Reopening.onRefused takes MissingContext: an @OnRejected handler takes",
                    "Unresolved reference 'MissingContext'",
                ),
            ),
            Row(
                "a job's context through an alias of a type that does not resolve is named as written",
                """
                typealias Context = MissingContext

                @Saga
                class Sweeping {
                    @OnSchedule(name = "sweep", cron = "0 */5 * * * *")
                    fun sweep(tick: ScheduleTick, context: Context): List<CommandRequest<OpenCart>> = emptyList()
                }
                """,
                errors = listOf(
                    "handler Sweeping.sweep takes MissingContext: a job's handler takes",
                    "Unresolved reference 'MissingContext'",
                ),
            ),
            Row(
                "a saga handler returning a list of requests written through an alias derives their command",
                """
                typealias Reopen = CommandRequest<OpenCart>

                @Saga
                class Reopening {
                    @OnEvent fun onCart(event: StateEvent<CartState>): List<Reopen> = emptyList()
                }
                """,
                generates = listOf(derived("onCart")),
            ),
            Row(
                "a receipt handler and a job returning their requests through an alias derive their command",
                """
                typealias Reopens = List<CommandRequest<OpenCart>>

                @Saga
                class Sweeping {
                    @OnEvent fun onCart(event: StateEvent<CartState>): CommandRequest<OpenCart>? = null

                    @OnRejected fun onRefused(rejected: CommandReceipt.Rejected<OpenCart>): Reopens = emptyList()

                    @OnSchedule(name = "sweep", cron = "0 */5 * * * *")
                    fun sweep(tick: ScheduleTick): Reopens = emptyList()
                }
                """,
                generates = listOf(derived("onRefused"), derived("sweep")),
            ),
        )
    }
}

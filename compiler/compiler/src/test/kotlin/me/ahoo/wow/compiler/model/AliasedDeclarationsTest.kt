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
 * An aggregate's declarations are judged by the types they resolve to, as Kotlin and the generated code read them, and
 * never by a type alias they are written through (#9842, #9844): what the declaration means without the alias is
 * accepted, or refused, alike.
 */
@OptIn(ExperimentalCompilerApi::class)
class AliasedDeclarationsTest {
    /**
     * A case: the module's [source] (after the shared imports), the processor's [errors] and [warnings] it expects
     * (each a fragment of one report, as many reports as fragments), warnings it does not give ([unwarned]), and
     * fragments the generated code [generates] or [omits].
     */
    class Row(
        val name: String,
        val source: String,
        val errors: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
        val generates: List<String> = emptyList(),
        val omits: List<String> = emptyList(),
        val unwarned: List<String> = emptyList(),
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a declaration written through a type alias is read as the type it names`(row: Row) {
        val (compilation, result) = compileModel(
            "generate",
            modelOptions(),
            SourceFile.kotlin("Cart.kt", IMPORTS + row.source.trimIndent()),
        )
        val errors = reports(result, "e: [ksp] ")
        errors.assert().withFailMessage { result.messages }.hasSize(row.errors.size)
        row.errors.forEach { error -> errors.assert().withFailMessage { result.messages }.anyMatch { error in it } }
        val warnings = reports(result, "w: [ksp] ")
        row.warnings.forEach { warning ->
            warnings.assert().withFailMessage { result.messages }.anyMatch { warning in it }
        }
        row.unwarned.forEach { warning ->
            warnings.assert().withFailMessage { result.messages }.noneMatch { warning in it }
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
        private val IMPORTS = """
            package sample.shop

            import me.ahoo.wow.api.annotation.AfterCommand
            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.DependencyName
            import me.ahoo.wow.api.annotation.OccurredAt
            import me.ahoo.wow.api.annotation.OnCommand
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import me.ahoo.wow.api.decide.Command
            import me.ahoo.wow.api.decide.DecideScope
            import me.ahoo.wow.api.decide.Decision
            import me.ahoo.wow.api.read.EventStream
            import reactor.core.publisher.Mono
            import tools.jackson.databind.JsonNode
            import tools.jackson.databind.node.ObjectNode

        """.trimIndent() + "\n"

        /** What the processor reported with [prefix], one entry a report, its location dropped. */
        private fun reports(result: JvmCompilationResult, prefix: String): List<String> = result.messages.lines()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).replace(Regex("^\\S+\\.kt:\\d+: "), "") }

        /** A cart created by [command] (declared in [types]), decided by [decide] and evolved by [state]. */
        private fun cart(
            opened: String = "data class CartOpened(val id: String)",
            types: String = "@CreateAggregate data class OpenCart(@AggregateId val id: String)",
            decide: String = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)",
            root: String = "class Cart(private val state: CartState)",
            state: String = "class CartState { fun onSourcing(event: CartOpened) = Unit }",
            more: String = "",
        ) = """
            |$opened
            |$types
            |
            |@AggregateRoot
            |$root {
            |    $decide
            |}
            |
            |$state
            |$more
        """.trimMargin()

        private const val DECIDE_SCOPE_LOOKUP = "DecideScope::class"

        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#9842 an @AggregateId property typed through an alias of String",
                cart(
                    types = """
                        typealias OrderId = String
                        @CreateAggregate data class OpenCart(@AggregateId val cartId: OrderId) { val id get() = cartId }
                    """.trimIndent(),
                ),
            ),
            Row(
                "#9842 an @OccurredAt property typed through an alias of Long",
                cart(
                    types = """
                        typealias EpochMillis = Long
                        @CreateAggregate data class OpenCart(@AggregateId val id: String, @OccurredAt val at: EpochMillis)
                    """.trimIndent(),
                ),
            ),
            Row(
                "#9842 an unmarked id of a creation typed through an alias of String is the 9.x id it is unaliased",
                cart(
                    types = """
                        typealias OrderId = String
                        @CreateAggregate data class OpenCart(val id: OrderId)
                    """.trimIndent(),
                ),
                errors = listOf("command OpenCart creates its aggregate and has a String property id"),
            ),
            Row(
                "#9842 an unmarked id of a command that creates none, typed through an alias of String, is warned of",
                cart(
                    types = """
                        typealias OrderId = String
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        data class RenameCart(val id: OrderId)
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    fun onCommand(command: RenameCart): CartOpened = CartOpened(command.id)",
                ),
                warnings = listOf("command RenameCart has a String property id (declared by sample.shop.RenameCart)"),
            ),
            Row(
                "#9842 an unmarked id typed through an alias of Int is no 9.x id, as an Int id is not",
                cart(
                    types = """
                        typealias Serial = Int
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        data class CountCart(val id: Serial)
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    fun onCommand(command: CountCart): CartOpened = CartOpened(command.id.toString())",
                ),
                unwarned = listOf("command CountCart has"),
            ),
            Row(
                "#9842 a state constructor taking the id through an alias of String",
                cart(
                    types = """
                        typealias OrderId = String
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                    """.trimIndent(),
                    state = "class CartState(val id: OrderId) { fun onSourcing(event: CartOpened) = Unit }",
                ),
                generates = listOf("CartState(ref.id)"),
            ),
            Row(
                "#9844 the decide scope taken through an alias",
                cart(
                    decide = "fun onCommand(command: OpenCart, scope: Scope): CartOpened = CartOpened(command.id)",
                    more = "typealias Scope = DecideScope",
                ),
                omits = listOf("Scope::class"),
            ),
            Row(
                "#9844 an after hook taking the decide scope through an alias",
                cart(
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    @AfterCommand fun after(scope: Scope) = Unit",
                    more = "typealias Scope = DecideScope",
                ),
                omits = listOf("Scope::class"),
            ),
            Row(
                "#9844 a parameterized dependency through an alias is the dependency it names, by its full type",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        data class CloseCart(@AggregateId val id: String)
                        data class CartClosed(val id: String)
                        interface Repo<T>
                        class CartView
                        typealias ViewAlias = CartView
                        typealias Carts = Repo<CartView>
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart, carts: Carts): CartOpened = CartOpened(command.id)\n" +
                        "    fun onCommand(command: CloseCart, carts: Repo<ViewAlias>): CartClosed = " +
                        "CartClosed(command.id)",
                    state = "class CartState {\n" +
                        "    fun onSourcing(event: CartOpened) = Unit\n" +
                        "    fun onSourcing(event: CartClosed) = Unit\n}",
                ),
                generates = listOf("Types.parameterized(sample.shop.Repo::class.java, sample.shop.CartView::"),
                omits = listOf("Carts::class", "ViewAlias::class", "carts2"),
            ),
            Row(
                "#9844 an after hook taking its command through an alias runs after it",
                cart(
                    decide = "fun onCommand(command: Open): CartOpened = CartOpened(command.id)\n" +
                        "    @AfterCommand fun after(command: Open) = Unit",
                    more = "typealias Open = OpenCart",
                ),
                omits = listOf("Open::class"),
            ),
            Row(
                "a dependency written through an alias keeps the name it is written with",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        interface Repo<T>
                        class CartView
                        typealias Carts = Repo<CartView>
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart, carts: Carts): CartOpened = CartOpened(command.id)",
                ),
                generates = listOf("carts: sample.shop.Repo<sample.shop.CartView>"),
            ),
            Row(
                "an event @OnCommand(produces) lists through an alias",
                cart(
                    decide = "@OnCommand(produces = [Opened::class]) fun onCommand(command: OpenCart): Decision = " +
                        "Decision.events(CartOpened(command.id))",
                    more = "typealias Opened = CartOpened",
                ),
            ),
            Row(
                "a command @AfterCommand(include) lists through an alias",
                cart(
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    @AfterCommand(include = [Open::class]) fun after() = Unit",
                    more = "typealias Open = OpenCart",
                ),
            ),
            Row(
                "the event an @Upgrade names through an alias",
                cart(
                    opened = "@Revision(2) data class CartOpened(val id: String)",
                    more = "typealias Opened = CartOpened\n" +
                        "@Upgrade(event = Opened::class, from = 1)\nfun upgradeOpened(node: ObjectNode): ObjectNode = node",
                ),
            ),
            Row(
                "a dependency written through an alias of a suspending function type",
                cart(
                    decide = "fun onCommand(command: OpenCart, notify: Notify): CartOpened = CartOpened(command.id)",
                    more = "typealias Notify = suspend (String) -> Unit",
                ),
            ),
            Row(
                "the @JsonNaming strategy of a command named through an alias",
                cart(
                    types = """
                        typealias Snake = tools.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy
                        @tools.jackson.databind.annotation.JsonNaming(Snake::class)
                        @CreateAggregate data class OpenCart(@AggregateId val cartId: String) { val id get() = cartId }
                    """.trimIndent(),
                ),
                generates = listOf("cart_id"),
            ),
            Row(
                "a dependency through an alias of a type argument that does not resolve is refused, not a crash",
                cart(
                    decide = "fun onCommand(command: OpenCart, carts: Carts): CartOpened = CartOpened(command.id)",
                    more = "interface Repo<T>\ntypealias Carts = Repo<MissingView>",
                ),
                errors = listOf(
                    "onCommand's parameter carts is of sample.shop.Repo<MissingView>, which does not resolve",
                    "Unresolved reference 'MissingView'",
                ),
            ),
            Row(
                "a command class taken through an alias",
                cart(
                    decide = "fun onCommand(command: Open): CartOpened = CartOpened(command.id)",
                    more = "typealias Open = OpenCart",
                ),
            ),
            Row(
                "the admitted command taken through an alias of Command",
                cart(
                    decide = "fun onCommand(command: Admitted<OpenCart>): CartOpened = CartOpened(command.body.id)",
                    more = "typealias Admitted<T> = Command<T>",
                ),
            ),
            Row(
                "the admitted command's body named through an alias",
                cart(
                    decide = "fun onCommand(command: Command<Open>): CartOpened = CartOpened(command.body.id)",
                    more = "typealias Open = OpenCart",
                ),
            ),
            Row(
                "#9842 an @AggregateId typed through an alias of String? is refused as nullable, as String? is",
                cart(
                    types = """
                        typealias MaybeId = String?
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        data class RenameCart(@AggregateId val id: MaybeId)
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    fun onCommand(command: RenameCart): CartOpened = CartOpened(command.id ?: \"\")",
                ),
                errors = listOf("command RenameCart's @AggregateId property id is nullable"),
            ),
            Row(
                "an event taken through an alias by a sourcing function",
                cart(
                    state = "class CartState { fun onSourcing(event: Opened) = Unit }",
                    more = "typealias Opened = CartOpened",
                ),
            ),
            Row(
                "a commit taken through an alias of EventStream",
                cart(
                    state = "class CartState { fun onSourcing(event: CartOpened, commit: Commit) = Unit }",
                    more = "typealias Commit = EventStream",
                ),
            ),
            Row(
                "a root built from its state through an alias",
                cart(root = "class Cart(private val state: Snapshot)", more = "typealias Snapshot = CartState"),
                generates = listOf("sample.shop.Cart(state)"),
            ),
            Row(
                "an alias of a type that does not resolve is reported by Kotlin, and read as no class",
                cart(
                    types = """
                        typealias Lost = Missing
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        data class CountCart(val id: Lost)
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    fun onCommand(command: CountCart): Lost = TODO()",
                    root = "class Cart(private val state: Lost)",
                    state = "class CartState(val id: Lost) { fun onSourcing(event: CartOpened) = Unit }",
                ),
                errors = listOf(
                    "Unresolved reference 'Missing'",
                    "the state Cart needs a constructor ()",
                    "produces sample.shop.CartOpened, which is not an event of the aggregate",
                ),
            ),
            Row(
                "a root's copy constructor, through an alias of the root, is no state constructor",
                cart(
                    root = "class Cart(private val state: CartState)",
                    decide = "constructor(other: Same) : this(other.state)\n" +
                        "    fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)",
                    more = "typealias Same = Cart",
                ),
                generates = listOf("sample.shop.Cart(state)"),
            ),
            Row(
                "a root constructor taking a type parameter names no class, and is refused as before",
                cart(root = "class Cart<T>(private val state: T)"),
                errors = listOf(
                    "the state Cart has type parameters",
                    "the state Cart needs a constructor ()",
                    "produces sample.shop.CartOpened, which is not an event of the aggregate",
                ),
            ),
            Row(
                "an after hook returning a decision through an alias of a publisher of one",
                cart(
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)\n" +
                        "    @AfterCommand fun after(command: OpenCart): Decided = Mono.empty()",
                    more = "typealias Decided = Mono<Decision>",
                ),
                errors = listOf("an after hook returns events, not a decision"),
            ),
            Row(
                "a command function returning a publisher through an alias",
                cart(
                    decide = "fun onCommand(command: OpenCart): Later<CartOpened> = Mono.just(CartOpened(command.id))",
                    more = "typealias Later<T> = Mono<T>",
                ),
                generates = listOf("me.ahoo.wow.reactor.awaitResult(sample.shop.Cart(state).onCommand(command))"),
            ),
            Row(
                "an upgrade taking and returning nodes through aliases",
                cart(
                    opened = "@Revision(2) data class CartOpened(val id: String)",
                    more = """
                        typealias Node = JsonNode
                        typealias Shaped = ObjectNode
                        @Upgrade(event = CartOpened::class, from = 1)
                        fun upgradeOpened(node: Node): Shaped = node as ObjectNode
                    """.trimIndent(),
                ),
            ),
            Row(
                "a nested class of an event reached through two aliases is walked for its serialized properties",
                cart(
                    types = """
                        @CreateAggregate data class OpenCart(@AggregateId val id: String)
                        class Line { internal var sku: String = "" }
                        typealias LineAlias = Line
                        typealias Lines = LineAlias
                    """.trimIndent(),
                    decide = "fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)",
                    state = "class CartState {\n    var line: Lines? = null\n    fun onSourcing(event: CartOpened) = Unit\n}",
                ),
                warnings = listOf("nested class Line's internal var sku compiles to public JVM getter/setter"),
            ),
            Row(
                "a 9.x-only type taken through an alias is refused as written unaliased",
                cart(
                    decide = "fun onCommand(command: OpenCart, accessor: Accessor): CartOpened = " +
                        "CartOpened(command.id)",
                    more = "typealias Accessor = me.ahoo.wow.api.command.CommandResultAccessor",
                ),
                errors = listOf(
                    "takes me.ahoo.wow.api.command.CommandResultAccessor, a 9.x framework type with no Wow 10 " +
                        "counterpart",
                ),
            ),
            Row(
                "a Wow type no host binds, taken through an alias, is refused as written unaliased",
                cart(
                    decide = "fun onCommand(command: OpenCart, ref: Ref): CartOpened = CartOpened(command.id)",
                    more = "typealias Ref = me.ahoo.wow.api.aggregate.AggregateRef",
                ),
                errors = listOf("takes me.ahoo.wow.api.aggregate.AggregateRef, a Wow type no host binds"),
            ),
            Row(
                "@DependencyName on the decide scope taken through an alias is refused as written unaliased",
                cart(
                    decide = "fun onCommand(command: OpenCart, @DependencyName(\"scope\") scope: Scope): CartOpened = " +
                        "CartOpened(command.id)",
                    more = "typealias Scope = DecideScope",
                ),
                errors = listOf("is annotated @DependencyName: the decide scope takes none"),
                omits = listOf(DECIDE_SCOPE_LOOKUP),
            ),
            Row(
                "an open command class taken through an alias is refused as written unaliased",
                cart(
                    types = "@CreateAggregate open class OpenCart(@AggregateId val id: String)",
                    decide = "fun onCommand(command: Open): CartOpened = CartOpened(command.id)",
                    more = "typealias Open = OpenCart",
                ),
                errors = listOf("takes sample.shop.OpenCart, an open (non-final) class"),
            ),
        )
    }
}

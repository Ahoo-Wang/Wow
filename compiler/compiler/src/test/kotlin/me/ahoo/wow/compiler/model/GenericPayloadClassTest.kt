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
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * A class the kernel finds by its class takes no type parameters (#9062): an event, a command, a state and a root. The
 * log, the codec and the Manifest name a payload by its raw class, so a type argument is lost on the way back. Each
 * such class is refused once, where it is bound, saying why and what to do; a class that names the refused one
 * elsewhere (`produces`, a return type, a handler) adds no second refusal. A framework wrapper around a concrete
 * class, a generic base class whose subclasses are concrete, and a concrete class with generic properties stay valid.
 */
@OptIn(ExperimentalCompilerApi::class)
class GenericPayloadClassTest {
    /** A case: its [sources] beside the cart's, and the processor's errors it expects, none for a valid one. */
    class Row(val name: String, val sources: List<SourceFile>, val errors: List<String>) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a generic class the kernel finds by its class is refused once where it is bound`(row: Row) {
        val (_, result) = compileModel("generate", OPTIONS, *row.sources.toTypedArray())
        errorsOf(result).assert().withFailMessage { result.messages }.isEqualTo(row.errors)
        val exit = if (row.errors.isEmpty()) KotlinCompilation.ExitCode.OK else KotlinCompilation.ExitCode.COMPILATION_ERROR
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(exit)
    }

    companion object {
        private val OPTIONS = mapOf(
            ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
            ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
        )

        private const val EVENT_REASON = "an event is stored and read back by its class alone, so a type argument " +
            "is lost on replay: give each payload type an event class of its own, with no type parameters (a " +
            "generic base class whose concrete subclasses are the events stays valid)"

        private const val COMMAND_REASON = "a command's body is read by its class alone, at the endpoint and on " +
            "every hop, so a type argument is lost: give each payload type a command class of its own, with no " +
            "type parameters (a generic base class whose concrete subclasses are the commands stays valid)"

        private const val STATE = "sample.shop.CartState"

        private const val ENVELOPE_REFUSED = "$STATE: sourcing function onEnvelope takes " +
            "sample.shop.Envelope<kotlin.String>, a class with type parameters: $EVENT_REASON"

        /** Every error the processor reports, `<declaration>: <problem>`, and any the generated code's compilation has. */
        private fun errorsOf(result: JvmCompilationResult): List<String> = result.messages.lines()
            .filter { it.startsWith("e: ") && "Error occurred in KSP" !in it }
            .map { it.removePrefix("e: [ksp] ").replace(Regex("^\\S+\\.kt:\\d+: "), "") }

        /**
         * The cart, whose state declares [state] (its class and type parameters), [onPack] its command function and
         * [handlers] its further functions, beside [types].
         */
        private fun cart(
            onPack: String = "@OnCommand fun onPack(cmd: PackCart) = Packed(cmd.sku)",
            handlers: String = "",
            types: String = "",
            state: String = "data class CartState(var sku: String = \"\")",
        ) = SourceFile.kotlin(
            "CartAggregate.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.MountedCommand
            import me.ahoo.wow.api.annotation.Name
            import me.ahoo.wow.api.annotation.OnCommand
            import me.ahoo.wow.api.annotation.OnSourcing
            import me.ahoo.wow.api.decide.Command
            import me.ahoo.wow.api.read.EventStream

            @CreateAggregate
            data class PackCart(val sku: String)
            data class Packed(val sku: String)
            data class Envelope<T>(val payload: T)
            $types

            @AggregateRoot
            @Name("cart")
            $state {
                $onPack

                @OnSourcing
                fun onPacked(event: Packed) {
                    sku = event.sku
                }

                $handlers
            }
            """.trimIndent(),
        )

        private const val ON_ENVELOPE = "@OnSourcing fun onEnvelope(event: Envelope<String>) = Unit"

        private fun saga(body: String, types: String = "") = SourceFile.kotlin(
            "EnvelopeSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            $types

            @Saga
            class EnvelopeSaga {
                $body
            }
            """.trimIndent(),
        )

        /** A generic base root and state, whose subclasses bind concrete command and event classes. */
        private val LEDGER = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnCommand
            import me.ahoo.wow.api.annotation.OnSourcing

            interface Tagged<T> { val tag: T }

            @CreateAggregate
            data class AddEntry(val text: String)
            data class EntryAdded(override val tag: String) : Tagged<String>

            abstract class Ledger<C : Any, E : Any> {
                @OnCommand
                open fun onAdd(command: C): E = toEvent(command)
                abstract fun toEvent(command: C): E
            }

            abstract class LedgerState<E : Tagged<String>> {
                val tags = mutableListOf<String>()

                @OnSourcing
                open fun onAdded(event: E) {
                    tags += event.tag
                }
            }

            class JournalState : LedgerState<EntryAdded>()

            @AggregateRoot
            class Journal(state: JournalState) : Ledger<AddEntry, EntryAdded>() {
                override fun toEvent(command: AddEntry) = EntryAdded(command.text)
            }
            """.trimIndent(),
        )

        private fun refused(name: String, vararg sources: SourceFile, error: String = ENVELOPE_REFUSED) =
            Row(name, sources.toList(), listOf(error))

        private fun valid(name: String, vararg sources: SourceFile) = Row(name, sources.toList(), emptyList())

        @JvmStatic
        fun rows(): List<Arguments> {
            val refused = issueRows() + surfaceEventRows() + aliasRows() + commandRows() + stateRows()
            return (refused + validRows() + handlerRows()).map { Arguments.of(it) }
        }

        /** The event of a generic class, in the issue's five shapes. */
        private fun issueRows(): List<Row> = listOf(
            refused(
                "an aggregate whose event class has a type parameter",
                cart("@OnCommand fun onPack(cmd: PackCart) = listOf(Packed(cmd.sku), Envelope(cmd.sku))", ON_ENVELOPE),
            ),
            refused(
                "produces listing the generic event class",
                cart(
                    "@OnCommand(produces = [Packed::class, Envelope::class])\n" +
                        "fun onPack(cmd: PackCart) = listOf(Packed(cmd.sku), Envelope(cmd.sku))",
                    ON_ENVELOPE,
                ),
            ),
            refused(
                "a bare handler of the module's generic event",
                cart(handlers = ON_ENVELOPE),
                saga("@OnEvent fun onEnvelope(event: Envelope<String>) = Unit"),
            ),
            refused(
                "a typed handler of the module's generic event",
                cart(handlers = ON_ENVELOPE),
                saga("@OnEvent fun onEnvelope(event: StateTypedEvent<CartState, Envelope<String>>) = Unit"),
            ),
            refused(
                "a shared subscription of a concrete and the generic event",
                cart(handlers = ON_ENVELOPE),
                saga(
                    "@OnEvent(subscription = \"envelopes\") " +
                        "fun onPacked(event: StateTypedEvent<CartState, Packed>) = Unit\n" +
                        "@OnEvent(subscription = \"envelopes\") " +
                        "fun onEnvelope(event: StateTypedEvent<CartState, Envelope<String>>) = Unit",
                ),
            ),
        )

        /** The further shapes of the surface's events: a return type, `<*>`, two instantiations, a sealed parent, a peer. */
        private fun surfaceEventRows(): List<Row> = listOf(
            refused(
                "a command function whose return type is the generic event",
                cart("@OnCommand fun onPack(cmd: PackCart): Envelope<String> = Envelope(cmd.sku)", ON_ENVELOPE),
            ),
            refused(
                "a sourcing function taking the generic event star-projected",
                cart(handlers = "@OnSourcing fun onEnvelope(event: Envelope<*>) = Unit"),
                error = "$STATE: sourcing function onEnvelope takes sample.shop.Envelope<*>, a class with type " +
                    "parameters: $EVENT_REASON",
            ),
            refused(
                "two sourcing functions of two instantiations of one generic class, refused once",
                cart(handlers = "$ON_ENVELOPE\n@OnSourcing fun onNumber(event: Envelope<Int>) = Unit"),
            ),
            refused(
                "a generic event class reached through a sealed type",
                cart(
                    handlers = "@OnSourcing fun onCart(event: CartEvent) = Unit",
                    types = "sealed interface CartEvent\ndata class Boxed<T>(val value: T) : CartEvent",
                ),
                error = "$STATE: sourcing function onCart takes sample.shop.CartEvent, whose event class " +
                    "sample.shop.Boxed has type parameters: $EVENT_REASON",
            ),
            refused(
                "a handler of a generic event class no aggregate of the module takes",
                cart(),
                saga(
                    "@OnEvent fun onRemote(event: StateTypedEvent<RemoteState, Remote<String>>) = Unit",
                    "class RemoteState\ndata class Remote<T>(val value: T)",
                ),
                error = "sample.shop.EnvelopeSaga: handler EnvelopeSaga.onRemote takes " +
                    "sample.shop.Remote<kotlin.String>, a class with type parameters: $EVENT_REASON",
            ),
            refused(
                "a handler of another context's sealed type with a generic event class",
                cart(),
                saga(
                    "@OnEvent fun onRemote(event: StateTypedEvent<RemoteState, RemoteEvent>) = Unit",
                    "class RemoteState\nsealed interface RemoteEvent\ndata class Opened(val id: String) : RemoteEvent\n" +
                        "data class Boxed<T>(val value: T) : RemoteEvent",
                ),
                error = "sample.shop.EnvelopeSaga: handler EnvelopeSaga.onRemote takes sample.shop.RemoteEvent, whose " +
                    "event class sample.shop.Boxed has type parameters: $EVENT_REASON",
            ),
            refused(
                "a bare handler of a generic event class no aggregate of the module takes",
                cart(),
                saga("@OnEvent fun onRemote(event: Remote<String>) = Unit", "data class Remote<T>(val value: T)"),
                error = "sample.shop.EnvelopeSaga: handler EnvelopeSaga.onRemote takes " +
                    "sample.shop.Remote<kotlin.String>, a class with type parameters: $EVENT_REASON",
            ),
        )

        /** A generic class named through a type alias: refused as any alias is, a class being what is bound. */
        private fun aliasRows(): List<Row> = listOf(
            refused(
                "a sourcing function taking an alias of the generic event",
                cart(
                    handlers = "@OnSourcing fun onText(event: TextEnvelope) = Unit",
                    types = "typealias TextEnvelope = Envelope<String>",
                ),
                error = "$STATE: sourcing function onText takes sample.shop.TextEnvelope: a sourcing function takes " +
                    "the class of its event",
            ),
            refused(
                "a command function taking an alias of a generic command",
                cart(
                    "@OnCommand fun onPack(cmd: PackCart) = Packed(cmd.sku)\n" +
                        "@OnCommand fun onWrap(cmd: TextWrap) = Packed(cmd.value)",
                    types = "data class Wrap<T>(val value: T)\ntypealias TextWrap = Wrap<String>",
                ),
                error = "$STATE: onWrap takes sample.shop.TextWrap: a command function names the class of its " +
                    "command, as its first parameter X or me.ahoo.wow.api.decide.Command<X>",
            ),
            refused(
                "a handler taking an alias of another context's generic event",
                cart(),
                saga(
                    "@OnEvent fun onRemote(event: StateTypedEvent<RemoteState, TextRemote>) = Unit",
                    "class RemoteState\ndata class Remote<T>(val value: T)\ntypealias TextRemote = Remote<String>",
                ),
                error = "sample.shop.EnvelopeSaga: handler EnvelopeSaga.onRemote takes sample.shop.TextRemote of " +
                    "the aggregate @OnEvent(aggregates) names: name an event class of its context's api, or a sealed " +
                    "type of them",
            ),
        )

        /** The command of a generic class, bound by a command function or mounted. */
        private fun commandRows(): List<Row> = listOf(
            refused(
                "a command function taking a generic command class",
                cart(
                    "@OnCommand fun onPack(cmd: PackCart) = Packed(cmd.sku)\n" +
                        "@OnCommand fun onWrap(cmd: Wrap<String>) = Packed(cmd.value)",
                    types = "data class Wrap<T>(val value: T)",
                ),
                error = "$STATE: onWrap takes sample.shop.Wrap<kotlin.String>, a class with type parameters: " +
                    COMMAND_REASON,
            ),
            refused(
                "a command function taking the admitted command of a generic class",
                cart(
                    "@OnCommand fun onPack(cmd: PackCart) = Packed(cmd.sku)\n" +
                        "@OnCommand fun onWrap(cmd: Command<Wrap<String>>) = Packed(cmd.body.value)",
                    types = "data class Wrap<T>(val value: T)",
                ),
                error = "$STATE: onWrap takes sample.shop.Wrap<kotlin.String>, a class with type parameters: " +
                    COMMAND_REASON,
            ),
            refused(
                "a mounted command of a generic class",
                cart(types = "@MountedCommand(aggregate = \"cart\")\ndata class Note<T>(val value: T)"),
                error = "$STATE: mounted command Note has type parameters: $COMMAND_REASON",
            ),
        )

        /** The state and the root of a generic class. */
        private fun stateRows(): List<Row> = listOf(
            refused(
                "a state with a type parameter",
                cart(state = "data class CartState<T>(var sku: String = \"\")"),
                error = "$STATE: the state CartState has type parameters: a state is read back from its snapshot " +
                    "by its class alone, so a type argument is lost: declare the state without type parameters (a " +
                    "generic base class with a concrete subclass as the state stays valid)",
            ),
            refused(
                "a root built from its state, with a type parameter",
                SourceFile.kotlin(
                    "Cart.kt",
                    """
                    package sample.shop

                    import me.ahoo.wow.api.annotation.AggregateRoot
                    import me.ahoo.wow.api.annotation.CreateAggregate
                    import me.ahoo.wow.api.annotation.OnCommand

                    @CreateAggregate
                    data class PackCart(val sku: String)
                    data class Packed(val sku: String)

                    class CartState {
                        fun onSourcing(event: Packed) = Unit
                    }

                    @AggregateRoot
                    class Cart<T>(private val state: CartState) {
                        @OnCommand fun onPack(cmd: PackCart) = Packed(cmd.sku)
                    }
                    """.trimIndent(),
                ),
                error = "sample.shop.Cart: the aggregate root Cart has type parameters, which the generated model, " +
                    "constructing it by its class alone, cannot give: declare the root without type parameters (a " +
                    "generic base class with a concrete subclass as the root stays valid)",
            ),
        )

        /** A handler of a generic supertype of the module's events, which reads the concrete events bound. */
        private fun handlerRows(): List<Row> = listOf(
            valid(
                "a handler of an open generic base class of the module's events",
                cart(
                    handlers = "@OnSourcing fun onNamed(event: Named) = Unit",
                    types = "open class Labelled<T>(open val label: T)\n" +
                        "class Named(override val label: String) : Labelled<String>(label)",
                ),
                saga(
                    "@OnEvent fun onLabelled(event: StateTypedEvent<CartState, Labelled<*>>) = Unit\n" +
                        "@OnEvent fun onAny(event: Labelled<*>) = Unit",
                ),
            ),
            valid(
                "a shared subscription member of a generic sealed parent",
                cart(
                    handlers = "@OnSourcing fun onCart(event: CartEvent<*>) = Unit",
                    types = "sealed interface CartEvent<T>\ndata class Labelled(val label: String) : CartEvent<String>",
                ),
                saga(
                    "@OnEvent(subscription = \"carts\") " +
                        "fun onPacked(event: StateTypedEvent<CartState, Packed>) = Unit\n" +
                        "@OnEvent(subscription = \"carts\") " +
                        "fun onCart(event: StateTypedEvent<CartState, CartEvent<*>>) = Unit",
                ),
            ),
            valid(
                "a shared subscription member of a type alias of the module's event",
                cart(types = "typealias Boxed = Packed"),
                saga(
                    "@OnEvent(subscription = \"carts\") fun onBoxed(event: StateTypedEvent<CartState, Boxed>) = Unit\n" +
                        "@OnEvent(subscription = \"carts\") fun onPacked(event: Packed) = Unit",
                ),
            ),
            valid(
                "a handler of the module's sealed type with a generic subclass no sourcing function takes",
                cart(
                    handlers = "@OnSourcing fun onLabelled(event: Labelled) = Unit",
                    types = "sealed interface CartEvent\ndata class Labelled(val label: String) : CartEvent\n" +
                        "data class Boxed<T>(val value: T) : CartEvent",
                ),
                saga("@OnEvent fun onCart(event: StateTypedEvent<CartState, CartEvent>) = Unit"),
            ),
        )

        /** What stays valid: the framework's wrappers, generic bases, generic properties and a generic sealed parent. */
        private fun validRows(): List<Row> = listOf(
            valid(
                "the framework's wrappers around concrete classes",
                cart(
                    "@OnCommand fun onPack(cmd: Command<PackCart>) = Packed(cmd.body.sku)",
                    "@OnSourcing fun onCommitted(event: Moved, commit: EventStream) = Unit\n" +
                        "@OnCommand fun onMove(cmd: Move) = Moved(cmd.to)",
                    types = "data class Move(val to: String)\ndata class Moved(val to: String)",
                ),
                saga(
                    "@OnEvent fun onPacked(event: StateTypedEvent<CartState, Packed>) = Unit\n" +
                        "@OnEvent fun onMoved(event: Moved) = Unit",
                    "@Projection class CartProjection { @OnEvent fun onCart(event: StateEvent<CartState>) = Unit }",
                ),
            ),
            valid(
                "a generic base class whose subclasses bind concrete classes",
                LEDGER,
            ),
            valid(
                "concrete classes with generic properties",
                cart(
                    "@OnCommand fun onPack(cmd: PackCart) = Packed(cmd.sku)\n" +
                        "@OnCommand fun onTag(cmd: Tag) = Tagged(cmd.tags, mapOf(\"a\" to setOf(1)))",
                    "@OnSourcing fun onTagged(event: Tagged) = Unit",
                    types = "data class Tag(val tags: List<String>)\n" +
                        "data class Tagged(val tags: List<String>, val counts: Map<String, Set<Int>>)",
                ),
            ),
            valid(
                "a generic sealed parent whose concrete subclasses are the events",
                cart(
                    handlers = "@OnSourcing fun onCart(event: CartEvent<*>) = Unit",
                    types = "sealed interface CartEvent<T>\ndata class Labelled(val label: String) : CartEvent<String>",
                ),
            ),
        )
    }
}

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

import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * #7315: a function that carries one of Wow's handler annotations and that no model of the module binds is a compile
 * error naming it and the class it belongs in; the processor dropped each of these without a word.
 */
@OptIn(ExperimentalCompilerApi::class)
class UnboundHandlersTest {
    private val options = mapOf(ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop")

    private fun cart(rest: String, members: String = ""): SourceFile = SourceFile.kotlin(
        "Cart.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AfterCommand
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnCommitted
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.OnRejected
        import me.ahoo.wow.api.annotation.OnSchedule
        import me.ahoo.wow.api.annotation.OnSourcing
        import me.ahoo.wow.api.annotation.Projection
        import me.ahoo.wow.api.schedule.ScheduleTick
        import me.ahoo.wow.api.subscribe.CommandReceipt
        import me.ahoo.wow.api.subscribe.StateEvent

        @CreateAggregate
        data class Create(@me.ahoo.wow.api.annotation.AggregateId val id: String)
        data class Created(val id: String)
        data class Add(val item: String)
        data class Added(val item: String)

        @AggregateRoot
        class Cart(private val state: CartState) {
            fun onCommand(command: Create): Created = Created(command.id)
            $members
        }

        class CartState {
            fun onSourcing(event: Created) {}
        }

        $rest
        """.trimIndent(),
    )

    private fun messages(source: SourceFile): String {
        val (_, result) = compileModel("generate", options, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        return result.messages
    }

    private fun unbound(name: String, annotation: String, owner: String): String =
        "function $name is annotated @$annotation, but no model of the module binds it: a handler is a member of $owner."

    @Test
    fun `a handler at the top level of a file should be a compile error naming it and its class, for each annotation`() {
        val messages = messages(
            cart(
                """
                @OnEvent fun onCreated(event: StateEvent<CartState>) {}
                @OnSchedule(name = "nightly", cron = "0 0 3 * * *") fun nightly(tick: ScheduleTick): List<Any> = emptyList()
                @OnRejected fun onRejected(receipt: CommandReceipt.Rejected<Add>): List<Any> = emptyList()
                @OnCommitted fun onCommitted(receipt: CommandReceipt.Committed<Add>): List<Any> = emptyList()
                @OnCommand fun onAdd(command: Add): Added = Added(command.item)
                @AfterCommand fun afterAdd(command: Add) {}
                @OnSourcing fun onAdded(event: Added) {}
                """.trimIndent(),
            ),
        )
        messages.assert()
            .contains(unbound("sample.onCreated", "OnEvent", "a @Projection, @Reactor or @Saga class"))
            .contains(unbound("sample.nightly", "OnSchedule", "a @Saga class"))
            .contains(unbound("sample.onRejected", "OnRejected", "a @Saga class"))
            .contains(unbound("sample.onCommitted", "OnCommitted", "a @Saga class"))
            .contains(unbound("sample.onAdd", "OnCommand", "its @AggregateRoot class, or the aggregate's state"))
            .contains(unbound("sample.afterAdd", "AfterCommand", "its @AggregateRoot class, or the aggregate's state"))
            .contains(
                unbound(
                    "sample.onAdded",
                    "OnSourcing",
                    "the aggregate's state, or its @AggregateRoot class when the root is its own state",
                ),
            )
    }

    @Test
    fun `a handler no model binds should be a compile error wherever it is declared`() {
        val aggregate = "its @AggregateRoot class, or the aggregate's state"
        val messages = messages(
            cart(
                members = """
                    companion object {
                        @OnCommand fun onCompanion(command: Add): Added = Added(command.item)
                    }

                    class Nested {
                        @OnCommand fun onNested(command: Add): Added = Added(command.item)
                    }
                """.trimIndent(),
                rest = """
                    @OnCommand fun Cart.onExtension(command: Add): Added = Added(command.item)

                    fun outer() {
                        @OnCommand fun onLocal(command: Add): Added = Added(command.item)
                        fun middle() {
                            @AfterCommand fun afterNested(command: Add) {}
                        }
                    }

                    class Helper {
                        @OnCommand fun onHelper(command: Add): Added = Added(command.item)
                    }

                    object Handlers {
                        @AfterCommand fun afterObject(command: Add) {}
                    }

                    @Projection
                    class CartProjection {
                        @OnEvent fun onCreated(event: StateEvent<CartState>) {}
                        @OnCommand fun onProjected(command: Add): Added = Added(command.item)
                    }
                """.trimIndent(),
            ),
        )
        messages.assert()
            .contains(unbound("sample.Cart.Companion.onCompanion", "OnCommand", aggregate))
            .contains(unbound("sample.Cart.Nested.onNested", "OnCommand", aggregate))
            .contains(unbound("sample.onExtension", "OnCommand", aggregate))
            .contains(unbound("onLocal (local to sample.outer)", "OnCommand", aggregate))
            .contains(unbound("afterNested (local to middle (local to sample.outer))", "AfterCommand", aggregate))
            .contains(unbound("sample.Helper.onHelper", "OnCommand", aggregate))
            .contains(unbound("sample.Handlers.afterObject", "AfterCommand", aggregate))
            .contains(unbound("sample.CartProjection.onProjected", "OnCommand", aggregate))
            .doesNotContain("sample.CartProjection.onCreated is annotated")
    }

    @Test
    fun `a module whose handlers its models bind, or a base class may bind, should compile`() {
        val (_, result) = compileModel(
            "generate",
            options,
            cart(
                """
                fun helper(event: Added) {}

                // A processor of another module may extend it: its compilation reads the handler.
                abstract class CartHandlers {
                    @OnEvent fun onCreated(event: StateEvent<CartState>) {}
                }
                """.trimIndent(),
            ),
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }

    @Test
    fun `a handler in a round that waits for its context's name should still be reported`() {
        // The context's name is a constant another processor generates in the first round: that round cannot read it,
        // and the model processor waits for the next, which gives none of the first round's files again.
        val source = SourceFile.kotlin(
            "Shop.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.OnCommand

            @BoundedContext(name = GeneratedNames.CONTEXT)
            object Shop

            data class Add(val item: String)
            data class Added(val item: String)

            @OnCommand fun onAdd(command: Add): Added = Added(command.item)
            """.trimIndent(),
        )
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(source) + NineXStubs.SOURCES
            configureKsp {
                symbolProcessorProviders += GeneratedNamesProvider()
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions[ModelSymbolProcessorProvider.OPTION] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(unbound("sample.onAdd", "OnCommand", "its @AggregateRoot class, or the aggregate's state"))
    }

    @Test
    fun `an unannotated onCommand on a concrete class without @AggregateRoot should emit a warning`() {
        val (_, result) = compileModel(
            "generate",
            options,
            cart(
                """
                class ForgottenAggregate {
                    fun onCommand(command: Add): Added = Added(command.item)
                }

                class MultiForgottenAggregate {
                    fun onCommand(command: Create): Created = Created(command.id)
                    fun onCommand(command: Add): Added = Added(command.item)
                }
                """.trimIndent(),
            ),
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .contains(
                "class sample.ForgottenAggregate declares onCommand without @AggregateRoot: it is not compiled into " +
                    "an aggregate model. Annotate it @AggregateRoot, or silence with " +
                    "@Suppress(\"UnboundOnCommand\") if it is not an aggregate.",
            )
            .contains(
                "class sample.MultiForgottenAggregate declares onCommand (2 functions) without @AggregateRoot: it is " +
                    "not compiled into an aggregate model. Annotate it @AggregateRoot, or silence with " +
                    "@Suppress(\"UnboundOnCommand\") if it is not an aggregate.",
            )
            .doesNotContain("sample.Cart declares onCommand")
    }

    @Test
    fun `non-aggregate helpers, overrides, open bases and suppressed onCommand classes should not warn`() {
        val (_, result) = compileModel(
            "generate",
            options,
            cart(
                """
                interface CommandListener { fun onCommand(command: Add) }
                class ListenerImpl : CommandListener { override fun onCommand(command: Add) {} }
                open class OpenBase { fun onCommand(command: Add): Added = Added(command.item) }
                object UtilityObject { fun onCommand(command: Add): Added = Added(command.item) }
                class NonHandlerHelpers {
                    fun onCommand() {}
                    private fun onCommand(command: Add): Added = Added(command.item)
                    fun String.onCommand(command: Add): Added = Added(command.item)
                }
                @Suppress("UnboundOnCommand")
                class SuppressedByClass { fun onCommand(command: Add): Added = Added(command.item) }
                class SuppressedByFunction {
                    @Suppress("UnboundOnCommand")
                    fun onCommand(command: Add): Added = Added(command.item)
                }
                @me.ahoo.wow.api.annotation.WowGenerated
                class GeneratedHolder { fun onCommand(command: Add): Added = Added(command.item) }
                @Projection
                class NamedProjection { @OnEvent fun onCommand(event: StateEvent<CartState>) {} }
                """.trimIndent(),
            ),
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("without @AggregateRoot")
    }

    @Test
    fun `an aggregate whose onCommand lives on its state class should not warn`() {
        val source = SourceFile.kotlin(
            "StateCommand.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class Open(@AggregateId val id: String)
            data class Opened(val id: String)

            @AggregateRoot
            class Ledger(private val state: LedgerState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }

            class LedgerState {
                fun onSourcing(event: Opened) {}
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("without @AggregateRoot")

        // Even a module with no @AggregateRoot at all warns when a class declares onCommand without @AggregateRoot.
        val lonely = SourceFile.kotlin(
            "Lonely.kt",
            """
            package sample

            data class Ping(val id: String)
            data class Pong(val id: String)

            object Container {
                class ForgottenNested {
                    fun onCommand(command: Ping): Pong = Pong(command.id)
                }
            }
            """.trimIndent(),
        )
        val (_, lonelyResult) = compileModel("generate", emptyMap(), lonely)
        lonelyResult.exitCode.assert().withFailMessage { lonelyResult.messages }
            .isEqualTo(KotlinCompilation.ExitCode.OK)
        lonelyResult.messages.assert().contains(
            "class sample.Container.ForgottenNested declares onCommand without @AggregateRoot",
        )
    }

    /** Generates `sample.GeneratedNames` in its first round, a constant of the context's name. */
    private class GeneratedNamesProvider : SymbolProcessorProvider {
        override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor = object : SymbolProcessor {
            private var generated = false

            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (!generated) {
                    generated = true
                    val text = "package sample\n\nobject GeneratedNames { const val CONTEXT = \"shop\" }\n"
                    environment.codeGenerator.createNewFile(Dependencies(false), "sample", "GeneratedNames").use {
                        it.write(text.toByteArray())
                    }
                }
                return emptyList()
            }
        }
    }
}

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
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * Every handler a model declares is bound under a key the kernel looks up, or the build fails saying what to change
 * (#8432): the kernel finds a command function by its command body's class, so a command function of an interface, an
 * abstract or a sealed class would handle nothing; and a function named or annotated for a handler on the class of the
 * aggregate that does not read it would be bound by nothing. A mounted command is found by its name, so a polymorphic
 * one is not refused.
 */
@OptIn(ExperimentalCompilerApi::class)
class HandlerKeysTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
    )

    /**
     * A cart whose commands are declared by [commands], with the further functions [root] and [state]; its root extends
     * [rootSuper] when given.
     */
    private fun cart(commands: String, root: String, state: String, rootSuper: String): SourceFile = SourceFile.kotlin(
        "Cart.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.MountedCommand
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnSourcing
        import me.ahoo.wow.api.decide.Command

        @CreateAggregate
        data class Create(val name: String)
        data class Created(val name: String)
        data class Added(val item: String)
        $commands

        @AggregateRoot
        class Cart(private val state: CartState)$rootSuper {
            fun onCommand(command: Create): Created = Created(command.name)
            $root
        }

        open class CartState {
            fun onSourcing(event: Created) {}
            fun onSourcing(event: Added) {}
            $state
        }
        """.trimIndent(),
    )

    /** A case of the table: the problem the build reports, or null when it compiles. */
    private class Row(val name: String, val sources: List<SourceFile>, val problem: String?)

    private fun row(
        name: String,
        commands: String,
        problem: String?,
        root: String = "",
        state: String = "",
        rootSuper: String = "",
        others: List<SourceFile> = emptyList(),
    ) = Row(name, others + cart(commands, root, state, rootSuper), problem)

    /** `CartCommand`, of [kind], with its commands `Add` and `Remove`, constructed by [call]. */
    private fun hierarchy(kind: String, call: String = "") = """
        $kind CartCommand
        data class Add(val item: String) : CartCommand$call
        data class Remove(val item: String) : CartCommand$call
    """.trimIndent()

    /** `ImportCommand`, of [kind], marked `@MountedCommand`, with its command `ImportCart`, constructed by [call]. */
    private fun mountedParent(kind: String, call: String = "") = """
        @MountedCommand(aggregate = "cart", transformsTo = [Create::class])
        $kind ImportCommand
        data class ImportCart(val name: String) : ImportCommand$call
    """.trimIndent()

    private val handlesParent = "fun onCommand(command: CartCommand): Added = Added(\"x\")"
    private val fix = "the kernel finds a command function by its command's class, so no command of it would be " +
        "handled. Take each command class"
    private val shared = "in a function of its own; functions that share their code call a private function of the " +
        "root. A sourcing function may take a sealed type, as an event is no route; each command is one, with its own " +
        "name and creation"

    private val javaCommand = SourceFile.java(
        "JavaCommand.java",
        """
        package sample;

        public abstract class JavaCommand {
        }
        """.trimIndent(),
    )

    private val rows = listOf(
        row(
            "a command function of a sealed interface",
            hierarchy("sealed interface"),
            "onCommand takes sample.CartCommand, a sealed interface: $fix (Add, Remove) $shared",
            root = handlesParent,
        ),
        row(
            "a command function of a sealed class",
            hierarchy("sealed class", "()"),
            "onCommand takes sample.CartCommand, a sealed class: $fix (Add, Remove) $shared",
            root = handlesParent,
        ),
        row(
            "a command function of an abstract class",
            hierarchy("abstract class", "()"),
            "onCommand takes sample.CartCommand, an abstract class: $fix $shared",
            root = handlesParent,
        ),
        row(
            "a command function of a plain interface",
            hierarchy("interface"),
            "onCommand takes sample.CartCommand, an interface: $fix $shared",
            root = handlesParent,
        ),
        row(
            "an annotated command function taking the admitted command of a sealed interface",
            hierarchy("sealed interface"),
            "handle takes sample.CartCommand, a sealed interface: $fix (Add, Remove) $shared",
            root = "@OnCommand fun handle(command: Command<CartCommand>): Added = Added(\"x\")",
        ),
        row(
            "a hierarchy handled per concrete class",
            hierarchy("sealed interface"),
            null,
            root = """
                fun onCommand(command: Add): Added = Added(command.item)
                fun onCommand(command: Remove): Added = Added(command.item)
            """.trimIndent(),
        ),
        row(
            "a command function of a Java abstract class",
            "data class Add(val item: String) : JavaCommand()",
            "onCommand takes sample.JavaCommand, an abstract class: $fix $shared",
            root = "fun onCommand(command: JavaCommand): Added = Added(\"x\")",
            others = listOf(javaCommand),
        ),
        row(
            "a command function of a type parameter",
            "",
            "onCommand takes sample.Cart.onCommand.T: a command function names the class of its command, as its first parameter X or " +
                "me.ahoo.wow.api.decide.Command<X>",
            root = "fun <T : Any> onCommand(command: T): Added = Added(\"x\")",
        ),
        // Admission finds a mounted command by its name and reads its body as its class, a polymorphic one included.
        row("a mounted sealed interface", mountedParent("sealed interface"), null),
        row(
            "an unannotated command function on the state",
            "data class Add(val item: String)",
            "the state CartState's function onCommand is named onCommand: command functions are the aggregate " +
                "root's, so move it to Cart",
            state = "fun onCommand(command: Add): Added = Added(command.item)",
        ),
        row(
            "an unannotated after hook on the state",
            "",
            "the state CartState's function afterCommand is named afterCommand: after hooks are the aggregate " +
                "root's, so move it to Cart",
            state = "fun afterCommand(command: Any): List<Any> = emptyList()",
        ),
        row(
            "an unannotated sourcing function on a root built from its state",
            "",
            "the aggregate root Cart's function onSourcing is named onSourcing: sourcing functions are the " +
                "state's, so move it to CartState",
            root = "fun onSourcing(event: Added) {}",
        ),
        row("a root that extends its state, inheriting its sourcing functions", "", null, rootSuper = " : CartState()"),
        row(
            "a root that extends its state, inheriting an annotated sourcing function",
            "data class Noted(val note: String)",
            null,
            state = "@OnSourcing fun apply(event: Noted) {}",
            rootSuper = " : CartState()",
        ),
        row(
            "private helpers named like handlers on the other class",
            "data class Add(val item: String)",
            null,
            root = "private fun onSourcing(event: Added) = Unit",
            state = "private fun onCommand(command: Add) = Unit",
        ),
    )

    @TestFactory
    fun `a handler key should be a class the kernel looks up, or the build should say what to change`() =
        rows.map { row ->
            DynamicTest.dynamicTest(row.name) {
                val (_, result) = compileModel("generate", options, *row.sources.toTypedArray())
                if (row.problem == null) {
                    result.exitCode.assert().withFailMessage { result.messages }
                        .isEqualTo(KotlinCompilation.ExitCode.OK)
                } else {
                    result.exitCode.assert().withFailMessage { result.messages }
                        .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
                    result.messages.assert().contains(row.problem)
                }
            }
        }
}

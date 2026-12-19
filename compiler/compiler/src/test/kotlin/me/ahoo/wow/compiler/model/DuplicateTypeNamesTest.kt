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
 * Two event types, or two command types (mounted ones included), of one aggregate with one name are refused at build
 * time (#9846): the kernel refuses them when the host builds the model, so on `main` the build passed and the service
 * failed at start. What the kernel accepts builds: a command and an event of one name, names that differ in case, and
 * one name in two aggregates.
 */
@OptIn(ExperimentalCompilerApi::class)
class DuplicateTypeNamesTest {
    /** A case: the module's [sources] and the processor's [errors] it expects, each a fragment of one report. */
    class Row(val name: String, val sources: List<SourceFile>, val errors: List<String>) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `two types of one kind of one aggregate with one name are refused`(row: Row) {
        val (_, result) = compileModel("generate", modelOptions(), *row.sources.toTypedArray())
        val errors = reports(result)
        errors.assert().withFailMessage { result.messages }.hasSize(row.errors.size)
        row.errors.forEach { error -> errors.assert().withFailMessage { result.messages }.anyMatch { error in it } }
        val exit = if (row.errors.isEmpty()) KotlinCompilation.ExitCode.OK else KotlinCompilation.ExitCode.COMPILATION_ERROR
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(exit)
    }

    companion object {
        private val IMPORTS = """
            package sample.shop

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.MountedCommand
            import me.ahoo.wow.api.annotation.Name

        """.trimIndent() + "\n"

        private fun reports(result: JvmCompilationResult): List<String> = result.messages.lines()
            .filter { it.startsWith("e: [ksp] ") }
            .map { it.removePrefix("e: [ksp] ").replace(Regex("^\\S+\\.kt:\\d+: "), "") }

        /** The cart, deciding [decide] and evolving [state], beside [types]. */
        private fun cart(types: String, decide: String, state: String) = SourceFile.kotlin(
            "Cart.kt",
            IMPORTS + """
                |@CreateAggregate data class OpenCart(@AggregateId val id: String)
                |data class CartOpened(val id: String)
                |$types
                |
                |@AggregateRoot
                |class Cart(private val state: CartState) {
                |    fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                |    $decide
                |}
                |
                |class CartState {
                |    fun onSourcing(event: CartOpened) = Unit
                |    $state
                |}
            """.trimMargin(),
        )

        private const val EVENT_REFUSAL = "the kernel refuses two event types of one aggregate with one name"
        private const val COMMAND_REFUSAL = "the kernel refuses two command types of one aggregate with one name"

        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#9846 two nested event classes of one simple name",
                listOf(
                    cart(
                        types = """
                            sealed interface CartEvent { data class Added(val sku: String) : CartEvent }
                            sealed interface ItemEvent { data class Added(val sku: String) : ItemEvent }
                        """.trimIndent(),
                        decide = "",
                        state = "fun onSourcing(event: CartEvent.Added) = Unit\n" +
                            "    fun onSourcing(event: ItemEvent.Added) = Unit",
                    ),
                ),
                listOf(
                    "event sample.shop.CartEvent.Added's name \"Added\" is also the name of event " +
                        "sample.shop.ItemEvent.Added: $EVENT_REFUSAL",
                    "event sample.shop.ItemEvent.Added's name \"Added\" is also the name of event " +
                        "sample.shop.CartEvent.Added: $EVENT_REFUSAL",
                ),
            ),
            Row(
                "#9846 two event classes given one @Name",
                listOf(
                    cart(
                        types = "@Name(\"added\") data class ItemAdded(val sku: String)\n" +
                            "@Name(\"added\") data class LineAdded(val sku: String)",
                        decide = "",
                        state = "fun onSourcing(event: ItemAdded) = Unit\n    fun onSourcing(event: LineAdded) = Unit",
                    ),
                ),
                listOf(
                    "event sample.shop.ItemAdded's name \"added\" is also the name of event sample.shop.LineAdded",
                    "event sample.shop.LineAdded's name \"added\" is also the name of event sample.shop.ItemAdded",
                ),
            ),
            Row(
                "#9846 two event classes of one simple name in two packages",
                listOf(
                    cart(
                        types = "",
                        decide = "",
                        state = "fun onSourcing(event: sample.shop.v1.ItemAdded) = Unit\n" +
                            "    fun onSourcing(event: sample.shop.v2.ItemAdded) = Unit",
                    ),
                    SourceFile.kotlin("V1.kt", "package sample.shop.v1\n\ndata class ItemAdded(val sku: String)\n"),
                    SourceFile.kotlin("V2.kt", "package sample.shop.v2\n\ndata class ItemAdded(val sku: String)\n"),
                ),
                listOf(
                    "event sample.shop.v1.ItemAdded's name \"ItemAdded\" is also the name of event " +
                        "sample.shop.v2.ItemAdded: $EVENT_REFUSAL",
                    "event sample.shop.v2.ItemAdded's name \"ItemAdded\" is also the name of event " +
                        "sample.shop.v1.ItemAdded: $EVENT_REFUSAL",
                ),
            ),
            Row(
                "#9846 two command classes given one @Name",
                listOf(
                    cart(
                        types = "@Name(\"rename\") data class RenameCart(@AggregateId val id: String)\n" +
                            "@Name(\"rename\") data class RetitleCart(@AggregateId val id: String)",
                        decide = "fun onCommand(command: RenameCart): CartOpened = CartOpened(command.id)\n" +
                            "    fun onCommand(command: RetitleCart): CartOpened = CartOpened(command.id)",
                        state = "",
                    ),
                ),
                listOf(
                    "command sample.shop.RenameCart's name \"rename\" is also the name of command " +
                        "sample.shop.RetitleCart: $COMMAND_REFUSAL",
                    "command sample.shop.RetitleCart's name \"rename\" is also the name of command " +
                        "sample.shop.RenameCart: $COMMAND_REFUSAL",
                ),
            ),
            Row(
                "#9846 two mounted commands given one @Name",
                listOf(
                    cart(
                        types = """
                            @MountedCommand(aggregate = "cart") @Name("mark") data class MarkCart(val id: String)
                            @MountedCommand(aggregate = "cart") @Name("mark") data class FlagCart(val id: String)
                        """.trimIndent(),
                        decide = "",
                        state = "",
                    ),
                ),
                listOf(
                    "command sample.shop.MarkCart's name \"mark\" is also the name of command sample.shop.FlagCart",
                    "command sample.shop.FlagCart's name \"mark\" is also the name of command sample.shop.MarkCart",
                ),
            ),
            Row(
                "a mounted command named as a decided one is reported once, as before",
                listOf(
                    cart(
                        types = "@MountedCommand(aggregate = \"cart\") @Name(\"OpenCart\") " +
                            "data class Reopen(val id: String)",
                        decide = "",
                        state = "",
                    ),
                ),
                listOf("mounted command OpenCart has the name of a command of the aggregate"),
            ),
            Row(
                "a command and an event of one name build: the kernel keeps their names apart",
                listOf(
                    cart(
                        types = "@Name(\"rename\") data class RenameCart(@AggregateId val id: String)\n" +
                            "@Name(\"rename\") data class CartRenamed(val id: String)",
                        decide = "fun onCommand(command: RenameCart): CartRenamed = CartRenamed(command.id)",
                        state = "fun onSourcing(event: CartRenamed) = Unit",
                    ),
                ),
                emptyList(),
            ),
            Row(
                "two event names that differ in case build: the kernel compares names as they are",
                listOf(
                    cart(
                        types = "@Name(\"added\") data class ItemAdded(val sku: String)\n" +
                            "@Name(\"Added\") data class LineAdded(val sku: String)",
                        decide = "",
                        state = "fun onSourcing(event: ItemAdded) = Unit\n    fun onSourcing(event: LineAdded) = Unit",
                    ),
                ),
                emptyList(),
            ),
            Row(
                "one event name in two aggregates builds: the kernel compares names within an aggregate",
                listOf(
                    cart(types = "", decide = "", state = ""),
                    SourceFile.kotlin(
                        "Order.kt",
                        IMPORTS + """
                            |@CreateAggregate data class OpenOrder(@AggregateId val id: String)
                            |@Name("CartOpened") data class OrderOpened(val id: String)
                            |
                            |@AggregateRoot
                            |class Order(private val state: OrderState) {
                            |    fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.id)
                            |}
                            |
                            |class OrderState {
                            |    fun onSourcing(event: OrderOpened) = Unit
                            |}
                        """.trimMargin(),
                    ),
                ),
                emptyList(),
            ),
        )
    }
}

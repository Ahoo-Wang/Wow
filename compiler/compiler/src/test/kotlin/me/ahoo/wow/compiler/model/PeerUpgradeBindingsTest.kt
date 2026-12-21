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
 * A handler of another context's events binds the upgrades their api classes carry on themselves (#7644): the generated
 * binding calls `upgrading` for each class the handler takes that carries one, with the class's revision.
 */
@OptIn(ExperimentalCompilerApi::class)
class PeerUpgradeBindingsTest {
    private val options = modelOptions()

    /** A module with an aggregate of its own, which the processor needs to bind processors at all. */
    private val model = SourceFile.kotlin(
        "Model.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate

        @CreateAggregate
        data class Open(val note: Int)
        data class Opened(val note: Int)

        @AggregateRoot
        class Account {
            fun onCommand(command: Open): Opened = Opened(command.note)
            fun onSourcing(event: Opened) = Unit
        }
        """.trimIndent(),
    )

    /** Billing's api: `Paid` at revision 3 with its whole chain, `Declined` at 2 with none, `Voided` at 1. */
    private val billingApi = compileLibrary(
        SourceFile.kotlin(
            "BillingEvents.kt",
            """
            package billing

            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.JsonNode
            import tools.jackson.databind.node.ObjectNode

            sealed interface PaymentEvent

            @Revision(3)
            data class Paid(val amount: Int, val currency: String) : PaymentEvent {
                companion object {
                    @Upgrade(event = Paid::class, from = 1)
                    fun fromCents(node: ObjectNode): ObjectNode = node.put("amount", node.get("cents").asInt() / 100)

                    @Upgrade(event = Paid::class, from = 2)
                    fun withCurrency(node: JsonNode): JsonNode = (node as ObjectNode).put("currency", "CNY")
                }
            }

            @Revision(2)
            data class Declined(val reason: String) : PaymentEvent

            data class Voided(val id: String) : PaymentEvent
            """.trimIndent(),
        ),
    )

    private val paid = ".upgrading(billing.Paid::class.java, 3, kotlin.collections.mapOf(" +
        "1 to me.ahoo.wow.kernel.EventUpgrade { node -> billing.Paid.Companion.fromCents(node as " +
        "tools.jackson.databind.node.ObjectNode) }, " +
        "2 to me.ahoo.wow.kernel.EventUpgrade { node -> billing.Paid.Companion.withCurrency(node) }))"

    private fun generated(processors: SourceFile, file: String): String {
        val (compilation, result) = compileModelAgainst("generate", options, listOf(billingApi), model, processors)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return compilation.workingDir.walkTopDown().first { it.isFile && it.name == file }.readText()
    }

    @Test
    fun `a handler of another context's events should bind the upgrades of each class it takes`() {
        val processors = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample

            import billing.Declined
            import billing.Paid
            import billing.PaymentEvent
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Projection
            class Ledger {
                @OnEvent(aggregates = ["billing.payment"])
                fun onPaid(event: StateTypedEvent<Any?, Paid>) = Unit

                @OnEvent
                fun onAny(event: StateTypedEvent<Any?, PaymentEvent>) = Unit

                @OnEvent(aggregates = ["billing.payment"])
                fun onDeclined(event: Declined) = Unit

                @OnEvent(aggregates = ["billing.payment"])
                fun onStream(event: StateEvent<*>) = Unit
            }
            """.trimIndent(),
        )
        val bindings = generated(processors, "LedgerSubscriptions.kt")
        val byHandler = bindings.split(
            "ProcessorBinding.project"
        ).drop(1).associateBy { it.substringAfter("\"Ledger\", \"").substringBefore('"') }
        byHandler.getValue("onPaid").assert().contains(paid)
        // A sealed type binds each of its concrete classes that carries upgrades.
        byHandler.getValue("onAny").assert().contains(paid).doesNotContain("billing.Declined::class.java, 2")
        // A class that carries none binds nothing; nor does a handler of the whole stream, which reads every revision.
        byHandler.getValue("onDeclined").assert().doesNotContain(".upgrading(")
        byHandler.getValue("onStream").assert().doesNotContain(".upgrading(")
    }

    @Test
    fun `a shared saga should bind the upgrades of its members' classes once`() {
        val processors = SourceFile.kotlin(
            "Billing.kt",
            """
            package sample

            import billing.Paid
            import billing.PaymentEvent
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class BillingSaga {
                @OnEvent(aggregates = ["billing.payment"], subscription = "billing")
                fun onPaid(event: Paid) = Unit

                @OnEvent(aggregates = ["billing.payment"], subscription = "billing")
                fun onAny(event: PaymentEvent) = Unit
            }
            """.trimIndent(),
        )
        val bindings = generated(processors, "BillingSagaSubscriptions.kt")
        bindings.assert().contains(paid)
        bindings.split(".upgrading(billing.Paid::class.java").size.assert().isEqualTo(2)
    }

    @Suppress("LongMethod") // The peer api in two languages, the processor and the bindings, whole.
    @Test
    fun `a Java event class's static upgrade and a named companion object should be bound`() {
        val api = compileLibrary(
            SourceFile.java(
                "Shipped.java",
                """
                package shipping;

                import me.ahoo.wow.api.annotation.Revision;
                import me.ahoo.wow.api.annotation.Upgrade;
                import tools.jackson.databind.node.ObjectNode;

                @Revision(2)
                public record Shipped(String carrier) {
                    @Upgrade(event = Shipped.class, from = 1)
                    public static ObjectNode carrierUnknown(ObjectNode node) {
                        return node.put("carrier", "unknown");
                    }
                }
                """.trimIndent(),
            ),
            SourceFile.kotlin(
                "Delivered.kt",
                """
                package shipping

                import me.ahoo.wow.api.annotation.Revision
                import me.ahoo.wow.api.annotation.Upgrade
                import tools.jackson.databind.node.ObjectNode

                @Revision(2)
                data class Delivered(val at: String) {
                    companion object Upgrades {
                        @Upgrade(event = Delivered::class, from = 1)
                        fun atUnknown(node: ObjectNode): ObjectNode = node.put("at", "")
                    }
                }
                """.trimIndent(),
            ),
        )
        val processors = SourceFile.kotlin(
            "Tracker.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import shipping.Delivered
            import shipping.Shipped

            @Projection
            class Tracker {
                @OnEvent(aggregates = ["shipping.shipment"])
                fun onShipped(event: Shipped) = Unit

                @OnEvent(aggregates = ["shipping.shipment"])
                fun onDelivered(event: Delivered) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModelAgainst("generate", options, listOf(api), model, processors)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        compilation.workingDir.walkTopDown().first { it.isFile && it.name == "TrackerSubscriptions.kt" }.readText()
            .assert()
            .contains("shipping.Shipped.carrierUnknown(node as tools.jackson.databind.node.ObjectNode)")
            .contains("shipping.Delivered.Upgrades.atUnknown(node as tools.jackson.databind.node.ObjectNode)")
    }

    @Test
    fun `an upgrade of a peer's class the generated binding cannot call should fail the compilation`() {
        val api = compileLibrary(
            SourceFile.kotlin(
                "Shipping.kt",
                """
                package shipping

                import me.ahoo.wow.api.annotation.Revision
                import me.ahoo.wow.api.annotation.Upgrade
                import tools.jackson.databind.node.ObjectNode

                @Revision(2)
                data class Shipped(val carrier: String) {
                    companion object {
                        @Upgrade(event = Shipped::class, from = 1)
                        internal fun hidden(node: ObjectNode): ObjectNode = node

                        @Upgrade(event = Shipped::class, from = 2)
                        fun beyond(node: ObjectNode): ObjectNode = node

                        @Upgrade(event = Shipped::class, from = 1)
                        fun again(node: ObjectNode): ObjectNode = node
                    }
                }
                """.trimIndent(),
            ),
        )
        val processors = SourceFile.kotlin(
            "Tracker.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import shipping.Shipped

            @Projection
            class Tracker {
                @OnEvent(aggregates = ["shipping.shipment"])
                fun onShipped(event: Shipped) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModelAgainst("generate", options, listOf(api), model, processors)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("upgrade shipping.Shipped.Companion.hidden is internal, in the module of Shipped")
            .contains("upgrade shipping.Shipped.Companion.beyond of Shipped from revision 2: Shipped is at revision 2")
            .contains(
                "two upgrades of Shipped from revision 1: shipping.Shipped.Companion.hidden, shipping.Shipped.Companion.again"
            )
    }
}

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
 * #7454: warns when two or more `@OnEvent` handlers of one `@Saga` read the same source aggregate type and send
 * commands (`derives`, `schedules`) to a common target aggregate type from separate subscriptions.
 */
@OptIn(ExperimentalCompilerApi::class)
class UnorderedSagaHandlersTest {
    private val options = modelOptions(module = null)

    private val aggregates = SourceFile.kotlin(
        "Aggregates.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateId
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate

        @CreateAggregate data class CreateOrder(@AggregateId val id: String)
        data class CancelOrder(val reason: String)
        data class OrderCreated(val id: String)
        data class OrderConfirmed(val id: String)
        data class OrderCancelled(val id: String)
        data class OrderShipped(val id: String)

        class OrderState {
            fun onSourcing(event: OrderCreated) {}
            fun onSourcing(event: OrderConfirmed) {}
            fun onSourcing(event: OrderCancelled) {}
            fun onSourcing(event: OrderShipped) {}
        }

        @AggregateRoot
        class Order(private val state: OrderState) {
            fun onCommand(command: CreateOrder): OrderCreated = OrderCreated(command.id)
            fun onCommand(command: CancelOrder): OrderCancelled = OrderCancelled("o")
        }

        @CreateAggregate data class CreateStock(@AggregateId val id: String)
        data class ReserveStock(val qty: Int)
        data class ReleaseStock(val qty: Int)
        data class CommitStock(val qty: Int)
        data class StockCreated(val id: String)
        data class StockReserved(val qty: Int)
        data class StockReleased(val qty: Int)
        data class StockCommitted(val qty: Int)

        class StockState {
            fun onSourcing(event: StockCreated) {}
            fun onSourcing(event: StockReserved) {}
            fun onSourcing(event: StockReleased) {}
            fun onSourcing(event: StockCommitted) {}
        }

        @AggregateRoot
        class Stock(private val state: StockState) {
            fun onCommand(command: CreateStock): StockCreated = StockCreated(command.id)
            fun onCommand(command: ReserveStock): StockReserved = StockReserved(command.qty)
            fun onCommand(command: ReleaseStock): StockReleased = StockReleased(command.qty)
            fun onCommand(command: CommitStock): StockCommitted = StockCommitted(command.qty)
        }
        """.trimIndent(),
    )

    @Test
    fun `separate saga handlers reading one source and targeting one local aggregate should warn`() {
        val saga = SourceFile.kotlin(
            "OrderStockSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.annotation.Sends
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.subscribe.SagaContext
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class OrderStockSaga {
                @OnEvent
                fun onConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)

                @OnEvent
                @Sends(schedules = [ReleaseStock::class])
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>, context: SagaContext) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().contains(
            "sample.OrderStockSaga: handlers OrderStockSaga.onConfirmed, OrderStockSaga.onCancelled read shop.order " +
                "and send commands to shop.stock from separate subscriptions, so their commands may reach shop.stock " +
                "out of order: share one subscription with @OnEvent(subscription = \"…\") (see \"Order between " +
                "handlers\" in the sagas guide), or silence with @Suppress(\"UnorderedSagaHandlers\") if they are " +
                "independent",
        )
    }

    @Test
    fun `handlers in one shared subscription, targeting different aggregates, or reading different sources should not warn`() {
        val saga = SourceFile.kotlin(
            "OrderedAndDisjointSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.schedule.ScheduleTick
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class OrderedSaga {
                @OnEvent(subscription = "stock")
                fun onConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)

                @OnEvent(subscription = "stock")
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>): CommandRequest<ReleaseStock> =
                    ReleaseStock(1).toCommandRequest(event.ref.id)

                // Targets shop.order, not shop.stock: disjoint target.
                @OnEvent
                fun onCreated(event: StateTypedEvent<OrderState, OrderCreated>): CommandRequest<CancelOrder> =
                    CancelOrder("x").toCommandRequest(event.ref.id)

                // Reads shop.stock, not shop.order: disjoint source.
                @OnEvent
                fun onStockReserved(event: StateTypedEvent<StockState, StockReserved>): CommandRequest<CommitStock> =
                    CommitStock(1).toCommandRequest(event.ref.id)

                // Scheduled job is not an @OnEvent handler.
                @OnSchedule(name = "nightly", cron = "0 0 3 * * *")
                fun nightly(tick: ScheduleTick): CommandRequest<CommitStock> =
                    CommitStock(1).toCommandRequest("s1")
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("from separate subscriptions")
    }

    @Test
    fun `a shared subscription beside another standalone handler for the same source and target should still warn`() {
        val saga = SourceFile.kotlin(
            "PartialSharedSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class PartialSharedSaga {
                @OnEvent(subscription = "stock")
                fun onConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)

                @OnEvent(subscription = "stock")
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>): CommandRequest<ReleaseStock> =
                    ReleaseStock(1).toCommandRequest(event.ref.id)

                @OnEvent
                fun onShipped(event: StateTypedEvent<OrderState, OrderShipped>): CommandRequest<CommitStock> =
                    CommitStock(1).toCommandRequest(event.ref.id)
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().contains(
            "sample.PartialSharedSaga: handlers PartialSharedSaga.stock, PartialSharedSaga.onShipped read " +
                "shop.order and send commands to shop.stock from separate subscriptions",
        )
    }

    @Test
    fun `suppressing UnorderedSagaHandlers on either handler or on the saga silences the warning`() {
        val saga = SourceFile.kotlin(
            "SuppressedSagas.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class PairSuppressedSaga {
                @OnEvent @Suppress("UnorderedSagaHandlers")
                fun onConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)
                @OnEvent
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>): CommandRequest<ReleaseStock> =
                    ReleaseStock(1).toCommandRequest(event.ref.id)
            }

            @Saga @Suppress("UnorderedSagaHandlers")
            class ClassSuppressedSaga {
                @OnEvent
                fun onConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)
                @OnEvent
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>): CommandRequest<ReleaseStock> =
                    ReleaseStock(1).toCommandRequest(event.ref.id)
            }

            @Saga
            class ThreeWithOneSuppressedSaga {
                @OnEvent @Suppress("UnorderedSagaHandlers")
                fun onConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)
                @OnEvent
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>): CommandRequest<ReleaseStock> =
                    ReleaseStock(1).toCommandRequest(event.ref.id)
                @OnEvent
                fun onShipped(event: StateTypedEvent<OrderState, OrderShipped>): CommandRequest<CommitStock> =
                    CommitStock(1).toCommandRequest(event.ref.id)
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .doesNotContain("PairSuppressedSaga")
            .doesNotContain("ClassSuppressedSaga")
            .contains(
                "sample.ThreeWithOneSuppressedSaga: handlers ThreeWithOneSuppressedSaga.onCancelled, " +
                    "ThreeWithOneSuppressedSaga.onShipped read shop.order and send commands to shop.stock from " +
                    "separate subscriptions",
            )
    }

    @Test
    fun `explicit aggregate sources should warn when split across subscriptions`() {
        val saga = SourceFile.kotlin(
            "ExplicitAggregatesSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class ExplicitAggregatesSaga {
                @OnEvent(aggregates = ["inventory.stock"])
                fun onFirst(event: StateEvent<*>): CommandRequest<CancelOrder> =
                    CancelOrder("a").toCommandRequest(event.ref.id)
                @OnEvent(aggregates = ["inventory.stock"])
                fun onSecond(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<CancelOrder> =
                    CancelOrder("b").toCommandRequest(event.ref.id)
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .contains(
                "sample.ExplicitAggregatesSaga: handlers ExplicitAggregatesSaga.onFirst, " +
                    "ExplicitAggregatesSaga.onSecond read inventory.stock and send commands to shop.order from " +
                    "separate subscriptions",
            )
            .doesNotContain("read shop.order")
    }

    @Test
    fun `handlers of a peer event should find no local source even when naming a local state`() {
        val peerEvent = SourceFile.kotlin(
            "PeerEvents.kt",
            """
            package peer

            data class PeerReserved(val qty: Int)
            data class PeerReleased(val qty: Int)
            """.trimIndent(),
        )
        val saga = SourceFile.kotlin(
            "PeerEventSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.subscribe.StateTypedEvent
            import peer.PeerReleased
            import peer.PeerReserved

            @Saga
            class PeerEventSaga {
                @OnEvent
                fun onReserved(event: StateTypedEvent<OrderState, PeerReserved>): CommandRequest<CancelOrder> =
                    CancelOrder("r").toCommandRequest(event.ref.id)
                @OnEvent
                fun onReleased(event: StateTypedEvent<OrderState, PeerReleased>): CommandRequest<CancelOrder> =
                    CancelOrder("x").toCommandRequest(event.ref.id)
            }

            @Saga
            class SharedPeerEventSaga {
                @OnEvent(subscription = "peer")
                fun onPeerReserved(event: StateTypedEvent<OrderState, PeerReserved>): CommandRequest<CancelOrder> =
                    CancelOrder("r").toCommandRequest(event.ref.id)
                @OnEvent(subscription = "peer")
                fun onPeerReleased(event: StateTypedEvent<OrderState, PeerReleased>): CommandRequest<CancelOrder> =
                    CancelOrder("x").toCommandRequest(event.ref.id)
                @OnEvent
                fun onLocalConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<CancelOrder> =
                    CancelOrder("c").toCommandRequest(event.ref.id)
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, peerEvent, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .doesNotContain("PeerEventSaga")
            .doesNotContain("SharedPeerEventSaga")
    }

    @Test
    fun `multiple unordered source-target pairs in one saga should emit warnings in deterministic order`() {
        val saga = SourceFile.kotlin(
            "MultiPairSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.client.toCommandRequest
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class MultiPairSaga {
                @OnEvent
                fun onOrderConfirmed(event: StateTypedEvent<OrderState, OrderConfirmed>): CommandRequest<ReserveStock> =
                    ReserveStock(1).toCommandRequest(event.ref.id)
                @OnEvent
                fun onOrderCancelled(event: StateTypedEvent<OrderState, OrderCancelled>): CommandRequest<ReleaseStock> =
                    ReleaseStock(1).toCommandRequest(event.ref.id)
                @OnEvent
                fun onOrderCreated(event: StateTypedEvent<OrderState, OrderCreated>): CommandRequest<CancelOrder> =
                    CancelOrder("a").toCommandRequest(event.ref.id)
                @OnEvent
                fun onOrderShipped(event: StateTypedEvent<OrderState, OrderShipped>): CommandRequest<CancelOrder> =
                    CancelOrder("b").toCommandRequest(event.ref.id)
                @OnEvent
                fun onStockReserved(event: StateTypedEvent<StockState, StockReserved>): CommandRequest<CancelOrder> =
                    CancelOrder("c").toCommandRequest(event.ref.id)
                @OnEvent
                fun onStockReleased(event: StateTypedEvent<StockState, StockReleased>): CommandRequest<CancelOrder> =
                    CancelOrder("d").toCommandRequest(event.ref.id)
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, aggregates, saga)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val orderToOrder = result.messages.indexOf("read shop.order and send commands to shop.order")
        val orderToStock = result.messages.indexOf("read shop.order and send commands to shop.stock")
        val stockToOrder = result.messages.indexOf("read shop.stock and send commands to shop.order")
        (orderToOrder in 0 until orderToStock && orderToStock < stockToOrder).assert().isTrue()
    }
}

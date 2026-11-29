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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.compiler.model.source.ModelProviderSource
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.contextOf
import me.ahoo.wow.manifest.ManifestTree
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URLClassLoader

/**
 * A saga's one handler of several events of an aggregate, through their sealed supertype (`StateTypedEvent<S, E>`
 * with `E` the supertype): one subscription, whose source lists each event, called once for each event of a commit
 * that is an `E`, in the commit's order, so the commands it derives from one aggregate's events keep their order.
 */
@OptIn(ExperimentalCompilerApi::class)
class SagaSupertypeEventTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
    )

    private val model = SourceFile.kotlin(
        "Model.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate

        sealed interface OrderEvent
        data class OrderPlaced(val item: String) : OrderEvent
        data class OrderCancelled(val reason: String) : OrderEvent
        data class OrderNoted(val note: String)

        @CreateAggregate
        data class PlaceOrder(val item: String)
        data class CancelOrder(val reason: String)

        @AggregateRoot
        class Order {
            fun onCommand(command: PlaceOrder): OrderPlaced = OrderPlaced(command.item)
            fun onCommand(command: CancelOrder): List<Any> = listOf(OrderNoted("n"), OrderCancelled(command.reason))
            fun onSourcing(event: OrderPlaced) = Unit
            fun onSourcing(event: OrderCancelled) = Unit
            fun onSourcing(event: OrderNoted) = Unit
        }

        sealed interface StockCommand
        @CreateAggregate
        data class OpenStock(val sku: String)
        data class Reserve(val order: String) : StockCommand
        data class Release(val order: String) : StockCommand
        data class StockOpened(val sku: String)
        data class Reserved(val order: String)
        data class Released(val order: String)

        @AggregateRoot
        class Stock {
            fun onCommand(command: OpenStock): StockOpened = StockOpened(command.sku)
            fun onCommand(command: Reserve): Reserved = Reserved(command.order)
            fun onCommand(command: Release): Released = Released(command.order)
            fun onSourcing(event: StockOpened) = Unit
            fun onSourcing(event: Reserved) = Unit
            fun onSourcing(event: Released) = Unit
        }
        """.trimIndent(),
    )

    private val saga = SourceFile.kotlin(
        "StockSaga.kt",
        """
        package sample

        import me.ahoo.wow.api.aggregate.AggregateType
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.Saga
        import me.ahoo.wow.api.client.CommandRequest
        import me.ahoo.wow.api.subscribe.StateTypedEvent

        @Saga
        class StockSaga {
            /** Reserves the placed item and releases it when the order is cancelled: one handler, one order. */
            @OnEvent
            fun onOrder(event: StateTypedEvent<Order, OrderEvent>): CommandRequest<StockCommand> {
                val stock = AggregateType("shop", "stock").ref(event.ref.tenantId, "mug")
                return when (event.event) {
                    is OrderPlaced -> CommandRequest.to(stock, Reserve(event.ref.id))
                    is OrderCancelled -> CommandRequest.to(stock, Release(event.ref.id))
                }
            }
        }
        """.trimIndent(),
    )

    @Test
    fun `a saga's handler of a sealed event supertype should take each of its events in the commit's order`(): Unit =
        runBlocking {
            val (compilation, result) = compileModel("generate", options, model, saga)
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            val fragment = compilation.workingDir.walkTopDown().first { it.isFile && it.name == "shop-domain.json" }
            val manifest = ManifestTree.read(
                jacksonObjectMapper().readValue(fragment, Map::class.java),
                ManifestTree.REFUSE
            )
            val subscription = manifest.contexts.single().subscriptions.single()
            subscription.name.assert().isEqualTo("StockSaga.onOrder")
            subscription.source.aggregates.assert().containsExactly("order")
            subscription.source.events.assert().containsExactly("OrderCancelled", "OrderPlaced")

            val services = compilation.workingDir.walkTopDown().first {
                it.isFile && it.name == ModelProviderSource.MODEL_PROVIDER
            }
            val loader =
                URLClassLoader(arrayOf(services.parentFile.parentFile.parentFile.toURI().toURL()), result.classLoader)
            val handler = ModelProvider.load(loader).single().processors(Dependencies.NONE).single()
            handler.eventType.assert().isEqualTo(loader.loadClass("sample.OrderEvent"))
            fun event(name: String, value: String) =
                loader.loadClass("sample.$name").getConstructor(String::class.java).newInstance(value)
            val stream = StateEvent(
                ref = AggregateType("shop", "order").ref("t", "o-1"),
                version = 2,
                commandId = "c",
                requestId = "r",
                commandType = "shop.order.CancelOrder",
                commitTime = 1,
                events = listOf(event("OrderPlaced", "mug"), event("OrderNoted", "n"), event("OrderCancelled", "late")),
                state = loader.loadClass("sample.Order").getConstructor().newInstance(),
            )
            val derived = handler.invoke(stream, contextOf(FunctionKind.SAGA, "shop", handler.name, stream))
            // One call per event that is an OrderEvent, in order: the reservation, then the release, to the one stock.
            derived.map { it.body.toString() }.assert().containsExactly("Reserve(order=o-1)", "Release(order=o-1)")
            derived.map { it.ref.id }.distinct().assert().containsExactly("mug")
            // A commit without an OrderEvent is passed over, its state undecoded.
            handler.skips(listOf(event("OrderNoted", "n"))).assert().isTrue()
        }
}

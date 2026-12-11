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
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.SubscriptionStart
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.net.URLClassLoader

/** Compile-time validation, codegen and Manifest fragment tests for `@OnEvent(subscription = "…")` (#7453). */
@OptIn(ExperimentalCompilerApi::class)
class SharedSagaSubscriptionTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
    )

    private val aggregateSource = SourceFile.kotlin(
        "OrderAggregate.kt",
        """
        package sample.shop

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.Name
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnSourcing

        @CreateAggregate
        data class PlaceOrder(val sku: String)
        data class CancelOrder(val reason: String)
        data class OrderCreated(val sku: String)
        data class OrderCancelled(val reason: String)
        @CreateAggregate
        data class CreateOther(val code: String)
        data class OtherCreated(val code: String)

        data class ReserveStock(val sku: String)
        data class ReleaseStock(val sku: String)
        data class ExpireOrder(val reason: String)
        data class CheckLimit(val sku: String)

        @AggregateRoot
        @Name("order")
        data class OrderState(var sku: String = "sku-1") {
            @OnCommand
            fun onPlace(cmd: PlaceOrder) = OrderCreated(cmd.sku)

            @OnCommand
            fun onCancel(cmd: CancelOrder) = OrderCancelled(cmd.reason)

            @OnSourcing
            fun onCreated(event: OrderCreated) { sku = event.sku }

            @OnSourcing
            fun onCancelled(event: OrderCancelled) = Unit
        }

        @AggregateRoot
        @Name("other")
        data class OtherState(var code: String = "") {
            @OnCommand
            fun onCreate(cmd: CreateOther) = OtherCreated(cmd.code)

            @OnSourcing
            fun onCreated(event: OtherCreated) { code = event.code }
        }
        """,
    )

    private fun compile(vararg extra: SourceFile) = compileModel(
        "generate",
        options,
        aggregateSource,
        *extra,
    ).second

    private fun sharedOrderSagaSource() = SourceFile.kotlin(
        "OrderSaga.kt",
        """
        package sample.shop

        import me.ahoo.wow.api.aggregate.AggregateType
        import me.ahoo.wow.api.annotation.Blocking
        import me.ahoo.wow.api.annotation.Name
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.OnRejected
        import me.ahoo.wow.api.annotation.Retry
        import me.ahoo.wow.api.annotation.Saga
        import me.ahoo.wow.api.annotation.Sends
        import me.ahoo.wow.api.client.CommandRequest
        import me.ahoo.wow.api.schedule.ScheduleRule
        import me.ahoo.wow.api.subscribe.CommandReceipt
        import me.ahoo.wow.api.subscribe.SagaContext
        import me.ahoo.wow.api.subscribe.StateTypedEvent
        import reactor.core.publisher.Mono
        import kotlin.time.Duration.Companion.minutes

        val STOCK = AggregateType("inventory", "stock")

        @Saga
        @Retry(maxAttempts = 4, initialBackoff = "100ms")
        class OrderSaga {
            @OnEvent(subscription = "stock", start = OnEvent.Start.BEGINNING)
            @Name("legacyCreated")
            @Sends(derives = [ReserveStock::class], schedules = [ExpireOrder::class], calls = [CheckLimit::class])
            fun onCreated(
                event: StateTypedEvent<OrderState, OrderCreated>,
                context: SagaContext,
            ): CommandRequest<ReserveStock> {
                context.schedule("dl", ScheduleRule.after(5.minutes), CommandRequest.to(event.ref, ExpireOrder("timeout")))
                return CommandRequest.to(STOCK.ref(event.ref.tenantId, event.event.sku), ReserveStock(event.event.sku))
            }

            @Blocking
            @OnEvent(subscription = "stock", start = OnEvent.Start.BEGINNING)
            fun onCancelled(event: OrderCancelled): Mono<CommandRequest<ReleaseStock>> =
                Mono.just(CommandRequest.to(STOCK.ref("t-1", event.reason), ReleaseStock(event.reason)))

            @OnRejected
            fun onReserveRejected(rejected: CommandReceipt.Rejected<ReserveStock>) = Unit
        }
        """,
    )

    @Test
    fun `shared saga members should emit one ordered Manifest entry with handlers`() {
        val result = compile(sharedOrderSagaSource())
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.OK)

        val fragmentFile = File(
            result.outputDirectory.parentFile,
            "ksp/sources/resources/${Manifest.FRAGMENT_DIRECTORY}/shop-domain.json",
        )
        val manifest = ManifestTree.read(
            jacksonObjectMapper().readValue(fragmentFile.readBytes(), Map::class.java),
            ManifestTree.REFUSE,
        )
        val subscription = manifest.contexts.single().subscriptions.first { it.name == "OrderSaga.stock" }
        subscription.start.assert().isEqualTo(SubscriptionStart.BEGINNING)
        subscription.source.aggregates.assert().containsExactly("order")
        subscription.source.events.assert().containsExactly("OrderCancelled", "OrderCreated")
        subscription.derives.assert().containsExactly(
            Manifest.schemaRef("sample.shop.ReleaseStock"),
            Manifest.schemaRef("sample.shop.ReserveStock"),
        )
        subscription.schedules.assert().containsExactly(Manifest.schemaRef("sample.shop.ExpireOrder"))
        subscription.calls.assert().containsExactly(Manifest.schemaRef("sample.shop.CheckLimit"))
        subscription.retry?.maxAttempts.assert().isEqualTo(4)
        subscription.handlers.map { it.name }.assert().containsExactly(
            "OrderSaga.legacyCreated",
            "OrderSaga.onCancelled",
        )
        subscription.handlers[0].events.assert().containsExactly("OrderCreated")
        subscription.handlers[0].derives.assert().containsExactly(Manifest.schemaRef("sample.shop.ReserveStock"))
        subscription.handlers[0].schedules.assert().containsExactly(Manifest.schemaRef("sample.shop.ExpireOrder"))
        subscription.handlers[0].calls.assert().containsExactly(Manifest.schemaRef("sample.shop.CheckLimit"))
        subscription.handlers[1].events.assert().containsExactly("OrderCancelled")
        subscription.handlers[1].derives.assert().containsExactly(Manifest.schemaRef("sample.shop.ReleaseStock"))
    }

    private fun sampleCommit(loader: ClassLoader, orderRef: me.ahoo.wow.api.aggregate.AggregateRef): StateEvent<Any> {
        val stateClass = loader.loadClass("sample.shop.OrderState")
        val createdClass = loader.loadClass("sample.shop.OrderCreated")
        val cancelledClass = loader.loadClass("sample.shop.OrderCancelled")
        return StateEvent(
            ref = orderRef,
            version = 2,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.order.PlaceOrder",
            commitTime = 1L,
            events = listOf(
                createdClass.getConstructor(String::class.java).newInstance("sku-1"),
                cancelledClass.getConstructor(String::class.java).newInstance("sku-1"),
            ),
            state = stateClass.getConstructor(String::class.java).newInstance("sku-1"),
            causation = Causation("corr-1", "cmd-1"),
        )
    }

    @Test
    fun `generated shared saga binding should preserve member identities and order`() {
        val result = compile(sharedOrderSagaSource())
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.OK)

        val resources = File(result.outputDirectory.parentFile, "ksp/sources/resources").toURI().toURL()
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL(), resources), javaClass.classLoader)
        val binding = ModelProvider.load(loader).single().processors(Dependencies.NONE).single()
        binding.name.assert().isEqualTo("OrderSaga.stock")
        binding.isShared.assert().isTrue()
        binding.startFrom.assert().isEqualTo(StartFrom.BEGINNING)
        binding.retry?.maxAttempts.assert().isEqualTo(4)
        binding.members.map { it.name }.assert().containsExactly("OrderSaga.legacyCreated", "OrderSaga.onCancelled")
        binding.members.map { it.blocking }.assert().containsExactly(false, true)

        val orderRef = AggregateType("shop", "order").ref("t-1", "o-1")
        val stockRef = AggregateType("inventory", "stock").ref("t-1", "sku-1")
        val commit = sampleCommit(loader, orderRef)
        val commands = runBlocking {
            binding.invoke(commit, ExecutionSagaContext(ExecutionId("shop", "OrderSaga.stock", orderRef, 2), commit))
        }
        commands.map { it.body.javaClass.simpleName }.assert().containsExactly(
            "ReserveStock",
            "ReleaseStock",
            "SetSchedule",
        )
        val execCreated = ExecutionId("shop", "OrderSaga.legacyCreated", orderRef, 2)
        val execCancelled = ExecutionId("shop", "OrderSaga.onCancelled", orderRef, 2)
        val reserveClass = loader.loadClass("sample.shop.ReserveStock")
        val releaseClass = loader.loadClass("sample.shop.ReleaseStock")
        commands[0].id.assert().isEqualTo(
            ExecutionSagaContext.derivedId(execCreated, stockRef, reserveClass, eventIndex = 0),
        )
        commands[1].id.assert().isEqualTo(
            ExecutionSagaContext.derivedId(execCancelled, stockRef, releaseClass, eventIndex = 1),
        )
    }

    @Test
    fun `peer stream shared saga with nullable state and matching reordered retry should compile`() {
        val saga = SourceFile.kotlin(
            "PeerSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Retry
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            data class PeerView(val id: String)
            data class PeerA(val id: String)
            data class PeerB(val id: String)

            @Saga
            class PeerSaga {
                @OnEvent(aggregates = ["peer.order"], subscription = "sync")
                @Retry(maxAttempts = 3, recoverable = [IllegalStateException::class, IllegalArgumentException::class])
                fun onA(event: StateTypedEvent<PeerView?, PeerA>) = Unit

                @OnEvent(aggregates = ["peer.order"], subscription = "sync")
                @Retry(maxAttempts = 3, recoverable = [IllegalArgumentException::class, IllegalStateException::class])
                fun onB(event: StateTypedEvent<PeerView?, PeerB>) = Unit
            }
            """,
        )
        val result = compile(saga)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.OK)
    }

    @Test
    fun `shared subscription on Projection or Reactor should be refused`() {
        val projection = SourceFile.kotlin(
            "BadProjection.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Projection
            class BadProjection {
                @OnEvent(subscription = "shared")
                fun onCreated(event: StateTypedEvent<OrderState, OrderCreated>) = Unit

                @OnEvent(subscription = "shared")
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>) = Unit
            }
            """,
        )
        val projResult = compile(projection)
        projResult.exitCode.assert().isNotEqualTo(KotlinCompilation.ExitCode.OK)
        projResult.messages.assert().contains("only a @Saga's @OnEvent handlers may share a subscription")

        val reactor = SourceFile.kotlin(
            "BadReactor.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Reactor
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Reactor
            class BadReactor {
                @OnEvent(subscription = "shared")
                fun onCreated(event: StateTypedEvent<OrderState, OrderCreated>) = Unit

                @OnEvent(subscription = "shared")
                fun onCancelled(event: StateTypedEvent<OrderState, OrderCancelled>) = Unit
            }
            """,
        )
        val reactResult = compile(reactor)
        reactResult.exitCode.assert().isNotEqualTo(KotlinCompilation.ExitCode.OK)
        reactResult.messages.assert().contains("only a @Saga's @OnEvent handlers may share a subscription")
    }

    private fun assertRefused(fileName: String, source: String, vararg expectedMessages: String) {
        val result = compile(SourceFile.kotlin(fileName, source))
        result.exitCode.assert().isNotEqualTo(KotlinCompilation.ExitCode.OK)
        expectedMessages.forEach { result.messages.assert().contains(it) }
    }

    @Test
    fun `StateEvent member and invalid shared subscription name should be refused`() {
        assertRefused(
            "StateEventSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @Saga
            class StateEventSaga {
                @OnEvent(subscription = "stock")
                fun onWhole(event: StateEvent<OrderState>) = Unit

                @OnEvent(subscription = "stock")
                fun onCreated(event: StateTypedEvent<OrderState, OrderCreated>) = Unit
            }
            """,
            "takes a StateEvent",
        )
        assertRefused(
            "BadNameSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class BadNameSaga {
                @OnEvent(subscription = "bad.name")
                fun onCreated(event: OrderCreated) = Unit

                @OnEvent(subscription = "bad.name")
                fun onCancelled(event: OrderCancelled) = Unit
            }
            """,
            "@OnEvent(subscription = \"bad.name\")",
        )
    }

    @Test
    fun `single member and handler name clash should be refused`() {
        assertRefused(
            "SingleMemberSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class SingleMemberSaga {
                @OnEvent(subscription = "lonely")
                fun onCreated(event: OrderCreated) = Unit
            }
            """,
            "requires at least two @OnEvent handlers",
        )
        assertRefused(
            "ClashSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnRejected
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.subscribe.CommandReceipt

            @Saga
            class ClashSaga {
                @OnEvent(subscription = "onFailed")
                fun onCreated(event: OrderCreated) = Unit

                @OnEvent(subscription = "onFailed")
                fun onCancelled(event: OrderCancelled) = Unit

                @OnRejected
                fun onFailed(rejected: CommandReceipt.Rejected<*>) = Unit
            }
            """,
            "which is also a handler name of ClashSaga",
        )
    }

    @Test
    fun `mismatched source aggregates and state types should be refused`() {
        assertRefused(
            "MismatchedAggregatesSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            data class PeerV(val id: String)
            data class PeerE1(val id: String)
            data class PeerE2(val id: String)

            @Saga
            class MismatchedAggregatesSaga {
                @OnEvent(aggregates = ["peer.one"], subscription = "sync")
                fun onOne(event: StateTypedEvent<PeerV, PeerE1>) = Unit

                @OnEvent(aggregates = ["peer.two"], subscription = "sync")
                fun onTwo(event: StateTypedEvent<PeerV, PeerE2>) = Unit
            }
            """,
            "different source aggregates",
        )
        assertRefused(
            "MismatchedStateSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class MismatchedStateSaga {
                @OnEvent(subscription = "mixed")
                fun onOrder(event: OrderCreated) = Unit

                @OnEvent(subscription = "mixed")
                fun onOther(event: OtherCreated) = Unit
            }
            """,
            "different state types",
        )
    }

    @Test
    fun `mismatched start and retry budgets should be refused`() {
        assertRefused(
            "MismatchedStartSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class MismatchedStartSaga {
                @OnEvent(subscription = "stock", start = OnEvent.Start.BEGINNING)
                fun onCreated(event: OrderCreated) = Unit

                @OnEvent(subscription = "stock", start = OnEvent.Start.END)
                fun onCancelled(event: OrderCancelled) = Unit
            }
            """,
            "different @OnEvent(start) settings",
        )
        assertRefused(
            "MismatchedRetrySaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Retry
            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class MismatchedRetrySaga {
                @Retry(maxAttempts = 2)
                @OnEvent(subscription = "stock")
                fun onCreated(event: OrderCreated) = Unit

                @Retry(maxAttempts = 5)
                @OnEvent(subscription = "stock")
                fun onCancelled(event: OrderCancelled) = Unit
            }
            """,
            "different @Retry budgets",
        )
    }

    @Test
    fun `shared member calling own context command should be refused`() {
        assertRefused(
            "OwnCallSaga.kt",
            """
            package sample.shop

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.annotation.Sends

            @Saga
            class OwnCallSaga {
                @OnEvent(subscription = "stock")
                @Sends(calls = [CancelOrder::class])
                fun onCreated(event: OrderCreated) = Unit

                @OnEvent(subscription = "stock")
                fun onCancelled(event: OrderCancelled) = Unit
            }
            """,
            "OwnCallSaga.onCreated",
            "derive it",
        )
    }
}

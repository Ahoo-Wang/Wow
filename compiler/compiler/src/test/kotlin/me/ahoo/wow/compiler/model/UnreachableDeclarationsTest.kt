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
 * Declarations that generated code cannot reach (#9380, #9411): a private or protected `@ServiceRoute` function or
 * handler class, an aggregate root or state class or root constructor that is private or protected, an `@Upgrade`
 * function or enclosing object/class that is private or protected, a `@MountedCommand` that is private or protected,
 * and a processor class, enclosing class, or constructor that is private or protected. Each is refused by the KSP
 * processor naming the declaration, never leaving the build to fail inside a generated file.
 */
@OptIn(ExperimentalCompilerApi::class)
class UnreachableDeclarationsTest {
    private val generated = "/ksp/sources/kotlin/"

    private fun refusedNaming(name: String, source: String, vararg expected: String) {
        val (_, result) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            SourceFile.kotlin(name, source.trimIndent()),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.lines().filter { generated in it }.toList().assert().withFailMessage {
            "the build ended in errors of generated files:\n" +
                result.messages.lines().filter { it.startsWith("e: ") || it.startsWith("w: ") }.joinToString("\n")
        }.isEmpty()
        expected.forEach { result.messages.assert().contains(it) }
    }

    @Test
    fun `a private service route function should be refused naming the function`() {
        refusedNaming(
            "ShopRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute

            data class Entry(val id: String)

            class ShopRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "entries/{id}")
                private suspend fun entry(id: String): Entry = Entry(id)
            }
            """,
            "service route ShopRoutes.entry is private: the generated provider calls it, so it is public or internal",
        )
    }

    @Test
    fun `a protected service route function should be refused naming the function`() {
        refusedNaming(
            "ShopRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute

            data class Entry(val id: String)

            open class ShopRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "entries/{id}")
                protected suspend fun entry(id: String): Entry = Entry(id)
            }
            """,
            "service route ShopRoutes.entry is protected: the generated provider calls it from outside the class, " +
                "so it is public or internal",
        )
    }

    @Test
    fun `an aggregate root with a private constructor should be refused naming the root`() {
        refusedNaming(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenOrder(val owner: String)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order private constructor(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }
            """,
            "aggregate root Order's constructor is private: the generated model constructs it, " +
                "so it is public or internal",
        )
    }

    @Test
    fun `an aggregate root with a protected constructor should be refused naming the root`() {
        refusedNaming(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenOrder(val owner: String)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            open class Order protected constructor(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }
            """,
            "aggregate root Order's constructor is protected: the generated model constructs it from outside " +
                "the class, so it is public or internal",
        )
    }

    @Test
    fun `an upgrade of a private object should be refused naming the object`() {
        refusedNaming(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class OpenOrder(val owner: String)

            @Revision(2)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            private object OrderUpgrades {
                @Upgrade(event = OrderOpened::class, from = 1)
                fun openedFrom1(node: ObjectNode): ObjectNode = node
            }
            """,
            "upgrade sample.OrderUpgrades.openedFrom1 is declared in private OrderUpgrades: the generated model " +
                "names it",
        )
    }

    @Test
    fun `an upgrade in a companion object of a private class should be refused naming the enclosing class`() {
        refusedNaming(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class OpenOrder(val owner: String)

            @Revision(2)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            private class HiddenUpgrades {
                companion object {
                    @Upgrade(event = OrderOpened::class, from = 1)
                    fun openedFrom1(node: ObjectNode): ObjectNode = node
                }
            }
            """,
            "upgrade sample.HiddenUpgrades.Companion.openedFrom1 is declared in private HiddenUpgrades: " +
                "the generated model names it",
        )
    }

    @Test
    fun `a processor with a protected constructor should be refused naming the processor`() {
        refusedNaming(
            "OrderSaga.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.DependencyName
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.subscribe.StateEvent

            @CreateAggregate
            data class OpenOrder(val owner: String)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            @Saga
            open class OrderSaga protected constructor(@DependencyName("clock") val clock: java.time.Clock) {
                @OnEvent
                fun onOpened(event: StateEvent<OrderState>) = Unit
            }
            """,
            "processor OrderSaga's constructor is protected: the generated subscriptions construct it from " +
                "outside the class, so it is public or internal",
        )
    }

    @Test
    fun `a processor nested in a protected or private class should be refused naming the enclosing class`() {
        refusedNaming(
            "NestedProcessors.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent

            @CreateAggregate
            data class Ping(val owner: String)
            data class Ponged(val owner: String)

            @AggregateRoot
            class Pinger {
                fun onCommand(command: Ping): Ponged = Ponged(command.owner)
                fun onSourcing(event: Ponged) = Unit
            }

            class Feature {
                protected class Guarded {
                    @Projection
                    class GuardedProjection {
                        @OnEvent
                        fun onEvent(event: StateEvent<Pinger>) = Unit
                    }
                }

                @Projection
                protected class DirectProtectedProjection {
                    @OnEvent
                    fun onEvent(event: StateEvent<Pinger>) = Unit
                }
            }

            private class PrivateFeature {
                @Projection
                class HiddenNestedProjection {
                    @OnEvent
                    fun onEvent(event: StateEvent<Pinger>) = Unit
                }
            }
            """,
            "processor GuardedProjection is declared in protected Guarded: the generated subscriptions construct it",
            "processor DirectProtectedProjection is protected: the generated subscriptions construct it",
            "processor HiddenNestedProjection is declared in private PrivateFeature: " +
                "the generated subscriptions construct it",
        )
    }

    @Test
    fun `a service route in a private, protected, or nested unreachable class should be refused naming the class`() {
        refusedNaming(
            "UnreachableRouteClasses.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.ServiceRoute

            data class Entry(val id: String)

            private class PrivateShopRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "private-entries/{id}")
                suspend fun privateEntry(id: String): Entry = Entry(id)
            }

            class Holder {
                protected class ProtectedShopRoutes {
                    @ServiceRoute(method = RouteMethod.GET, path = "protected-entries/{id}")
                    suspend fun protectedEntry(id: String): Entry = Entry(id)
                }

                protected class Guarded {
                    class NestedShopRoutes {
                        @ServiceRoute(method = RouteMethod.GET, path = "nested-entries/{id}")
                        suspend fun nestedEntry(id: String): Entry = Entry(id)
                    }
                }
            }
            """,
            "service route PrivateShopRoutes.privateEntry's class PrivateShopRoutes is private: " +
                "the generated provider references it, so it is public or internal",
            "service route ProtectedShopRoutes.protectedEntry's class ProtectedShopRoutes is protected: " +
                "the generated provider references it, so it is public or internal",
            "service route NestedShopRoutes.nestedEntry's class NestedShopRoutes is declared in protected Guarded: " +
                "the generated provider references it, so it is public or internal",
        )
    }

    @Test
    fun `an aggregate root or state that is private, protected, or nested in one should be refused naming it`() {
        refusedNaming(
            "UnreachableRoots.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenOrder(val owner: String)
            data class OrderOpened(val owner: String)

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            private class HiddenState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            class Holder {
                @AggregateRoot
                protected class ProtectedOrder(private val state: OrderState) {
                    fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
                }

                protected class Guarded {
                    @AggregateRoot
                    class NestedOrder {
                        fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
                        fun onSourcing(event: OrderOpened) = Unit
                    }
                }
            }

            @AggregateRoot
            private class PrivateOrder(private val state: HiddenState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }
            """,
            "aggregate root ProtectedOrder is protected: the generated model constructs it, " +
                "so it is public or internal",
            "aggregate root NestedOrder is declared in protected Guarded: the generated model constructs it, " +
                "so it is public or internal",
            "aggregate root PrivateOrder is private: the generated model constructs it, " +
                "so it is public or internal",
            "state HiddenState is private: the generated model constructs it, so it is public or internal",
        )
    }

    @Test
    fun `an upgrade in a protected object, protected class, or protected override should be refused naming it`() {
        refusedNaming(
            "ProtectedUpgrades.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class OpenOrder(val owner: String)

            @Revision(4)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            class Holder {
                protected object OrderUpgrades {
                    @Upgrade(event = OrderOpened::class, from = 1)
                    fun openedFrom1(node: ObjectNode): ObjectNode = node
                }

                protected class GuardedUpgrades {
                    companion object {
                        @Upgrade(event = OrderOpened::class, from = 2)
                        fun openedFrom2(node: ObjectNode): ObjectNode = node
                    }
                }
            }

            open class BaseUpgrades {
                protected open fun openedFrom3(node: ObjectNode): ObjectNode = node
            }

            object OverridingUpgrades : BaseUpgrades() {
                @Upgrade(event = OrderOpened::class, from = 3)
                protected override fun openedFrom3(node: ObjectNode): ObjectNode = node
            }
            """,
            "upgrade sample.Holder.OrderUpgrades.openedFrom1 is declared in protected OrderUpgrades: " +
                "the generated model names it",
            "upgrade sample.Holder.GuardedUpgrades.Companion.openedFrom2 is declared in protected GuardedUpgrades: " +
                "the generated model names it",
            "upgrade sample.OverridingUpgrades.openedFrom3 is protected: the generated model calls it from outside " +
                "the class, so it is public or internal",
        )
    }

    @Test
    fun `a mounted command that is private, protected, or nested in one should be refused naming it`() {
        refusedNaming(
            "UnreachableMountedCommands.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.MountedCommand

            @CreateAggregate
            data class OpenOrder(val owner: String)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
                fun onSourcing(event: OrderOpened) = Unit
            }

            @MountedCommand(aggregate = "order")
            private data class PrivateMounted(val owner: String)

            class Holder {
                protected class Guarded {
                    @MountedCommand(aggregate = "order")
                    data class NestedMounted(val owner: String)
                }
            }
            """,
            "mounted command PrivateMounted is private: the generated model names it, so it is public or internal",
            "mounted command NestedMounted is declared in protected Guarded: the generated model names it, " +
                "so it is public or internal",
        )
    }

    @Test
    fun `internal declarations for routes, root constructor, upgrades and processors should still compile`() {
        val source = SourceFile.kotlin(
            "InternalControls.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.*
            import me.ahoo.wow.api.subscribe.StateEvent
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class OpenOrder(val owner: String)

            @Revision(2)
            data class OrderOpened(val owner: String)

            internal class InternalScope {
                @AggregateRoot
                internal class Order internal constructor(private val state: OrderState) {
                    fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
                }

                @MountedCommand(aggregate = "order")
                internal data class RelayOrder(val owner: String)
            }

            internal class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            internal object OrderUpgrades {
                @Upgrade(event = OrderOpened::class, from = 1)
                internal fun openedFrom1(node: ObjectNode): ObjectNode = node
            }

            data class Entry(val id: String)

            internal class ShopRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "entries/{id}")
                internal suspend fun entry(id: String): Entry = Entry(id)
            }

            @Saga
            internal class OrderSaga internal constructor() {
                @OnEvent
                fun onOpened(event: StateEvent<OrderState>) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }
}

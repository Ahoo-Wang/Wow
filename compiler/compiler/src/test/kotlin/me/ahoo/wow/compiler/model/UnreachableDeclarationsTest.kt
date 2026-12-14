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
 * Declarations that generated code cannot reach (#9380): a private or protected `@ServiceRoute` function, an aggregate
 * root whose constructor is private or protected, an `@Upgrade` of a private object or nested inside a private class,
 * and a processor whose constructor is protected. Each is refused by the KSP processor naming the declaration, never
 * leaving the build to fail inside a generated file.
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
    fun `internal declarations for routes, root constructor, upgrades and processors should still compile`() {
        val source = SourceFile.kotlin(
            "InternalControls.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.annotation.ServiceRoute
            import me.ahoo.wow.api.annotation.Upgrade
            import me.ahoo.wow.api.subscribe.StateEvent
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class OpenOrder(val owner: String)

            @Revision(2)
            data class OrderOpened(val owner: String)

            @AggregateRoot
            class Order internal constructor(private val state: OrderState) {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderOpened) = Unit
            }

            internal object OrderUpgrades {
                @Upgrade(event = OrderOpened::class, from = 1)
                internal fun openedFrom1(node: ObjectNode): ObjectNode = node
            }

            data class Entry(val id: String)

            class ShopRoutes {
                @ServiceRoute(method = RouteMethod.GET, path = "entries/{id}")
                internal suspend fun entry(id: String): Entry = Entry(id)
            }

            @Saga
            class OrderSaga internal constructor() {
                @OnEvent
                fun onOpened(event: StateEvent<OrderState>) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }
}

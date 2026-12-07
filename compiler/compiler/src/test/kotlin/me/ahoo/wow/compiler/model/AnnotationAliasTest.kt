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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.RouteParameterManifest
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * Type aliases of Wow, Kotlin, and Jackson annotations (#7862 items 2 & 3): every inline annotation check, bundle
 * walk, and KSP root discovery (`Resolver.getSymbolsWithAnnotation`) resolves an alias to its underlying annotation
 * class, single-hop or chained.
 */
@OptIn(ExperimentalCompilerApi::class)
class AnnotationAliasTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-server",
    )

    private fun manifestOf(compilation: KotlinCompilation): Manifest {
        val file = compilation.workingDir.walkTopDown()
            .filter { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
            .single()
        return ManifestTree.read(jacksonObjectMapper().readValue(file, Map::class.java), ManifestTree.REFUSE)
    }

    @Test
    fun `service route inline annotation checks follow typealiases`() {
        // Kotlin forbids typealiases to compiler-required `kotlin.Deprecated`; test direct @Deprecated alongside
        // chained @RouteQuery typealias.
        val routeSource = SourceFile.kotlin(
            "AliasedRoutes.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.RouteMethod
            import me.ahoo.wow.api.annotation.RouteQuery
            import me.ahoo.wow.api.annotation.ServiceRoute

            typealias QParam = RouteQuery
            typealias QueryArg = QParam

            data class ItemList(val filter: String)

            class AliasedRoutes {
                @Deprecated("retired")
                @ServiceRoute(method = RouteMethod.GET, path = "items")
                suspend fun items(@QueryArg("q") filter: String?): ItemList = ItemList(filter.orEmpty())
            }
            """.trimIndent(),
        )
        val (routeComp, routeRes) = compileModel("generate", options, routeSource)
        routeRes.exitCode.assert().withFailMessage { routeRes.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val route = manifestOf(routeComp).contexts.single().routes.single()
        route.deprecated.assert().isTrue()
        val expectedQuery = RouteParameterManifest(
            "q",
            RouteParameterManifest.Location.QUERY,
            mapOf("type" to "string"),
            required = false,
        )
        route.parameters.assert().containsExactly(expectedQuery)
    }

    @Test
    fun `error code inline annotation checks follow aggregate root typealiases`() {
        val errorSource = SourceFile.kotlin(
            "AliasedError.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.ErrorCode

            @BoundedContext(name = "shop")
            object ShopContext

            typealias Root = AggregateRoot
            typealias AggRoot = Root

            @CreateAggregate
            data class Open(val name: String)
            data class Opened(val name: String)

            @AggRoot
            class Item(private val state: ItemState) {
                companion object {
                    /** Already closed. */
                    @ErrorCode
                    const val CLOSED = "closed"
                }

                fun onCommand(command: Open): Opened = Opened(command.name)
            }

            class ItemState(val id: String) {
                fun onSourcing(event: Opened) = Unit
            }
            """.trimIndent(),
        )
        val (errComp, errRes) = compileModel("generate", errorSource)
        errRes.exitCode.assert().withFailMessage { errRes.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        manifestOf(errComp).contexts.single().errors.map { it.code }.assert().containsExactly("shop.item.closed")
    }

    @Test
    fun `upgrade inline annotation checks follow Blocking typealiases`() {
        val upgradeSource = SourceFile.kotlin(
            "AliasedUpgrade.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.Blocking
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @BoundedContext(name = "shop")
            object ShopContext

            typealias SlowIo = Blocking
            typealias BlockingAlias = SlowIo

            data class Enter(val amount: Long)
            @Revision(2)
            data class Entered(val amount: Long)

            @AggregateRoot
            class Ledger(private val state: LedgerState) {
                fun onCommand(command: Enter): Entered = Entered(command.amount)
            }

            class LedgerState(val id: String) {
                fun onSourcing(event: Entered) = Unit
            }

            @BlockingAlias
            @Upgrade(event = Entered::class, from = 1)
            fun migrate(node: ObjectNode): ObjectNode = node
            """.trimIndent(),
        )
        val (_, upgRes) = compileModel("generate", upgradeSource)
        upgRes.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        upgRes.messages.assert().contains("is annotated @Blocking: an upgrade does no I/O")
    }

    @Test
    fun `sensitive meta-annotations, AnnotationSet checks and Jackson bundles follow typealiases`() {
        val sensitive = "me.ahoo.wow.api.query.annotation.Sensitive"
        val level = "me.ahoo.wow.api.query.annotation.SensitivityLevel"
        val json = "com.fasterxml.jackson.annotation"
        val writeOnly = "$json.JsonProperty(access = $json.JsonProperty.Access.WRITE_ONLY)"
        val extra = """
            @$sensitive($level.DISPLAY)
            @Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
            annotation class Personal
            typealias PrivateData = Personal
            typealias SecretData = PrivateData

            @$json.JacksonAnnotationsInside @$writeOnly
            @Target(AnnotationTarget.FIELD)
            annotation class HiddenBundle
            typealias VaultAlias = HiddenBundle

            typealias RetryAlias = me.ahoo.wow.api.annotation.Retry
        """.trimIndent()
        val failed = failing(
            """
            @Access @get:SecretData val cell: String get() = department
            @Access @field:VaultAlias var pin: String = ""
            @RetryAlias fun helper() = Unit
            """.trimIndent(),
            extra = extra,
        )
        failed.assert()
            .contains("@Access property cell is @Sensitive: $SENSITIVE_FIX")
            .contains("@Access property pin is write-only: $WRITE_ONLY_FIX")
            .contains("is annotated @Retry, which only a subscription processor")
    }

    private val aliasedRootsSource = SourceFile.kotlin(
        "AliasedRoots.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AfterCommand
        import me.ahoo.wow.api.annotation.AggregateId
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.BoundedContext
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.ErrorCode
        import me.ahoo.wow.api.annotation.MountedCommand
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnCommitted
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.OnRejected
        import me.ahoo.wow.api.annotation.OnSchedule
        import me.ahoo.wow.api.annotation.OnSourcing
        import me.ahoo.wow.api.annotation.Projection
        import me.ahoo.wow.api.annotation.Revision
        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.Saga
        import me.ahoo.wow.api.annotation.ServiceRoute
        import me.ahoo.wow.api.annotation.Upgrade
        import me.ahoo.wow.api.client.CommandRequest
        import me.ahoo.wow.api.schedule.ScheduleTick
        import me.ahoo.wow.api.subscribe.CommandReceipt
        import me.ahoo.wow.api.subscribe.StateEvent
        import tools.jackson.databind.node.ObjectNode

        typealias ContextAlias = BoundedContext
        typealias ContextAlias2 = ContextAlias
        typealias RootAlias = AggregateRoot
        typealias RootAlias2 = RootAlias
        typealias MountedAlias = MountedCommand
        typealias RouteAlias = ServiceRoute
        typealias ErrorAlias = ErrorCode
        typealias UpgradeAlias = Upgrade
        typealias ProjectionAlias = Projection
        typealias SagaAlias = Saga
        typealias OnEventAlias = OnEvent
        typealias OnCommandAlias = OnCommand
        typealias OnSourcingAlias = OnSourcing
        typealias AfterCommandAlias = AfterCommand
        typealias OnRejectedAlias = OnRejected
        typealias OnCommittedAlias = OnCommitted
        typealias OnScheduleAlias = OnSchedule
        typealias AggregateIdAlias = AggregateId

        @ContextAlias2(name = "shop")
        object ShopContext

        @CreateAggregate
        data class Open(@AggregateIdAlias val orderId: String)

        @MountedAlias(aggregate = "order", transformsTo = [Open::class])
        data class ExternalOpen(val orderId: String)

        @Revision(2)
        data class Opened(val orderId: String)

        @RootAlias2
        class Order(private val state: OrderState) {
            companion object {
                /** Already open. */
                @ErrorAlias
                const val ALREADY_OPEN = "already-open"
            }

            @OnCommandAlias
            fun handleOpen(command: Open): Opened = Opened(command.orderId)

            @AfterCommandAlias
            fun afterOpen(command: Open) = Unit
        }

        class OrderState(val id: String) {
            var orderId: String = ""

            @OnSourcingAlias
            fun applyOpened(event: Opened) { orderId = event.orderId }
        }

        @UpgradeAlias(event = Opened::class, from = 1)
        fun upgradeOpened(node: ObjectNode): ObjectNode = node

        @ProjectionAlias
        class OrderView {
            @OnEventAlias
            fun onOpened(event: StateEvent<OrderState>) = Unit
        }

        @SagaAlias
        class OrderSaga {
            @OnRejectedAlias
            fun onOpenRejected(receipt: CommandReceipt.Rejected<Open>): List<CommandRequest<Open>> = emptyList()

            @OnCommittedAlias
            fun onOpenCommitted(receipt: CommandReceipt.Committed<Open>): List<CommandRequest<Open>> = emptyList()

            @OnScheduleAlias(name = "nightly", cron = "@daily")
            fun nightly(tick: ScheduleTick): List<CommandRequest<Open>> = emptyList()
        }

        data class HealthAnswer(val status: String)

        class OrderRoutes {
            @RouteAlias(method = RouteMethod.GET, path = "health-check")
            suspend fun ping(): HealthAnswer = HealthAnswer("ok")
        }
        """.trimIndent(),
    )

    @Test
    fun `KSP discovers root declarations annotated through single-hop and chained typealiases`() {
        val (compilation, result) = compileModel("generate", aliasedRootsSource)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val context = manifestOf(compilation).contexts.single()
        context.name.assert().isEqualTo("shop")
        val aggregate = context.aggregates.single()
        aggregate.name.assert().isEqualTo("order")
        aggregate.commands.filterNot { it.name.startsWith("wow.") }.map { it.name }.assert()
            .containsExactlyInAnyOrder("Open", "ExternalOpen")
        aggregate.commands.single { it.name == "Open" }.idProperty.assert().isEqualTo("orderId")
        context.errors.map { it.code }.assert().containsExactly("shop.order.already-open")
        context.subscriptions.map { it.name }.assert().containsExactlyInAnyOrder(
            "OrderView.onOpened",
            "OrderSaga.onOpenRejected",
            "OrderSaga.onOpenCommitted",
            "OrderSaga.nightly",
        )
        context.routes.map { it.name }.assert().containsExactly("ping")
        compilation.workingDir.walkTopDown().single { it.name == "OrderModel.kt" }.readText()
            .assert().contains("upgrade<sample.Opened>(1)")
            .contains("after(include = kotlin.collections.setOf(sample.Open::class.java)")
    }
}

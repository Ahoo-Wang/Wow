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

import com.google.devtools.ksp.processing.CodeGenerator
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
import me.ahoo.wow.manifest.Manifest
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.io.OutputStream

/**
 * Incremental KSP `Dependencies` and multi-round deferral of [ModelSymbolProcessor] (#8327):
 * - `<Root>Model` and `<Processor>Subscriptions` are aggregating outputs naming every cross-file origin they read.
 * - `@Upgrade` functions are deferred until valid, aggregates wait for deferred upgrades and mounted commands,
 *   processors wait for deferred aggregates, and unclaimed upgrades/mounted commands are reported only after all
 *   rounds end.
 */
@OptIn(ExperimentalCompilerApi::class)
class ModelIncrementalAndMultiRoundTest {
    private val context = SourceFile.kotlin(
        "ShopContext.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.BoundedContext

        @BoundedContext(name = "shop")
        object ShopContext
        """.trimIndent(),
    )

    private data class RecordedDeps(val aggregating: Boolean, val files: List<String>)

    private class RecordingCodeGenerator(private val delegate: CodeGenerator) : CodeGenerator by delegate {
        val created = linkedMapOf<String, RecordedDeps>()

        override fun createNewFile(
            dependencies: Dependencies,
            packageName: String,
            fileName: String,
            extensionName: String,
        ): OutputStream {
            created[fileName] = RecordedDeps(
                aggregating = dependencies.aggregating,
                files = dependencies.originatingFiles.map { it.fileName },
            )
            return delegate.createNewFile(dependencies, packageName, fileName, extensionName)
        }
    }

    /** Generates one Kotlin file during KSP round 1 to exercise multi-round processing. */
    private class RoundOneGenerator(
        private val fileName: String,
        private val packageName: String,
        private val content: String,
    ) : SymbolProcessorProvider {
        override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor = object : SymbolProcessor {
            private var emitted = false

            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (!emitted) {
                    emitted = true
                    environment.codeGenerator.createNewFile(
                        Dependencies(aggregating = false),
                        packageName,
                        fileName,
                    ).bufferedWriter().use { it.write(content.trimIndent()) }
                }
                return emptyList()
            }
        }
    }

    private fun compileWithGenerator(
        generator: SymbolProcessorProvider,
        vararg sources: SourceFile,
    ): Pair<KotlinCompilation, com.tschuchort.compiletesting.JvmCompilationResult> {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = sources.toList()
            configureKsp {
                symbolProcessorProviders += listOf(generator, ModelSymbolProcessorProvider())
                processorOptions[ModelSymbolProcessorProvider.OPTION] = "generate"
            }
            jvmTarget = "21"
        }
        return compilation to compilation.compile()
    }

    private val crossFileSources: List<SourceFile> = listOf(
        context,
        SourceFile.kotlin(
            "OrderBase.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenOrder(val sku: String)
            @me.ahoo.wow.api.annotation.Revision(2)
            data class OrderOpened(val sku: String, val currency: String)

            abstract class OrderBase {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.sku, "USD")
            }
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot

            @AggregateRoot
            class Order(private val state: OrderState) : OrderBase()
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "OrderStateBase.kt",
            """
            package sample

            abstract class OrderStateBase {
                var sku: String = ""
                    protected set
            }
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "OrderState.kt",
            """
            package sample

            class OrderState(val id: String) : OrderStateBase() {
                fun onSourcing(event: OrderOpened) { sku = event.sku }
            }
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "OrderUpgrade.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @Upgrade(event = OrderOpened::class, from = 1)
            fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "USD")
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "OrderMounted.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.MountedCommand

            @MountedCommand(aggregate = "order", transformsTo = [OpenOrder::class])
            data class ImportOrder(val sku: String)
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "NotifierBase.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent

            abstract class NotifierBase {
                @OnEvent
                fun onOpened(event: OrderOpened) = Unit
            }
            """.trimIndent(),
        ),
        SourceFile.kotlin(
            "OrderNotifier.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.Saga

            @Saga
            class OrderNotifier : NotifierBase()
            """.trimIndent(),
        ),
        SourceFile.kotlin("Unrelated.kt", "package sample\n\nclass Unrelated\n"),
    )

    @Test
    fun `aggregate model and subscription outputs declare aggregating dependencies with all cross-file origins`() {
        val recorded = linkedMapOf<String, RecordedDeps>()
        val recordingProvider = SymbolProcessorProvider { env ->
            val recorder = RecordingCodeGenerator(env.codeGenerator)
            val delegate = ModelSymbolProcessor(
                mode = ModelSymbolProcessor.Mode.GENERATE,
                codeGenerator = recorder,
                logger = env.logger,
                manifest = ModelSymbolProcessor.ManifestOptions(null, null, KotlinVersion.CURRENT),
            )
            object : SymbolProcessor by delegate {
                override fun finish() {
                    delegate.finish()
                    recorded += recorder.created
                }
            }
        }
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = crossFileSources
            configureKsp { symbolProcessorProviders += recordingProvider }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)

        val modelDeps = recorded.getValue("OrderModel")
        modelDeps.aggregating.assert().isTrue()
        modelDeps.files.assert().containsExactlyInAnyOrder(
            "Order.kt",
            "OrderBase.kt",
            "OrderState.kt",
            "OrderStateBase.kt",
            "OrderUpgrade.kt",
            "OrderMounted.kt",
            "ShopContext.kt",
        )

        val subscriptionDeps = recorded.getValue("OrderNotifierSubscriptions")
        subscriptionDeps.aggregating.assert().isTrue()
        subscriptionDeps.files.assert().containsExactlyInAnyOrder(
            "OrderNotifier.kt",
            "NotifierBase.kt",
            "Order.kt",
            "OrderBase.kt",
            "OrderState.kt",
            "OrderStateBase.kt",
            "ShopContext.kt",
        )
    }

    @Test
    fun `an @Upgrade referencing an event generated in round 1 is deferred and chained into the model in round 2`() {
        val generator = RoundOneGenerator(
            fileName = "GeneratedEvent",
            packageName = "sample",
            content = """
            package sample

            import me.ahoo.wow.api.annotation.Revision

            @Revision(2)
            data class Entered(val amount: Long, val currency: String)
            """,
        )
        val ledger = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class Enter(val amount: Long)

            @AggregateRoot
            class Ledger(val id: String) {
                fun onCommand(command: Enter): Entered = Entered(command.amount, "USD")
                fun onSourcing(event: Entered) = Unit
            }

            @Upgrade(event = Entered::class, from = 1)
            fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "USD")
            """.trimIndent(),
        )
        val (compilation, result) = compileWithGenerator(generator, context, ledger)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "LedgerModel.kt" }.readText()
        model.assert().contains("upgrade<sample.Entered>(1)")
    }

    @Test
    fun `a valid aggregate root waits for a deferred @MountedCommand so round 2 claims and mounts it`() {
        val generator = RoundOneGenerator(
            fileName = "GeneratedTarget",
            packageName = "sample",
            content = """
            package sample

            data class ExternalTarget(val id: String)
            """,
        )
        val customer = SourceFile.kotlin(
            "Customer.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.MountedCommand

            @CreateAggregate
            data class Register(val name: String)
            data class Registered(val name: String)

            @MountedCommand(aggregate = "customer", transformsTo = [ExternalTarget::class])
            data class ImportCustomer(val name: String)

            @AggregateRoot
            class Customer(val id: String) {
                fun onCommand(command: Register): Registered = Registered(command.name)
                fun onSourcing(event: Registered) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileWithGenerator(generator, context, customer)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "CustomerModel.kt" }.readText()
        model.assert().contains("mount<sample.ImportCustomer>()")
    }

    @Test
    fun `a @MountedCommand valid in round 1 is claimed by an @AggregateRoot generated in round 1`() {
        val generator = RoundOneGenerator(
            fileName = "GeneratedCustomer",
            packageName = "sample",
            content = """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot

            @AggregateRoot
            class Customer(val id: String) {
                fun onCommand(command: Register): Registered = Registered(command.name)
                fun onSourcing(event: Registered) = Unit
            }
            """,
        )
        val commands = SourceFile.kotlin(
            "Commands.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.MountedCommand

            @CreateAggregate
            data class Register(val name: String)
            data class Registered(val name: String)

            @MountedCommand(aggregate = "customer", transformsTo = [Register::class])
            data class ImportCustomer(val name: String)
            """.trimIndent(),
        )
        val (compilation, result) = compileWithGenerator(generator, context, commands)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "CustomerModel.kt" }.readText()
        model.assert().contains("mount<sample.ImportCustomer>()")
    }

    @Test
    fun `a valid processor waits for a deferred aggregate root so typed event handlers bind its events in round 2`() {
        val generator = RoundOneGenerator(
            fileName = "GeneratedCartEvent",
            packageName = "sample",
            content = """
            package sample

            data class CartOpened(val id: String) : CartEvent
            """,
        )
        val sources = SourceFile.kotlin(
            "CartAndTracker.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Saga

            interface CartEvent

            @CreateAggregate
            data class OpenCart(val sku: String)

            @AggregateRoot
            class Cart(val id: String) {
                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.sku)
                fun onSourcing(event: CartOpened) = Unit
            }

            @Saga
            class CartTracker {
                @OnEvent
                fun onEvent(event: CartEvent) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileWithGenerator(generator, context, sources)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val subscriptions = compilation.workingDir.walkTopDown()
            .single { it.name == "CartTrackerSubscriptions.kt" }.readText()
        subscriptions.assert().contains("sample.Cart::class.java")
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.name == "shop.json" }.readText()
        fragment.assert().contains("CartOpened")
    }

    @Test
    fun `an @Upgrade whose event never resolves fails naming only the upgrade and writes no fragment`() {
        val broken = SourceFile.kotlin(
            "BrokenUpgrade.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            @CreateAggregate
            data class Open(val id: String)
            data class Opened(val id: String)

            @AggregateRoot
            class Cart(val id: String) {
                fun onCommand(command: Open): Opened = Opened(command.id)
                fun onSourcing(event: Opened) = Unit
            }

            @Upgrade(event = MissingEvent::class, from = 1)
            fun migrate(node: ObjectNode): ObjectNode = node
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", context, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("sample.migrate never validated")
            .doesNotContain("sample.Cart never validated")
        compilation.workingDir.walkTopDown()
            .none { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
            .assert().isTrue()
    }
}

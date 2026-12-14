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
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/** Type alias resolution across `onSourcing`, `@Access`, `EventYield` (#9355), and subscription state types (#9395). */
@OptIn(ExperimentalCompilerApi::class)
class TypeAliasResolutionTest {
    @Test
    fun `immutable onSourcing returning a typealias of state should emit evolveTo and preserve new state`() {
        val source = SourceFile.kotlin(
            "ImmutableAlias.kt",
            """
            @file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

            package sample

            import kotlinx.coroutines.runBlocking
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.decide.Command
            import me.ahoo.wow.kernel.CommandOutcome
            import me.ahoo.wow.kernel.Kernel
            import me.ahoo.wow.kernel.memory.InMemoryEventLog

            typealias CartSnapshot = CartState
            typealias ChainedCartSnapshot = CartSnapshot

            @CreateAggregate
            data class CreateCart(val owner: String)
            data class RenameCart(val owner: String)
            data class CartCreated(val owner: String)
            data class CartRenamed(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
                fun onCommand(command: RenameCart): CartRenamed = CartRenamed(command.owner)
            }

            data class CartState(val owner: String = "") {
                fun onSourcing(event: CartCreated): CartSnapshot = copy(owner = event.owner)
                fun onSourcing(event: CartRenamed): ChainedCartSnapshot = copy(owner = event.owner)
            }

            fun runScenario(): String = runBlocking {
                val model = cartModel()
                val kernel = Kernel(InMemoryEventLog())
                val ref = model.type.ref("t", "cart-1")
                val created = kernel.execute(model, Command("c1", "r1", ref, CreateCart("alice")))
                val renamed = kernel.execute(model, Command("c2", "r2", ref, RenameCart("bob")))
                "${'$'}{((created as CommandOutcome.Committed).state as CartState).owner}->" +
                    ((renamed as CommandOutcome.Committed).state as CartState).owner
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val modelSource = compilation.workingDir.walkTopDown().single { it.name == "CartModel.kt" }.readText()
        modelSource.assert()
            .contains("evolveTo<sample.CartCreated>")
            .contains("evolveTo<sample.CartRenamed>")
        val evolution = result.classLoader.loadClass("sample.ImmutableAliasKt").getMethod("runScenario")
            .invoke(null) as String
        evolution.assert().isEqualTo("alice->bob")
    }

    @Test
    fun `onSourcing returning a nullable state or nullable state typealias should be a compile error`() {
        val source = SourceFile.kotlin(
            "NullableStateReturn.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            typealias CartSnapshot = CartState
            typealias MaybeCartState = CartState?

            @CreateAggregate
            data class CreateCart(val owner: String)
            data class RenameCart(val owner: String)
            data class ClearCart(val reason: String)
            data class CartCreated(val owner: String)
            data class CartRenamed(val owner: String)
            data class CartCleared(val reason: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
                fun onCommand(command: RenameCart): CartRenamed = CartRenamed(command.owner)
                fun onCommand(command: ClearCart): CartCleared = CartCleared(command.reason)
            }

            data class CartState(val owner: String = "") {
                fun onSourcing(event: CartCreated): CartState? = copy(owner = event.owner)
                fun onSourcing(event: CartRenamed): CartSnapshot? = copy(owner = event.owner)
                fun onSourcing(event: CartCleared): MaybeCartState = copy(owner = "")
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "a sourcing function returning the new state cannot return null; return a non-null CartState",
        )
    }

    @Test
    fun `parameterized typealiases on @Access properties should expand their type arguments`() {
        val source = SourceFile.kotlin(
            "GenericAccess.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            typealias Tags<T> = List<T>
            typealias ChainedTags<U> = Tags<U>
            typealias OptionalLabel = String?
            typealias FixedStrings<T> = List<String>

            @CreateAggregate
            data class CreateDoc(val owner: String)
            data class DocCreated(val owner: String)

            @AggregateRoot
            class Doc(private val state: DocState) {
                fun onCommand(command: CreateDoc): DocCreated = DocCreated(command.owner)
            }

            class DocState {
                @Access
                val tags: Tags<String> = emptyList()

                @Access
                val chained: ChainedTags<String> = emptyList()

                @Access
                val fallbackOwner: OptionalLabel = null

                @Access
                val labels: FixedStrings<Int> = emptyList()

                fun onSourcing(event: DocCreated) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val accessSource = compilation.workingDir.walkTopDown().single { it.name == "DocStateAccess.kt" }.readText()
        accessSource.assert()
            .contains("val TAGS: me.ahoo.wow.api.access.AccessAttribute.Multiple<sample.DocState, kotlin.String>")
            .contains("val CHAINED: me.ahoo.wow.api.access.AccessAttribute.Multiple<sample.DocState, kotlin.String>")
            .contains(
                "val FALLBACK_OWNER: me.ahoo.wow.api.access.AccessAttribute.Single<sample.DocState, kotlin.String>",
            )
            .contains("val LABELS: me.ahoo.wow.api.access.AccessAttribute.Multiple<sample.DocState, kotlin.String>")
    }

    @Test
    fun `nullable or star-projected parameterized @Access aliases should be refused`() {
        val source = SourceFile.kotlin(
            "InvalidGenericAccess.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            typealias Tags<T> = List<T>
            typealias NullableElementTags<T> = List<T?>

            @CreateAggregate
            data class CreateDoc(val owner: String)
            data class DocCreated(val owner: String)

            @AggregateRoot
            class Doc(private val state: DocState) {
                fun onCommand(command: CreateDoc): DocCreated = DocCreated(command.owner)
            }

            class DocState {
                @Access
                val nullableCollection: Tags<String>? = null

                @Access
                val nullableElements: NullableElementTags<String> = emptyList()

                @Access
                val starNullableElements: NullableElementTags<*> = emptyList<String?>()

                fun onSourcing(event: DocCreated) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("@Access property nullableCollection returns Tags<String>?")
            .contains("@Access property nullableElements returns NullableElementTags<String>")
            .contains("@Access property starNullableElements returns NullableElementTags<*>")
    }

    @Test
    fun `nested typealias parameters in EventYield should preserve produces in model and Manifest`() {
        val source = SourceFile.kotlin(
            "NestedTypeAlias.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import reactor.core.publisher.Mono

            typealias AsyncEvents<T> = Mono<List<T>>
            typealias InnerList<U> = List<U>
            typealias ChainedAsync<T> = Mono<InnerList<T>>
            typealias StarWrapper<T> = Mono<List<*>>

            @CreateAggregate
            data class CreateCart(val owner: String)
            data class UpdateCart(val owner: String)
            data class UntypedCart(val owner: String)
            data class CartCreated(val owner: String)
            data class CartUpdated(val owner: String)

            @AggregateRoot
            class Cart {
                fun onCommand(command: CreateCart): AsyncEvents<CartCreated> =
                    Mono.just(listOf(CartCreated(command.owner)))

                fun onCommand(command: UpdateCart): ChainedAsync<CartUpdated> =
                    Mono.just(listOf(CartUpdated(command.owner)))

                @Suppress("UnlistedEvents")
                fun onCommand(command: UntypedCart): StarWrapper<CartCreated> =
                    Mono.just(emptyList<Any>())

                fun onSourcing(event: CartCreated) = Unit
                fun onSourcing(event: CartUpdated) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "CartModel.kt" }.readText()
        model.assert()
            .contains("produces = kotlin.collections.setOf(sample.CartCreated::class.java)")
            .contains("produces = kotlin.collections.setOf(sample.CartUpdated::class.java)")
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
        val commands = ManifestTree.read(
            jacksonObjectMapper().readValue(fragment, Map::class.java),
            ManifestTree.REFUSE,
        ).contexts.single().aggregates.single().domainCommands.associate { it.name to it.produces }
        commands.assert().isEqualTo(
            mapOf(
                "CreateCart" to listOf("CartCreated"),
                "UntypedCart" to null,
                "UpdateCart" to listOf("CartUpdated"),
            ),
        )
    }

    @Suppress("LongMethod") // Real and aliased subscription sources, whole.
    @Test
    fun `subscription handlers whose state is a typealias should match the real state in the Manifest`() {
        val options = mapOf(
            ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
            ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
        )
        val shop = SourceFile.kotlin(
            "Shop.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @BoundedContext(name = "shop", description = "The shop")
            object ShopContext

            @CreateAggregate
            data class CreateCart(val owner: String)
            data class CartCreated(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
            }

            class CartState {
                fun onSourcing(event: CartCreated) = Unit
            }

            typealias CartRef = CartState
            typealias ChainedCartRef = CartRef
            typealias NullableCartRef = CartState?

            @Projection
            class RealProjection {
                @OnEvent
                fun stream(event: StateEvent<CartState>) = Unit

                @OnEvent
                fun nullableStream(event: StateEvent<CartState?>) = Unit

                @OnEvent
                fun typed(typed: StateTypedEvent<CartState, CartCreated>) = Unit
            }

            @Projection
            class AliasProjection {
                @OnEvent
                fun stream(event: StateEvent<CartRef>) = Unit

                @OnEvent
                fun chainedStream(event: StateEvent<ChainedCartRef>) = Unit

                @OnEvent
                fun nullableStream(event: StateEvent<NullableCartRef>) = Unit

                @OnEvent
                fun siteNullableStream(event: StateEvent<CartRef?>) = Unit

                @OnEvent
                fun typed(typed: StateTypedEvent<CartRef, CartCreated>) = Unit

                @OnEvent
                fun chainedTyped(typed: StateTypedEvent<ChainedCartRef, CartCreated>) = Unit

                @OnEvent
                fun starTyped(typed: StateTypedEvent<*, CartCreated>) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, shop)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val file = compilation.workingDir.walkTopDown().single { it.isFile && it.name == "shop-domain.json" }
        val sources = ManifestFragmentFixtures.read(file).contexts.single().subscriptions
            .associate { it.name to it.source }

        val realStream = sources.getValue("RealProjection.stream")
        realStream.context.assert().isEqualTo("shop")
        realStream.aggregates.assert().containsExactly("cart")
        realStream.nullableState.assert().isFalse()
        sources.getValue("AliasProjection.stream").assert().isEqualTo(realStream)
        sources.getValue("AliasProjection.chainedStream").assert().isEqualTo(realStream)

        val realNullable = sources.getValue("RealProjection.nullableStream")
        realNullable.nullableState.assert().isTrue()
        sources.getValue("AliasProjection.nullableStream").assert().isEqualTo(realNullable)
        sources.getValue("AliasProjection.siteNullableStream").assert().isEqualTo(realNullable)

        val realTyped = sources.getValue("RealProjection.typed")
        realTyped.context.assert().isEqualTo("shop")
        realTyped.aggregates.assert().containsExactly("cart")
        realTyped.events.assert().containsExactly("CartCreated")
        sources.getValue("AliasProjection.typed").assert().isEqualTo(realTyped)
        sources.getValue("AliasProjection.chainedTyped").assert().isEqualTo(realTyped)
        sources.getValue("AliasProjection.starTyped").assert().isEqualTo(realTyped)
    }

    @Suppress("LongMethod") // Refused state typealias fixtures, whole.
    @Test
    fun `subscription handlers whose state typealias is wrong or generic should be refused`() {
        val options = mapOf(
            ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
            ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
        )
        val broken = SourceFile.kotlin(
            "BrokenAliasSubscriptions.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent
            import me.ahoo.wow.api.subscribe.StateTypedEvent

            @BoundedContext(name = "shop")
            object ShopContext

            @CreateAggregate
            data class CreateCart(val owner: String)
            data class CartCreated(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
            }

            class CartState {
                fun onSourcing(event: CartCreated) = Unit
            }

            class OtherState
            typealias OtherRef = OtherState
            typealias GenericState = Map<String, Any?>

            @Projection
            class BrokenProjection {
                @OnEvent
                fun wrongState(typed: StateTypedEvent<OtherRef, CartCreated>) = Unit

                @OnEvent
                fun genericStream(event: StateEvent<GenericState>) = Unit

                @OnEvent
                fun genericTyped(typed: StateTypedEvent<GenericState, CartCreated>) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "handler BrokenProjection.wrongState takes sample.CartCreated, which is no event of an aggregate of " +
                    "this module whose state is sample.OtherState",
            )
            .contains(
                "handler BrokenProjection.genericStream takes a StateEvent of " +
                    "kotlin.collections.Map<kotlin.String, kotlin.Any?>: an aggregate's state takes no type arguments",
            )
            .contains(
                "handler BrokenProjection.genericTyped takes a StateTypedEvent of " +
                    "kotlin.collections.Map<kotlin.String, kotlin.Any?>: an aggregate's state takes no type arguments",
            )
    }
}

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
import org.junit.jupiter.api.Test

/**
 * Custom `Collection`/`Iterable` types with concrete `Iterator` subtypes (#9357) and Java raw generic state
 * properties (#9358).
 */
@OptIn(ExperimentalCompilerApi::class)
class CustomIterableAndRawJavaQueryTest {
    @Suppress("LongMethod")
    @Test
    fun `custom Collection with concrete or multi-param Iterator subtype should generate element query properties`() {
        val source = SourceFile.kotlin(
            "CustomCollection.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            data class Line(val sku: String)
            class LineIterator(private val delegate: Iterator<Line>) : Iterator<Line> by delegate {
                fun next(skip: Int): String = skip.toString()
            }
            class LineList(private val backing: List<Line> = emptyList()) : List<Line> by backing {
                fun iterator(from: Int): Iterator<String> = emptyList<String>().iterator()
                override fun iterator(): LineIterator = LineIterator(backing.iterator())
            }

            class TaggedIterator<K, V>(private val delegate: Iterator<V>) : Iterator<V> by delegate
            class TaggedList<V>(private val backing: List<V> = emptyList()) : List<V> by backing {
                override fun iterator(): TaggedIterator<String, V> = TaggedIterator(backing.iterator())
            }

            class EmptyCollection(private val backing: List<Line> = emptyList()) : List<Line> by backing {
                override fun iterator(): Nothing = error("empty")
            }

            @CreateAggregate
            data class CreateCart(val sku: String)
            data class CartCreated(val sku: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.sku)
            }

            class CartState {
                var lines: LineList = LineList()
                    private set
                var tagged: TaggedList<Line> = TaggedList()
                    private set
                var empty: EmptyCollection = EmptyCollection()
                    private set

                fun onSourcing(event: CartCreated) {
                    lines = LineList(listOf(Line(event.sku)))
                }
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.properties("sample.CartStateProperties").assert().isEqualTo(
            linkedMapOf(
                "STATE__LINES" to "state.lines",
                "STATE__LINES__SKU" to "state.lines.sku",
                "STATE__TAGGED" to "state.tagged",
                "STATE__TAGGED__SKU" to "state.tagged.sku",
                "STATE__EMPTY" to "state.empty",
            ),
        )
    }

    @Test
    fun `custom Iterable command return with concrete Iterator subtype should yield its event class`() {
        val source = SourceFile.kotlin(
            "CustomIterable.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class CreateCart(val sku: String)
            data class ResetCart(val reason: String)
            data class CartCreated(val sku: String)

            class EventIter(private val delegate: Iterator<CartCreated>) : Iterator<CartCreated> by delegate
            class EventBag(private val list: List<CartCreated>) : Iterable<CartCreated> {
                override fun iterator(): EventIter = EventIter(list.iterator())
            }

            class NothingBag : Iterable<CartCreated> {
                override fun iterator(): Nothing = error("none")
            }

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): EventBag = EventBag(listOf(CartCreated(command.sku)))

                @Suppress("UnlistedEvents")
                fun onCommand(command: ResetCart): NothingBag = NothingBag()
            }

            class CartState {
                fun onSourcing(event: CartCreated) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "CartModel.kt" }.readText()
        model.assert().contains("produces = kotlin.collections.setOf(sample.CartCreated::class.java)")
    }

    @Suppress("LongMethod")
    @Test
    fun `Java state with raw generic getters should emit star-projected QueryField types that compile`() {
        val root = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class Create(val owner: String)
            data class Created(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: Create): Created = Created(command.owner)
            }
            """.trimIndent(),
        )
        val javaBox = SourceFile.java(
            "RawBox.java",
            """
            package sample;

            public class RawBox<A, B> {
                public A first;
                public B second;
            }
            """.trimIndent(),
        )
        val javaState = SourceFile.java(
            "CartState.java",
            """
            package sample;

            import java.util.Collections;
            import java.util.List;
            import java.util.Map;

            public class CartState {
                @SuppressWarnings("rawtypes")
                public List getRawItems() { return Collections.emptyList(); }

                @SuppressWarnings("rawtypes")
                public Map getRawMap() { return Collections.emptyMap(); }

                @SuppressWarnings("rawtypes")
                public Iterable getRawIterable() { return Collections.emptyList(); }

                @SuppressWarnings("rawtypes")
                public List<Map> getNestedRawMaps() { return Collections.emptyList(); }

                @SuppressWarnings("rawtypes")
                public RawBox getRawBox() { return null; }

                public void onSourcing(Created event) { }
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, root, javaBox, javaState)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val generated = compilation.workingDir.walkTopDown().single { it.name == "CartStateProperties.kt" }.readText()
        generated.assert()
            .contains("STATE__RAW_ITEMS: me.ahoo.wow.api.query.QueryField<kotlin.collections.MutableList<*>?>")
            .contains("STATE__RAW_MAP: me.ahoo.wow.api.query.QueryField<kotlin.collections.MutableMap<*, *>?>")
            .contains("STATE__RAW_ITERABLE: me.ahoo.wow.api.query.QueryField<kotlin.collections.MutableIterable<*>?>")
            .contains(
                "STATE__NESTED_RAW_MAPS: me.ahoo.wow.api.query.QueryField<kotlin.collections.MutableList<kotlin.collections.MutableMap<*, *>?>?>",
            )
            .contains("STATE__RAW_BOX: me.ahoo.wow.api.query.QueryField<sample.RawBox<*, *>?>")
    }

    @Test
    fun `Java decide function returning raw List should not crash KSP`() {
        val events = SourceFile.kotlin(
            "Events.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class Create(val owner: String)
            data class Created(val owner: String)
            """.trimIndent(),
        )
        val javaRoot = SourceFile.java(
            "RawCart.java",
            """
            package sample;

            import java.util.Collections;
            import java.util.List;
            import me.ahoo.wow.api.annotation.AggregateRoot;
            import me.ahoo.wow.api.annotation.OnCommand;

            @AggregateRoot
            public class RawCart {
                @SuppressWarnings("rawtypes")
                @OnCommand(produces = { Created.class })
                public List onCommand(Create command) {
                    return Collections.singletonList(new Created(command.getOwner()));
                }

                public void onSourcing(Created event) { }
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, events, javaRoot)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }

    private fun JvmCompilationResult.properties(name: String): Map<String, String> {
        val type = classLoader.loadClass(name)
        val instance = type.getField("INSTANCE").get(null)
        val queryField = classLoader.loadClass("me.ahoo.wow.api.query.QueryField")
        val path = queryField.getMethod("getPath")
        return type.declaredFields.filter { it.type == queryField }
            .associateTo(linkedMapOf()) { field ->
                field.isAccessible = true
                field.name to path.invoke(field.get(instance)) as String
            }
    }
}

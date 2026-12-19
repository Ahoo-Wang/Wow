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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * A sourcing function's return is never dropped in silence (#9843): one returning the state returns the new state;
 * one returning a subclass of the state, or a supertype of it other than `Any`, is refused; any other return is an
 * in-place change's. On `main` a subclass or a supertype was bound as an in-place change, its value dropped, so every
 * such event was committed and the state never changed. `Any` and `Any?` stay an in-place change's: they are the type
 * of a mutating expression body such as `attributes.put(key, value)`, whose value `main` drops rightly.
 */
@OptIn(ExperimentalCompilerApi::class)
class SourcingReturnsTest {
    /** A case: [onRenamed], the state's sourcing function of `CartRenamed`, and how the build binds or refuses it. */
    class Row(val name: String, val onRenamed: String, val evolves: String?, val problem: String? = null) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a sourcing function's return is the new state, an in-place change's, or refused`(row: Row) {
        val source = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            interface CartView
            @CreateAggregate data class CreateCart(val owner: String)
            data class RenameCart(val owner: String)
            data class CartCreated(val owner: String)
            data class CartRenamed(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
                fun onCommand(command: RenameCart): CartRenamed = CartRenamed(command.owner)
            }

            open class CartState(val owner: String = "") : CartView {
                val attributes: MutableMap<String, Any> = mutableMapOf()
                fun onSourcing(event: CartCreated): CartState = CartState(event.owner)
                ${row.onRenamed}
            }

            class RenamedCart(owner: String) : CartState(owner)
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        if (row.problem != null) {
            result.exitCode.assert().withFailMessage { result.messages }
                .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            result.messages.assert().contains(row.problem)
            return
        }
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "CartModel.kt" }.readText()
        model.assert().contains("${row.evolves}<sample.CartRenamed>")
    }

    @Test
    fun `a return of the state's type parameter, inherited, is the new state`() {
        val source = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate data class CreateCart(val owner: String)
            data class RenameCart(val owner: String)
            data class CartCreated(val owner: String)
            data class CartRenamed(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
                fun onCommand(command: RenameCart): CartRenamed = CartRenamed(command.owner)
            }

            abstract class Renaming<S : Renaming<S>> {
                abstract fun renamed(owner: String): S
                fun onSourcing(event: CartRenamed): S = renamed(event.owner)
            }

            class CartState(val owner: String = "") : Renaming<CartState>() {
                override fun renamed(owner: String): CartState = CartState(owner)
                fun onSourcing(event: CartCreated): CartState = CartState(event.owner)
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val model = compilation.workingDir.walkTopDown().single { it.name == "CartModel.kt" }.readText()
        model.assert().contains("evolveTo<sample.CartRenamed>")
    }

    @Test
    fun `an unresolved return is left to the compiler's own error`() {
        val source = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate data class CreateCart(val owner: String)
            data class CartCreated(val owner: String)
            data class CartRenamed(val owner: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: CreateCart): CartCreated = CartCreated(command.owner)
            }

            class CartState(val owner: String = "") {
                fun onSourcing(event: CartCreated): CartState = CartState(event.owner)
                fun onSourcing(event: CartRenamed): MissingState = TODO()
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("MissingState").doesNotContain("sourcing function onSourcing returns")
    }

    companion object {
        private fun supertype(
            returned: String
        ) = "sourcing function onSourcing returns $returned, a supertype of the " +
            "state CartState, which the kernel would not keep: a sourcing function returns the new CartState, or " +
            "changes the state in place and returns Unit"

        private fun subclass(returned: String) = "sourcing function onSourcing returns $returned, a subclass of the " +
            "state CartState: the kernel stores a state and reads it back as a CartState, so a sourcing function " +
            "returns the new state as a CartState"

        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#9843 an interface the state implements",
                "fun onSourcing(event: CartRenamed): CartView = CartState(event.owner)",
                null,
                supertype("sample.CartView"),
            ),
            Row(
                "#9843 a subclass of the state",
                "fun onSourcing(event: CartRenamed): RenamedCart = RenamedCart(event.owner)",
                null,
                subclass("sample.RenamedCart"),
            ),
            Row(
                "#9843 a nullable subclass of the state",
                "fun onSourcing(event: CartRenamed): RenamedCart? = RenamedCart(event.owner)",
                null,
                subclass("sample.RenamedCart?"),
            ),
            Row(
                "Any, as a mutating expression body gives, is an in-place change's, as before",
                "fun onSourcing(event: CartRenamed): Any = attributes.put(\"owner\", event.owner) ?: Unit",
                "evolve",
            ),
            Row(
                "Any? of a mutating expression body is an in-place change's, as before",
                "fun onSourcing(event: CartRenamed) = attributes.put(\"owner\", event.owner)",
                "evolve",
            ),
            Row(
                "the state itself is the new state, as before",
                "fun onSourcing(event: CartRenamed) = CartState(event.owner)",
                "evolveTo"
            ),
            Row(
                "a nullable state is refused, as before",
                "fun onSourcing(event: CartRenamed): CartState? = CartState(event.owner)",
                null,
                "sourcing function onSourcing returns sample.CartState?: a sourcing function returning the new state " +
                    "cannot return null",
            ),
            Row(
                "an unrelated return is an in-place change's, as before",
                "fun onSourcing(event: CartRenamed): Boolean = event.owner.isEmpty()",
                "evolve",
            ),
            Row(
                "Nothing, which every type takes, is an in-place change's, as before",
                "fun onSourcing(event: CartRenamed): Nothing = error(event.owner)",
                "evolve",
            ),
        )
    }
}

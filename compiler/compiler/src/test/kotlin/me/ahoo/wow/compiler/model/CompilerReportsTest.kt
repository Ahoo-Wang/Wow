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

/** What a failing build reports, and that it reports it in one build rather than by an exception (#9849). */
@OptIn(ExperimentalCompilerApi::class)
class CompilerReportsTest {
    private fun cart(more: String = "") = SourceFile.kotlin(
        "Cart.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateId
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.Projection

        @CreateAggregate data class OpenCart(@AggregateId val id: String)
        data class CartOpened(val id: String)

        @AggregateRoot
        class Cart {
            fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
            fun onSourcing(event: CartOpened) = Unit
        }

        """.trimIndent() + "\n" + more.trimIndent(),
    )

    @Test
    fun `#9849 a model error and a handler no model binds are reported in one build`() {
        val source = cart(
            """
            @Projection
            class Totals {
                @OnEvent
                private fun onEvent(event: CartOpened) = Unit
            }

            @OnEvent
            fun stray(event: CartOpened) = Unit
            """,
        )
        val (_, result) = compileModel("generate", modelOptions(), source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("handler Totals.onEvent is private")
            .contains("is annotated @OnEvent, but no model of the module binds it")
    }

    @Test
    fun `a handler of an event type that does not resolve is named and waits, not told it names none, since #10016`() {
        val source = cart(
            """
            @Projection
            class Totals {
                @OnEvent
                fun onEvent(event: me.ahoo.wow.api.subscribe.StateTypedEvent<Cart, MissingEvent>) = Unit
            }
            """,
        )
        val (_, result) = compileModel("generate", modelOptions(), source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("MissingEvent").doesNotContain("of no event type")
    }
}

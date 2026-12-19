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

/** A case of [InnerClassesTest] or [JavaPackageScopeTest]: the module's [sources], and a fragment of the build's error. */
class ReachabilityRow(
    val name: String,
    val sources: List<SourceFile>,
    val problem: String?,
    val library: List<SourceFile> = emptyList(),
) {
    override fun toString(): String = name

    /** Builds [sources], against [library] compiled on its own, and checks the build passes or reports [problem]. */
    @OptIn(ExperimentalCompilerApi::class)
    fun check() {
        val (_, result) = if (library.isEmpty()) {
            compileModel("generate", modelOptions(), *sources.toTypedArray())
        } else {
            val libraries = listOf(compileLibrary(*library.toTypedArray()))
            compileModelAgainst("generate", modelOptions(), libraries, *sources.toTypedArray())
        }
        if (problem == null) {
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            return
        }
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(problem)
    }
}

/** The sources the rows of [InnerClassesTest] and [JavaPackageScopeTest] are written from: a cart of `sample`. */
object ReachabilityFixtures {
    const val IMPORTS = """package sample

import me.ahoo.wow.api.annotation.AggregateId
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.MountedCommand
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.Projection
"""

    fun kotlin(body: String) = SourceFile.kotlin("Cart.kt", IMPORTS + "\n" + body.trimIndent())

    const val COMMAND = "@CreateAggregate data class OpenCart(@AggregateId val id: String)"
    const val EVENT = "data class CartOpened(val id: String)"

    const val ROOT = """
        @AggregateRoot
        class Cart {
            fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
            fun onSourcing(event: CartOpened) = Unit
        }
    """

    /** A root in `sample` built from the state `other.CartState`, written in Java as [state]. */
    fun rootOfJavaState(state: String) = listOf(
        kotlin(
            """
            $COMMAND
            $EVENT

            @AggregateRoot
            class Cart(private val state: other.CartState) {
                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
            }
            """,
        ),
        SourceFile.java("other/CartState.java", "package other;\n\n" + state.trimIndent()),
    )

    fun java(path: String, body: String) = SourceFile.java(path, body.trimIndent())

    /** A root in `sample` deciding `OpenCart` of [commands] into `CartOpened` of [events], each a nested name. */
    fun rootOf(commands: String, events: String) = kotlin(
        """
        @AggregateRoot
        class Cart {
            fun onCommand(command: $commands.OpenCart): $events.CartOpened = $events.CartOpened(command.id)
            fun onSourcing(event: $events.CartOpened) = Unit
        }
        """,
    )

    const val ROOT_OF_MARKS = """
        @AggregateRoot
        class Cart {
            fun onCommand(command: Marks.OpenCart): CartOpened = CartOpened(command.id)
            fun onSourcing(event: CartOpened) = Unit
        }
    """

    const val ROOT_OF_BATCH = """
        @AggregateRoot
        class Cart {
            fun onCommand(command: Orders.Batch.OpenCart): CartOpened = CartOpened(command.id())
            fun onSourcing(event: CartOpened) = Unit
        }
    """

    const val INNER_PAYLOAD = "is an inner class: Jackson builds it from its JSON"
}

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
import me.ahoo.wow.compiler.model.source.ModelProviderSource
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

/** Nested `@AggregateRoot` classes in one package get distinct model files, factories, and name objects (#9360). */
@OptIn(ExperimentalCompilerApi::class)
class NestedAggregateRootTest {
    @Test
    fun `two nested AggregateRoot classes with the same simple name in one package should compile and register both`() {
        val source = SourceFile.kotlin(
            "NestedRoots.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Name

            @CreateAggregate
            data class CreateCartItem(val owner: String)
            data class CartItemCreated(val owner: String)

            @CreateAggregate
            data class CreateOrderItem(val owner: String)
            data class OrderItemCreated(val owner: String)

            class CartScope {
                @AggregateRoot
                @Name("cart_item")
                class Item {
                    fun onCommand(command: CreateCartItem): CartItemCreated = CartItemCreated(command.owner)
                    fun onSourcing(event: CartItemCreated) = Unit
                }
            }

            class OrderScope {
                @AggregateRoot
                @Name("order_item")
                class Item {
                    fun onCommand(command: CreateOrderItem): OrderItemCreated = OrderItemCreated(command.owner)
                    fun onSourcing(event: OrderItemCreated) = Unit
                }
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val generatedFiles = compilation.workingDir.walkTopDown().filter { it.name.endsWith("Model.kt") }
            .map { it.name }.toSet()
        generatedFiles.assert().contains("CartScopeItemModel.kt", "OrderScopeItemModel.kt")
        val services = compilation.workingDir.walkTopDown()
            .first { it.isFile && it.name == ModelProviderSource.MODEL_PROVIDER }
        val loader = URLClassLoader(
            arrayOf(services.parentFile.parentFile.parentFile.toURI().toURL()),
            result.classLoader,
        )
        val models = ModelProvider.load(loader).single().models(Dependencies.NONE).map { it.type.name }.sorted()
        models.assert().isEqualTo(listOf("cart_item", "order_item"))
    }

    @Test
    fun `two aggregates whose joined enclosing names collide should fail with a diagnostic instead of an exception`() {
        val source = SourceFile.kotlin(
            "CollidingRoots.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.Name

            @CreateAggregate
            data class CreateFlat(val owner: String)
            data class FlatCreated(val owner: String)

            @CreateAggregate
            data class CreateNested(val owner: String)
            data class NestedCreated(val owner: String)

            @AggregateRoot
            @Name("flat_item")
            class CartScopeItem {
                fun onCommand(command: CreateFlat): FlatCreated = FlatCreated(command.owner)
                fun onSourcing(event: FlatCreated) = Unit
            }

            class CartScope {
                @AggregateRoot
                @Name("nested_item")
                class Item {
                    fun onCommand(command: CreateNested): NestedCreated = NestedCreated(command.owner)
                    fun onSourcing(event: NestedCreated) = Unit
                }
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("generated model name CartScopeItemModel is shared by")
            .doesNotContain("FileAlreadyExistsException")
    }
}

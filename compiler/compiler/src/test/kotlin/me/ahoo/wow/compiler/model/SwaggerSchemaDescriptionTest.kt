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
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * Swagger's `@Schema` as a second source of what a command, an event and an aggregate say they are (#7261): its
 * `description` right behind the `@Description`, ahead of the KDoc, and its `title` right behind the `@Summary`, each
 * where Wow's own annotation is absent or blank.
 */
@OptIn(ExperimentalCompilerApi::class)
class SwaggerSchemaDescriptionTest {
    private val context = SourceFile.kotlin(
        "ShopContext.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.BoundedContext

        @BoundedContext(name = "shop")
        object ShopContext
        """.trimIndent(),
    )

    /** The commands and events of an api: compiled as sources of the domain, and as a library it depends on. */
    private val api = SourceFile.kotlin(
        "CartApi.kt",
        """
        package sample

        import io.swagger.v3.oas.annotations.media.Schema
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.Description
        import me.ahoo.wow.api.annotation.Summary

        @CreateAggregate
        @Schema(title = "Open a cart", description = "Opens the cart of a buyer.")
        data class Open(val owner: String)

        /** The KDoc is behind a description and ahead of a title. */
        @Schema(title = "Add an item", description = "  Puts an item into the cart.  ")
        data class Add(val sku: String)

        /** Removes an item, by the KDoc. */
        @Schema(title = "Remove an item", description = " ")
        data class Remove(val sku: String)

        @Schema(title = "Clear the cart")
        data class Clear(val all: Boolean = true)

        @Description("Wow's description.")
        @Schema(title = "Swagger's title", description = "Swagger's description.")
        data class Close(val reason: String)

        @Description(" ")
        @Summary("Wow's summary")
        @Schema(title = "Swagger's title", description = "Swagger's description.")
        data class Reopen(val reason: String)

        @Summary("Wow's summary")
        @Schema(title = "Swagger's title")
        data class Share(val with: String)

        @Summary(" ")
        @Schema(title = "Swagger's title", name = "Renamed", hidden = true, deprecated = true)
        data class Unshare(val with: String)

        @Schema(description = "The cart was opened.")
        data class Opened(val owner: String)

        @Schema(name = "ItemAdded", hidden = true)
        data class Added(val sku: String)
        """.trimIndent(),
    )

    private val cart = SourceFile.kotlin(
        "Cart.kt",
        """
        package sample

        import io.swagger.v3.oas.annotations.media.Schema
        import me.ahoo.wow.api.annotation.AggregateRoot

        @AggregateRoot
        @Schema(title = "Cart", description = "A buyer's cart.")
        class Cart(val id: String) {
            fun onCommand(command: Open): Opened = Opened(command.owner)
            fun onCommand(command: Add): Added = Added(command.sku)
            fun onCommand(command: Remove): Added = Added(command.sku)
            fun onCommand(command: Clear): Added = Added("")
            fun onCommand(command: Close): Added = Added(command.reason)
            fun onCommand(command: Reopen): Added = Added(command.reason)
            fun onCommand(command: Share): Added = Added(command.with)
            fun onCommand(command: Unshare): Added = Added(command.with)
            fun onSourcing(event: Opened) = Unit
            fun onSourcing(event: Added) = Unit
        }
        """.trimIndent(),
    )

    private fun aggregate(compilation: KotlinCompilation): AggregateManifest {
        val file = compilation.workingDir.walkTopDown()
            .filter { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
            .single()
        val fragment = ManifestTree.read(jacksonObjectMapper().readValue(file, Map::class.java), ManifestTree.REFUSE)
        return fragment.contexts.single().aggregates.single()
    }

    /** What each command says it is, whatever the KDoc adds: [remove] is the one case the KDoc decides. */
    private fun commands(remove: String?) = mapOf(
        "Open" to "Opens the cart of a buyer.",
        "Add" to "Puts an item into the cart.",
        "Remove" to remove,
        "Clear" to "Clear the cart",
        "Close" to "Wow's description.",
        "Reopen" to "Swagger's description.",
        "Share" to "Wow's summary",
        "Unshare" to "Swagger's title",
    )

    @Test
    fun `a swagger schema's description and title should describe a command, an event and an aggregate behind Wow's own`() {
        val (compilation, result) = compileModel("generate", context, api, cart)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val aggregate = aggregate(compilation)
        aggregate.description.assert().isEqualTo("A buyer's cart.")
        // A blank description says nothing: the KDoc is next, ahead of the title.
        aggregate.domainCommands.associate { it.name to it.description }.assert()
            .isEqualTo(commands(remove = "Removes an item, by the KDoc."))
        // Nothing but the two words is read: a name, hidden and deprecated change no entry.
        aggregate.domainCommands.map { it.name }.assert().contains("Unshare").doesNotContain("Renamed")
        aggregate.events.associate { it.name to it.description }.assert()
            .isEqualTo(mapOf("Added" to null, "Opened" to "The cart was opened."))
    }

    @Test
    fun `a swagger schema of a class read from a dependency should describe it, with no KDoc to read`() {
        val (compilation, result) = compileModelAgainst("generate", listOf(compileLibrary(api)), context, cart)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val aggregate = aggregate(compilation)
        aggregate.domainCommands.associate { it.name to it.description }.assert()
            .isEqualTo(commands(remove = "Remove an item"))
        aggregate.events.associate { it.name to it.description }.assert()
            .isEqualTo(mapOf("Added" to null, "Opened" to "The cart was opened."))
    }

    @Test
    fun `a swagger word KSP evaluated no value for should fail the compilation, naming the class and the argument`() {
        val unread = SourceFile.kotlin(
            "Unread.kt",
            """
            package sample

            import io.swagger.v3.oas.annotations.media.Schema
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            object Local {
                val text = "not a constant"
            }

            @CreateAggregate
            @Schema(description = Local.text)
            data class Open(val owner: String)

            data class Opened(val owner: String)

            @AggregateRoot
            class Cart(val id: String) {
                fun onCommand(command: Open): Opened = Opened(command.owner)
                fun onSourcing(event: Opened) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", context, unread)
        result.exitCode.assert().isNotEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().contains("@Schema of sample.Open: KSP evaluated no value for its argument description")
    }
}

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

package me.ahoo.wow.manifest.tools

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.net.URLClassLoader

/**
 * End-to-end build parity for compiled-library (`*-api` -> `*-domain`) bodied enum handler keys (#8465): KSP2 reports
 * deserialized enum classes as `FINAL` with empty entry declarations, so [SchemaIntrospector] refuses bodied enums
 * (whose constants are anonymous subclasses) during Manifest generation while accepting plain enums and empty-body
 * Kotlin enums that `kotlinc` compiles as `final`. A library's Java record goes the same way, KSP then the schemas,
 * into a Kotlin domain that takes it as a command, an event or a value of its state.
 */
@OptIn(ExperimentalCompilerApi::class)
class HandlerKeysBuildTest {
    private val apiKotlin = SourceFile.kotlin(
        "ApiEnums.kt",
        """
        package sample

        enum class LibPlainEnum { A, B }
        enum class LibPlainWithMembers(val code: Int) {
            A(1),
            B(2);

            fun label(): String = name.lowercase()
        }
        enum class LibEmptyBodyEnum {
            A {},
        }
        sealed interface LibSealedEvent
        enum class LibBodiedEnum : LibSealedEvent {
            A {
                override fun toString(): String = "a"
            },
        }
        class LibContainer {
            enum class NestedBodiedEnum {
                A {
                    override fun toString(): String = "a"
                },
            }
        }
        """.trimIndent(),
    )

    private val apiJavaBodied = SourceFile.java(
        "JavaBodiedEnum.java",
        """
        package sample;

        public enum JavaBodiedEnum {
            A {
                @Override
                public String toString() { return "a"; }
            };
        }
        """.trimIndent(),
    )

    private val apiJavaPlain = SourceFile.java(
        "JavaPlainEnum.java",
        """
        package sample;

        public enum JavaPlainEnum {
            A, B;
        }
        """.trimIndent(),
    )

    private val apiJavaRecords = arrayOf(
        SourceFile.java(
            "Reprice.java",
            """
            package sample;

            import me.ahoo.wow.api.annotation.AggregateId;

            public record Reprice(@AggregateId String sku, String note, long amount) {
            }
            """.trimIndent(),
        ),
        SourceFile.java(
            "Repriced.java",
            """
            package sample;

            public record Repriced(String note, long amount) {
            }
            """.trimIndent(),
        ),
    )

    private fun compileApi(): File {
        val compilation = KotlinCompilation().apply {
            sources = listOf(apiKotlin, apiJavaBodied, apiJavaPlain, *apiJavaRecords)
            inheritClassPath = true
            jvmTarget = "21"
            messageOutputStream = java.io.OutputStream.nullOutputStream()
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return result.outputDirectory
    }

    private fun compileDomain(apiDir: File, rootBody: String, stateBody: String): Pair<URLClassLoader, File> {
        val domain = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.MountedCommand

            @CreateAggregate
            data class Create(val name: String)
            data class Created(val name: String)
            @MountedCommand(aggregate = "cart", transformsTo = [Create::class])
            enum class MountedBodiedEnum {
                A {
                    override fun toString(): String = "a"
                },
            }

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: Create): Created = Created(command.name)
                $rootBody
            }

            class CartState {
                fun onSourcing(event: Created) {}
                $stateBody
            }
            """.trimIndent(),
        )
        val compilation = KotlinCompilation().apply {
            sources = listOf(domain)
            classpaths = classpaths + apiDir
            inheritClassPath = true
            jvmTarget = "21"
            messageOutputStream = java.io.OutputStream.nullOutputStream()
            configureKsp {
                withCompilation = true
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
                processorOptions["wow.context"] = "shop"
                processorOptions["wow.module"] = "shop-domain"
            }
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val loader = URLClassLoader(
            arrayOf(result.outputDirectory.toURI().toURL(), apiDir.toURI().toURL()),
            javaClass.classLoader,
        )
        return loader to fragment
    }

    @Test
    fun `manifest generation should refuse compiled-library bodied enums as command or event keys`() {
        val apiDir = compileApi()
        val (loader, fragment) = compileDomain(
            apiDir,
            rootBody = """
                fun onCommand(command: LibBodiedEnum): Created = Created(command.name)
                fun onCommand(command: LibContainer.NestedBodiedEnum): Created = Created(command.name)
                fun onCommand(command: JavaBodiedEnum): Created = Created(command.name)
            """.trimIndent(),
            stateBody = """
                fun onSourcing(event: LibSealedEvent) {}
                fun onSourcing(event: JavaBodiedEnum) {}
            """.trimIndent(),
        )
        loader.use {
            val error = assertThrows<IllegalStateException> {
                SchemaIntrospector(it).complete(ManifestJson.read(fragment))
            }
            error.message.assert()
                .contains("shop.cart command sample.LibBodiedEnum")
                .contains("shop.cart command sample.LibContainer\$NestedBodiedEnum")
                .contains("shop.cart command sample.JavaBodiedEnum")
                .contains("shop.cart event sample.LibBodiedEnum")
                .contains("shop.cart event sample.JavaBodiedEnum")
        }
    }

    @Test
    fun `manifest generation should accept compiled-library plain enums and empty-body Kotlin enums`() {
        val apiDir = compileApi()
        val (loader, fragment) = compileDomain(
            apiDir,
            rootBody = """
                fun onCommand(command: LibPlainEnum): LibPlainEnum = command
                fun onCommand(command: LibPlainWithMembers): LibPlainWithMembers = command
                fun onCommand(command: LibEmptyBodyEnum): LibEmptyBodyEnum = command
                fun onCommand(command: JavaPlainEnum): JavaPlainEnum = command
            """.trimIndent(),
            stateBody = """
                fun onSourcing(event: LibPlainEnum) {}
                fun onSourcing(event: LibPlainWithMembers) {}
                fun onSourcing(event: LibEmptyBodyEnum) {}
                fun onSourcing(event: JavaPlainEnum) {}
            """.trimIndent(),
        )
        loader.use {
            val completed = SchemaIntrospector(it).complete(ManifestJson.read(fragment))
            completed.contexts.single().aggregates.single().events.map { event -> event.name }.assert()
                .contains("LibPlainEnum", "LibPlainWithMembers", "LibEmptyBodyEnum", "JavaPlainEnum")
        }
    }

    @Test
    fun `a library's Java record a Kotlin domain holds should have the schema Wow's JSON reads it by`() {
        val apiDir = compileApi()
        val (loader, fragment) = compileDomain(
            apiDir,
            rootBody = "fun onCommand(command: Reprice): Repriced = Repriced(command.note(), command.amount())",
            stateBody = """
                var last: Repriced? = null
                    private set
                fun onSourcing(event: Repriced) { last = event }
            """.trimIndent(),
        )
        loader.use {
            val completed = SchemaIntrospector(it).complete(ManifestJson.read(fragment))
            val cart = completed.contexts.single().aggregates.single()
            cart.commands.single { command -> command.name == "Reprice" }.idProperty.assert().isEqualTo("sku")
            cart.events.map { event -> event.name }.assert().contains("Repriced")
            // A reference left out reads as null, and a primitive the record takes is refused (#7706).
            listOf("sample.Reprice", "sample.Repriced").forEach { record ->
                val schema = SchemaIntrospectorFixtures.defOf(completed, record)
                val properties = schema["properties"] as Map<*, *>
                (properties["note"] as Map<*, *>)["type"].assert().describedAs(record)
                    .isEqualTo(listOf("string", "null"))
                (properties["amount"] as Map<*, *>)["type"].assert().describedAs(record).isEqualTo("integer")
                schema["required"].assert().describedAs(record).isEqualTo(listOf("amount"))
            }
            val state = SchemaIntrospectorFixtures.defOf(completed, "sample.CartState")
            // The state's value is that record, or null before its first event.
            (state["properties"] as Map<*, *>)["last"].assert().isEqualTo(
                mapOf(
                    "anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/shop.cart.Repriced")),
                ),
            )
        }
    }
}

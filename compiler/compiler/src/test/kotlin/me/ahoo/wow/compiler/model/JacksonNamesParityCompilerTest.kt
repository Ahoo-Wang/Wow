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
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * Command-side wire name parity (#7973 items 1, 3 and 4): `AggregateIdResolver` and `OccurredAtResolver` read an
 * inherited property's name on the concrete command class as [WowJson.mapper] writes it — honouring the subclass's
 * own primary constructor parameter, ignoring `@param:` and pre-Kotlin-2.4 superclass parameter annotations, and
 * letting a later `@JacksonAnnotationsInside` bundle override an earlier direct `@JsonProperty`.
 */
@OptIn(ExperimentalCompilerApi::class)
class JacksonNamesParityCompilerTest {
    private val context = SourceFile.kotlin(
        "ShopContext.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.BoundedContext

        @BoundedContext(name = "shop")
        object ShopContext
        """.trimIndent(),
    )

    private fun compileWithLanguage(language: String?, vararg sources: SourceFile): Pair<KotlinCompilation, com.tschuchort.compiletesting.JvmCompilationResult> {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = sources.toList() + NineXStubs.SOURCES
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions[ModelSymbolProcessorProvider.OPTION] = "generate"
                if (language != null) {
                    languageVersion = language
                }
            }
            if (language != null) {
                languageVersion = language
            }
            jvmTarget = "21"
        }
        return compilation to compilation.compile()
    }

    private fun writtenKeys(loader: ClassLoader, name: String, vararg args: Any): Set<String> {
        val type = loader.loadClass("sample.$name")
        val ctor = type.declaredConstructors.single { it.parameterCount == args.size }
        val node = WowJson.mapper.valueToTree<JsonNode>(ctor.newInstance(*args))
        return node.propertyNames().toSet()
    }

    @Test
    fun `item 4 - subclass primary constructor parameter renames inherited AggregateId and OccurredAt as Jackson writes them`() {
        val (compilation, result) = compileModel("generate", context, COMMAND_SHAPES)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)

        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val commands = ManifestFragmentFixtures.read(fragment).contexts.single().aggregates.single().commands
            .associateBy { it.name }

        writtenKeys(result.classLoader, "SubId", "c").assert().containsExactly("zone")
        commands.getValue("SubId").idProperty.assert().isEqualTo("zone")

        writtenKeys(result.classLoader, "SubParamId", "c").assert().containsExactly("city")
        commands.getValue("SubParamId").idProperty.assert().isEqualTo("city")

        writtenKeys(result.classLoader, "SubAt", 1L).assert().containsExactly("at")
        commands.getValue("SubAt").occurredAtProperty.assert().isEqualTo("at")

        writtenKeys(result.classLoader, "SubParamAt", 1L).assert().containsExactly("placedAt")
        commands.getValue("SubParamAt").occurredAtProperty.assert().isEqualTo("placedAt")

        writtenKeys(result.classLoader, "BundleId", "c").assert().containsExactly("city")
        commands.getValue("BundleId").idProperty.assert().isEqualTo("city")

        result.messages.assert().contains(
            "command UnmarkedSubId has a String property id (inherited from the class sample.UnmarkedIdBase, " +
                "marked @JsonIgnore or listed in @JsonIgnoreProperties)",
        )
    }

    private companion object {
        val COMMAND_SHAPES = SourceFile.kotlin(
            "Commands.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
            import com.fasterxml.jackson.annotation.JsonIgnoreProperties
            import com.fasterxml.jackson.annotation.JsonProperty
            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OccurredAt

            @Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.VALUE_PARAMETER)
            @Retention(AnnotationRetention.RUNTIME)
            @JacksonAnnotationsInside
            @JsonProperty(required = true)
            annotation class RequiredField

            open class IdBase(@AggregateId val city: String)
            class SubId(@JsonProperty("zone") city: String) : IdBase(city)

            open class ParamIdBase(@param:JsonProperty("town") @AggregateId val city: String)
            class SubParamId(city: String) : ParamIdBase(city)

            open class AtBase(@OccurredAt val placedAt: Long)
            @CreateAggregate
            class SubAt(@JsonProperty("at") placedAt: Long) : AtBase(placedAt)

            open class ParamAtBase(@param:JsonProperty("when") @OccurredAt val placedAt: Long)
            @CreateAggregate
            class SubParamAt(placedAt: Long) : ParamAtBase(placedAt)

            data class BundleId(
                @JsonProperty("town")
                @RequiredField
                @AggregateId
                val city: String,
            )

            open class UnmarkedIdBase(val id: String)
            @JsonIgnoreProperties("zone")
            class UnmarkedSubId(@JsonProperty("zone") id: String) : UnmarkedIdBase(id)

            data class Done(val n: Int)

            @AggregateRoot
            class Shop(val id: String) {
                fun onCommand(command: SubId): Done = Done(1)
                fun onCommand(command: SubParamId): Done = Done(1)
                fun onCommand(command: SubAt): Done = Done(1)
                fun onCommand(command: SubParamAt): Done = Done(1)
                fun onCommand(command: BundleId): Done = Done(1)
                fun onCommand(command: UnmarkedSubId): Done = Done(1)
                fun onSourcing(event: Done) = Unit
            }
            """.trimIndent(),
        )
        val LIB_23_SOURCE = SourceFile.kotlin(
            "Lib23.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty

            open class Lib23Base(@JsonProperty("town") val city: String)
            """.trimIndent(),
        )
        val LIB_24_SOURCE = SourceFile.kotlin(
            "Lib24.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty

            open class Lib24Base(@JsonProperty("town") val city: String)
            """.trimIndent(),
        )
        val JAVA_BASE = SourceFile.java(
            "JavaParamBase.java",
            """
            package sample;

            import com.fasterxml.jackson.annotation.JsonProperty;

            public class JavaParamBase {
                public final String city;
                public JavaParamBase(@JsonProperty("town") String city) { this.city = city; }
            }
            """.trimIndent(),
        )
        val LIB_STATE = SourceFile.kotlin(
            "LibState.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot

            class Lib23Sub(city: String) : Lib23Base(city)
            class Lib24Sub(city: String) : Lib24Base(city)
            class JavaParamSub(city: String) : JavaParamBase(city)

            data class LibDo(val n: Int)
            data class LibDone(val n: Int)

            class LibState(val id: String) {
                var sub23: Lib23Sub = Lib23Sub("a")
                var sub24: Lib24Sub = Lib24Sub("b")
                var javaSub: JavaParamSub = JavaParamSub("c")
                fun onSourcing(event: LibDone) = Unit
            }

            @AggregateRoot
            class LibRoot(private val state: LibState) {
                fun onCommand(command: LibDo): LibDone = LibDone(1)
            }
            """.trimIndent(),
        )
        val PRE_24_STATE = SourceFile.kotlin(
            "Pre24State.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty
            import me.ahoo.wow.api.annotation.AggregateRoot

            @Target(AnnotationTarget.FIELD)
            @Retention(AnnotationRetention.RUNTIME)
            annotation class FieldTag

            open class Pre24Base(
                @JsonProperty("town") val city: String,
                @JsonProperty("area") var zip: String = "z",
                @param:JsonProperty("ignored") val note: String = "n",
                @FieldTag val tagged: String = "t",
            )
            class Pre24Sub(city: String) : Pre24Base(city)

            data class Pre24Do(val n: Int)
            data class Pre24Done(val n: Int)

            class Pre24State(val id: String) {
                var base: Pre24Base = Pre24Base("b")
                var sub: Pre24Sub = Pre24Sub("s")
                fun onSourcing(event: Pre24Done) = Unit
            }

            @AggregateRoot
            class Pre24Root(private val state: Pre24State) {
                fun onCommand(command: Pre24Do): Pre24Done = Pre24Done(1)
            }
            """.trimIndent(),
        )
    }

    @Test
    fun `items 3 and 4 - module below Kotlin 2_4 does not leak superclass constructor parameter name into subclass command`() {
        val source = SourceFile.kotlin(
            "LegacyCommands.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty
            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OccurredAt

            class LegacyIdOwn(@JsonProperty("town") @AggregateId val city: String)
            open class LegacyIdBase(@JsonProperty("town") @AggregateId val city: String)
            class LegacyIdSub(city: String) : LegacyIdBase(city)

            open class LegacyFieldBase(@field:JsonProperty("town") @AggregateId val city: String)
            class LegacyFieldSub(city: String) : LegacyFieldBase(city)

            open class LegacyAtBase(@JsonProperty("when") @OccurredAt val placedAt: Long)
            @CreateAggregate
            class LegacyAtSub(placedAt: Long) : LegacyAtBase(placedAt)

            data class Done(val n: Int)

            @AggregateRoot
            class LegacyShop(val id: String) {
                fun onCommand(command: LegacyIdOwn): Done = Done(1)
                fun onCommand(command: LegacyIdSub): Done = Done(1)
                fun onCommand(command: LegacyFieldSub): Done = Done(1)
                fun onCommand(command: LegacyAtSub): Done = Done(1)
                fun onSourcing(event: Done) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileWithLanguage("2.3", context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)

        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val commands = ManifestFragmentFixtures.read(fragment).contexts.single().aggregates.single().commands
            .associateBy { it.name }

        writtenKeys(result.classLoader, "LegacyIdOwn", "c").assert().containsExactly("town")
        commands.getValue("LegacyIdOwn").idProperty.assert().isEqualTo("town")

        writtenKeys(result.classLoader, "LegacyIdSub", "c").assert().containsExactly("city")
        commands.getValue("LegacyIdSub").idProperty.assert().isEqualTo("city")

        writtenKeys(result.classLoader, "LegacyFieldSub", "c").assert().containsExactly("town")
        commands.getValue("LegacyFieldSub").idProperty.assert().isEqualTo("town")

        writtenKeys(result.classLoader, "LegacyAtSub", 1L).assert().containsExactly("placedAt")
        commands.getValue("LegacyAtSub").occurredAtProperty.assert().isEqualTo("placedAt")
    }

    @Test
    fun `item 3 - query constants respect Kotlin 2_3, library origins and Java constructors`() {
        val lib23 = compileLibraryWithLanguage("2.3", LIB_23_SOURCE)
        val lib24 = compileLibraryWithLanguage("2.4", LIB_24_SOURCE)
        val (_, result) = compileWithLanguage(null, listOf(lib23, lib24), context, JAVA_BASE, LIB_STATE)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val paths = queryPaths(result.classLoader, "sample.LibStateProperties")
        paths.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.sub23",
            "state.sub24",
            "state.sub24.town",
            "state.javaSub",
            "state.javaSub.city",
        )
        val (_, pre24) = compileWithLanguage("2.3", emptyList(), context, PRE_24_STATE)
        pre24.exitCode.assert().withFailMessage { pre24.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        queryPaths(pre24.classLoader, "sample.Pre24StateProperties").assert().containsExactlyInAnyOrder(
            "state.id",
            "state.base",
            "state.base.town",
            "state.base.area",
            "state.base.ignored",
            "state.base.tagged",
            "state.sub",
            "state.sub.tagged",
        )
    }

    private fun compileLibraryWithLanguage(language: String, source: SourceFile): java.io.File {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(source)
            languageVersion = language
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return result.outputDirectory
    }

    private fun compileWithLanguage(
        language: String?,
        libraries: List<java.io.File>,
        vararg sources: SourceFile,
    ): Pair<KotlinCompilation, com.tschuchort.compiletesting.JvmCompilationResult> {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            classpaths = classpaths + libraries
            this.sources = sources.toList() + NineXStubs.SOURCES
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions[ModelSymbolProcessorProvider.OPTION] = "generate"
                if (language != null) languageVersion = language
            }
            if (language != null) languageVersion = language
            jvmTarget = "21"
        }
        return compilation to compilation.compile()
    }

    private fun queryPaths(loader: ClassLoader, name: String): List<String> {
        val type = loader.loadClass(name)
        val instance = type.getField("INSTANCE").get(null)
        val queryField = loader.loadClass("me.ahoo.wow.api.query.QueryField")
        val path = queryField.getMethod("getPath")
        return type.declaredFields.filter { it.type == queryField }.map { field ->
            field.isAccessible = true
            path.invoke(field.get(instance)) as String
        }
    }
}

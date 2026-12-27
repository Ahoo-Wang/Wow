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
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.io.File
import java.net.URLClassLoader

/**
 * End-to-end parity between `<State>Properties` (KSP), the completed state schema (victools / `StateFields`), and
 * what [StateJson.mapper] actually writes for the seven Jackson-name shapes of #7973.
 */
@OptIn(ExperimentalCompilerApi::class)
class JacksonNamesParityTest {
    private inner class Compiled(val loader: ClassLoader, val fragment: File) {
        fun constants(state: String): List<String> {
            val type = loader.loadClass("sample.${state}Properties")
            val instance = type.getField("INSTANCE").get(null)
            return type.declaredFields.filter { it.type.name == QUERY_FIELD }.map { field ->
                field.isAccessible = true
                field.type.getMethod("getPath").invoke(field.get(instance)) as String
            }
        }

        fun complete(): Manifest {
            val completed = SchemaIntrospector(loader).complete(ManifestJson.read(fragment))
            SchemaReferences.check(completed, fragment.name)
            return completed
        }

        fun schemaPaths(completed: Manifest, state: String): List<String> {
            val stateKey = completed.defs.entries
                .first { (_, v) -> (v as? Map<*, *>)?.get(CLASS_KEYWORD) == "sample.$state" }.key
            return StateFields.of(Manifest.schemaRef(stateKey), completed.defs).map { it.path }
        }

        fun writtenPaths(state: String, vararg args: Any): Set<String> {
            val type = loader.loadClass("sample.$state")
            val ctor = type.declaredConstructors.single { it.parameterCount == args.size }
            val instance = ctor.newInstance(*args)
            val root = StateJson.mapper.valueToTree<JsonNode>(instance)
            return collectPaths("state", root)
        }
    }

    private fun collectPaths(prefix: String, node: JsonNode): Set<String> = buildSet {
        if (!node.isObject) return@buildSet
        node.properties().forEach { (key, value) ->
            val path = "$prefix.$key"
            add(path)
            if (value.isObject) addAll(collectPaths(path, value))
        }
    }

    private fun compile(
        kotlinSource: String,
        javaSources: List<SourceFile> = emptyList(),
        language: String? = null,
        libraries: List<File> = emptyList(),
    ): Compiled {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            classpaths = classpaths + libraries
            sources = listOf(SourceFile.kotlin("Shapes.kt", "$HEADER\n$kotlinSource")) + javaSources
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
                if (language != null) {
                    languageVersion = language
                }
            }
            if (language != null) {
                languageVersion = language
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val urls = (listOf(result.outputDirectory) + libraries).map { it.toURI().toURL() }.toTypedArray()
        return Compiled(URLClassLoader(urls, javaClass.classLoader), fragment)
    }

    private fun compileLib(kotlinSource: String, language: String? = null): File {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Lib.kt", kotlinSource.trimIndent()))
            if (language != null) {
                languageVersion = language
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return result.outputDirectory
    }

    private fun aggregate(state: String, body: String): String = """
        @CreateAggregate data class ${state}Do(val n: Int)
        data class ${state}Done(val n: Int)
        @AggregateRoot class ${state}Root(private val state: $state) {
            fun onCommand(command: ${state}Do): ${state}Done = ${state}Done(command.n)
        }
        ${body.trimIndent().replace(ON_SOURCING, "fun onSourcing(event: ${state}Done) = Unit")}
    """.trimIndent()

    @Test
    fun `items 1 and 5 - later bundle overrides earlier direct JsonProperty in both constants and schema`() {
        val source = aggregate(
            "BundleOverrideState",
            """
            @Target(
                AnnotationTarget.FIELD,
                AnnotationTarget.PROPERTY_GETTER,
                AnnotationTarget.VALUE_PARAMETER,
                AnnotationTarget.ANNOTATION_CLASS,
            )
            @Retention(AnnotationRetention.RUNTIME)
            @JacksonAnnotationsInside
            @JsonProperty(required = true)
            annotation class RequiredMark

            @Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
            @Retention(AnnotationRetention.RUNTIME)
            @JacksonAnnotationsInside
            @RequiredMark
            annotation class NestedRequiredMark

            class BundleOverrideState(val id: String) {
                @JsonProperty("town")
                @RequiredMark
                var city: String = "c"

                @RequiredMark
                @JsonProperty("zone")
                var zip: String = "z"

                @JsonProperty("legacy")
                @NestedRequiredMark
                var region: String = "r"

                @get:JsonProperty("title")
                @get:RequiredMark
                val label: String get() = "l"

                ON_SOURCING
            }
            """,
        )
        val compiled = compile(source)
        val completed = compiled.complete()
        val expected = listOf("state.id", "state.city", "state.zone", "state.region", "state.label")
        val absent = listOf("state.town", "state.zip", "state.legacy", "state.title")

        compiled.writtenPaths("BundleOverrideState", "i").assert().containsExactlyInAnyOrderElementsOf(expected)
        compiled.constants("BundleOverrideState").assert().containsExactlyInAnyOrderElementsOf(expected)
        val schemaPaths = compiled.schemaPaths(completed, "BundleOverrideState")
        schemaPaths.assert().containsExactlyInAnyOrderElementsOf(expected)
        schemaPaths.assert().doesNotContainAnyElementsOf(absent)
    }

    @Test
    fun `item 2 - Java bean getter inherits JsonProperty and JsonIgnore from interface getter`() {
        val kotlin = aggregate("JavaInterfaceState", "")
        val compiled = compile(kotlin, JAVA_INTERFACE_SOURCES)
        val completed = compiled.complete()
        val expected = listOf("state.id", "state.town", "state.restored", "state.title")
        val absent = listOf("state.city", "state.secret", "state.label", "state.hiddenLabel")

        compiled.writtenPaths("JavaInterfaceState").assert().containsExactlyInAnyOrderElementsOf(expected)
        compiled.constants("JavaInterfaceState").assert().containsExactlyInAnyOrderElementsOf(expected)
        val schemaPaths = compiled.schemaPaths(completed, "JavaInterfaceState")
        schemaPaths.assert().containsExactlyInAnyOrderElementsOf(expected)
        schemaPaths.assert().doesNotContainAnyElementsOf(absent)
    }

    @Test
    fun `item 3 - module below Kotlin 2_4 does not emit superclass parameter name on subclass`() {
        val source = aggregate(
            "Pre24State",
            """
            open class Pre24Base(@JsonProperty("town") val city: String)
            class Pre24Sub(city: String) : Pre24Base(city)
            class Pre24State(val id: String) {
                var base: Pre24Base = Pre24Base("b")
                var sub: Pre24Sub = Pre24Sub("s")
                ON_SOURCING
            }
            """,
        )
        val compiled = compile(source, language = "2.3")
        val completed = compiled.complete()

        val written = compiled.writtenPaths("Pre24State", "i")
        written.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.base",
            "state.base.town",
            "state.sub",
            "state.sub.city",
        )
        val constants = compiled.constants("Pre24State")
        constants.assert().containsExactlyInAnyOrder("state.id", "state.base", "state.base.town", "state.sub")
        val schemaPaths = compiled.schemaPaths(completed, "Pre24State")
        schemaPaths.assert().containsAll(constants)
        schemaPaths.assert().doesNotContain("state.sub.town")
    }

    @Test
    fun `item 3 library - Kotlin 2_3 library superclass omits name while Kotlin 2_4 library keeps it`() {
        val lib23 = compileLib(
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty

            open class Lib23Base(@JsonProperty("town") val city: String)
            """,
            language = "2.3",
        )
        val lib24 = compileLib(
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonProperty

            open class Lib24Base(@JsonProperty("town") val city: String)
            """,
            language = "2.4",
        )
        val source = aggregate(
            "Lib23State",
            """
            class Lib23Sub(city: String) : Lib23Base(city)
            class Lib24Sub(city: String) : Lib24Base(city)
            class Lib23State(val id: String) {
                var base: Lib23Base = Lib23Base("b")
                var sub23: Lib23Sub = Lib23Sub("s")
                var sub24: Lib24Sub = Lib24Sub("s")
                ON_SOURCING
            }
            """,
        )
        val compiled = compile(source, libraries = listOf(lib23, lib24))
        val completed = compiled.complete()

        val written = compiled.writtenPaths("Lib23State", "i")
        written.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.base",
            "state.base.town",
            "state.sub23",
            "state.sub23.city",
            "state.sub24",
            "state.sub24.town",
        )
        val constants = compiled.constants("Lib23State")
        constants.assert().containsExactlyInAnyOrder(
            "state.id",
            "state.base",
            "state.base.town",
            "state.sub23",
            "state.sub24",
            "state.sub24.town",
        )
        val schemaPaths = compiled.schemaPaths(completed, "Lib23State")
        schemaPaths.assert().containsAll(constants)
        schemaPaths.assert().doesNotContain("state.sub23.town")
    }

    @Test
    fun `item 6 - schema describes inherited property under subclass constructor parameter name`() {
        val source = aggregate(
            "SubParamSchemaState",
            """
            open class SubParamPlain(val city: String)
            class SubParamRenamed(@JsonProperty("zone") city: String) : SubParamPlain(city)
            class SubParamSchemaState(val id: String) {
                var renamed: SubParamRenamed = SubParamRenamed("r")
                ON_SOURCING
            }
            """,
        )
        val compiled = compile(source)
        val completed = compiled.complete()

        compiled.writtenPaths("SubParamSchemaState", "i").assert()
            .containsExactlyInAnyOrder("state.id", "state.renamed", "state.renamed.zone")
        compiled.constants("SubParamSchemaState").assert()
            .containsExactlyInAnyOrder("state.id", "state.renamed")
        val schemaPaths = compiled.schemaPaths(completed, "SubParamSchemaState")
        schemaPaths.assert().containsExactlyInAnyOrder("state.id", "state.renamed", "state.renamed.zone")
        schemaPaths.assert().doesNotContain("state.renamed.city")
    }

    @Test
    fun `item 7 - schema applies subclass JsonNaming over inherited field and computed getter`() {
        val source = aggregate(
            "SubNamingState",
            """
            open class SubNamingBase(val fullName: String) {
                val displayTitle: String get() = fullName
            }
            @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
            class SubNamingKid(fullName: String) : SubNamingBase(fullName)
            class SubNamingState(val id: String) {
                var kid: SubNamingKid = SubNamingKid("k")
                ON_SOURCING
            }
            """,
        )
        val compiled = compile(source)
        val completed = compiled.complete()
        val expected = listOf("state.id", "state.kid", "state.kid.full_name", "state.kid.display_title")
        val absent = listOf("state.kid.fullName", "state.kid.displayTitle")

        compiled.writtenPaths("SubNamingState", "i").assert().containsExactlyInAnyOrderElementsOf(expected)
        compiled.constants("SubNamingState").assert().containsExactlyInAnyOrderElementsOf(expected)
        val schemaPaths = compiled.schemaPaths(completed, "SubNamingState")
        schemaPaths.assert().containsExactlyInAnyOrderElementsOf(expected)
        schemaPaths.assert().doesNotContainAnyElementsOf(absent)
    }

    private companion object {
        const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
        const val ON_SOURCING = "ON_SOURCING"
        val HEADER = """
            package sample

            import com.fasterxml.jackson.annotation.*
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import tools.jackson.databind.PropertyNamingStrategies
            import tools.jackson.databind.annotation.JsonNaming

            @BoundedContext(name = "parity")
            object ParityContext
        """.trimIndent()
        val JAVA_INTERFACE_SOURCES = listOf(
            SourceFile.java(
                "LocatedView.java",
                """
                package sample;

                import com.fasterxml.jackson.annotation.JsonIgnore;
                import com.fasterxml.jackson.annotation.JsonProperty;

                public interface LocatedView {
                    @JsonProperty("town")
                    String getCity();

                    @JsonIgnore
                    String getSecret();

                    @JsonIgnore
                    String getRestored();

                    @JsonProperty("title")
                    String getLabel();

                    @JsonIgnore
                    String getHiddenLabel();
                }
                """.trimIndent(),
            ),
            SourceFile.java(
                "JavaInterfaceState.java",
                """
                package sample;

                import com.fasterxml.jackson.annotation.JsonIgnore;

                public class JavaInterfaceState implements LocatedView {
                    public String id = "i";
                    private String city = "c";
                    private final String secret = "s"; // final: an unheld one is refused (#9181)
                    private String restored = "r";

                    @Override
                    public String getCity() { return city; }

                    @Override
                    public String getSecret() { return secret; }

                    @Override
                    @JsonIgnore(false)
                    public String getRestored() { return restored; }

                    @Override
                    public String getLabel() { return "l"; }

                    @Override
                    public String getHiddenLabel() { return "h"; }

                    public void onSourcing(JavaInterfaceStateDone event) { }
                }
                """.trimIndent(),
            ),
        )
    }
}

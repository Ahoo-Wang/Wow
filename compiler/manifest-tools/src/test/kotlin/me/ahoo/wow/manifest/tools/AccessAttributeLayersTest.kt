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
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.ATTRIBUTE
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.BUILDS
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.MARKS
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.PROCESSOR
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.QUERY_FIELDS
import me.ahoo.wow.manifest.tools.AccessAttributeLayersTest.Layer.UNWRITTEN
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.StateQueryFields
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.net.URLClassLoader

/**
 * Who refuses an access attribute that is a write-only value (#7849), as a build meets it: the model processor at
 * compile time, by a mark on the member or on what it overrides ([PROCESSOR]); then generating the Manifest, over the
 * processor's own fragment and classes, by Jackson's reading of the state: for a value the state reads and Wow's JSON
 * writes under no name the class reads it by, attribute or not, whatever its default ([UNWRITTEN], #9143), for a
 * member whose value Wow's JSON reads and writes under none of its names ([ATTRIBUTE]), or for a write-only mark Wow's
 * JSON does not take ([MARKS], #7835). Every row is one source
 * run through both, as a domain module's build runs them; a row that is refused is refused by one of them, and a row
 * that [BUILDS] is one Wow's JSON writes.
 *
 * The rows are #7849's table; the shapes two independent reads ran through `437a0e9367`'s processor and a generation
 * (`S01` to `S71`, then `F`, `Q2`, `N`, `X` and `D`); two of the processor's own rows, functions returning a write-only field's value (`gettable`, a
 * synthetic `getVault`); supertypes from a library, whose marks the processor reads from its classes; and two that
 * build. In a row's Kotlin, `WO` is `JsonProperty(access = WRITE_ONLY)` and `J.` names Jackson's annotations.
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessAttributeLayersTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `an access attribute that is a write-only value is refused by the processor or by the generation`(row: Row) {
        val pkg = packageOf(row)
        val state = "$pkg.DocumentState"
        val (layer, words) = run(row, pkg)
        layer.assert().describedAs("$row: $words").isEqualTo(row.layer)
        when (row.layer) {
            PROCESSOR -> words.assert().contains("@Access ${row.member} ", "write-only")
            ATTRIBUTE -> words.assert().contains(
                "$state's @Access ${row.member}, which Wow's JSON reads as ${row.property} and writes under none of " +
                    "its names",
            )
            UNWRITTEN -> words.assert().contains(AccessFragments.unwritten(state, row.property))
            MARKS -> words.assert().contains("Write-only marks Wow's JSON does not take: $state.${row.property}")
            QUERY_FIELDS -> words.assert().contains("DocumentStateProperties.${row.property}")
            BUILDS -> words.assert().isEmpty()
        }
    }

    /**
     * Who refuses a row first, as a build runs them: the processor, then the generation, by a value the state reads
     * and Wow's JSON does not write under that name, by an access attribute that is a write-only value, by a write-only mark it does not take, or by a query field the state's schema does not
     * hold ([QUERY_FIELDS], no refusal of an access attribute: a check the worker runs after); or none.
     */
    enum class Layer { PROCESSOR, UNWRITTEN, ATTRIBUTE, MARKS, QUERY_FIELDS, BUILDS }

    /**
     * A row: the state's [members], its [supertypes] (a primary constructor, a supertype list), Kotlin beside it
     * ([extra]) and on its class ([annotations]), a [library] compiled before it, without the processor, on its class
     * path; the [attribute], its [member] (`property pin`, `function secret`) and its [property] (Jackson's internal
     * name, a query constant's for [QUERY_FIELDS]) a refusal names, and who refuses it.
     */
    data class Row(
        val name: String,
        val layer: Layer,
        val attribute: String,
        val member: String = "property $attribute",
        val members: String = "",
        val supertypes: String = "",
        val extra: String = "",
        val annotations: String = "",
        val library: String? = null,
        val property: String = attribute,
    ) {
        override fun toString(): String = "$name $attribute: $layer"
    }

    private fun run(row: Row, pkg: String): Pair<Layer, String> {
        val libraries = listOfNotNull(row.library?.let(::compileLibrary))
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            classpaths = libraries
            sources = listOf(SourceFile.kotlin("Document.kt", document(row, pkg)))
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        if (result.exitCode != KotlinCompilation.ExitCode.OK) return PROCESSOR to result.messages
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val urls = (libraries + result.outputDirectory).map { it.toURI().toURL() }.toTypedArray()
        val loader = URLClassLoader(urls, javaClass.classLoader)
        return try {
            // As ManifestTools.completeFragment completes a fragment in the build's worker.
            val completed = SchemaIntrospector(loader).complete(ManifestJson.read(fragment))
            SchemaReferences.check(completed, fragment.name)
            val unqueryable = StateQueryFields.problems(completed, loader)
            check(unqueryable.isEmpty()) { StateQueryFields.problem(unqueryable) }
            BUILDS to ""
        } catch (refused: IllegalStateException) {
            val words = refused.message.orEmpty()
            when {
                words.startsWith("States whose classes read a value Wow's JSON leaves out:") -> UNWRITTEN to words
                words.startsWith(AccessFragments.REFUSED) -> ATTRIBUTE to words
                words.startsWith("Write-only marks Wow's JSON does not take:") -> MARKS to words
                words.startsWith("Query fields of states that name paths") -> QUERY_FIELDS to words
                else -> throw refused
            }
        }
    }

    private fun compileLibrary(source: String): File {
        val result = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Library.kt", kotlin(source)))
            jvmTarget = "21"
        }.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return result.outputDirectory
    }

    companion object {
        private val NON_IDENTIFIER = Regex("[^A-Za-z0-9]+")

        /**
         * Distinct package per row so sibling child URLClassLoaders never reuse a value-class FQN under the `'app'`
         * loader's `ValueClassBoxConverter` (`MethodHandles.lookup().findStatic` loader constraint, #7862 item 6).
         */
        private fun packageOf(row: Row): String = "sample.r_${row.name.replace(NON_IDENTIFIER, "_")}"

        /** A row's Kotlin, `WO` and `J.` written out. */
        private fun kotlin(source: String): String = source
            .replace(Regex("""@(\w+:)?WO\b"""), "@$1JsonProperty(access = JsonProperty.Access.WRITE_ONLY)")
            .replace(Regex("""\bJ\."""), "com.fasterxml.jackson.annotation.")

        /** The document of [row]: an aggregate of a context, its command and event, and its state. */
        private fun document(row: Row, pkg: String): String = kotlin(
            """
            package $pkg

            import com.fasterxml.jackson.annotation.JsonProperty
            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "office")
            object OfficeContext

            @CreateAggregate
            data class Draft(val department: String)
            data class Drafted(val department: String)

            @AggregateRoot
            class Document(private val state: DocumentState) {
                fun onCommand(command: Draft): Drafted = Drafted(command.department)
            }

            ${row.annotations}
            class DocumentState${row.supertypes} {
                var department: String = ""
                fun onSourcing(event: Drafted) {
                    department = event.department
                }
            ${row.members}
            }

            ${row.extra}
            """.trimIndent(),
        )

        @JvmStatic
        fun rows(): List<Row> = accessLayerRows()
    }
}

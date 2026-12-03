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
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.net.URLClassLoader

/**
 * Who refuses an access attribute that is a write-only value (#7849), as a build meets it: the model processor at
 * compile time, by a mark on the member or on what it overrides ([PROCESSOR]); then generating the Manifest, over the
 * processor's own fragment and classes, by Jackson's reading of the state, for a member Wow's JSON reads and writes
 * none of ([ATTRIBUTE]), or for a write-only mark Wow's JSON does not take ([MARKS], #7835). Every row is one source
 * run through both, as a domain module's build runs them; a row that is refused is refused by one of them, and a row
 * that [BUILDS] is one Wow's JSON writes.
 *
 * The rows are #7849's table; the shapes an independent read ran through `437a0e9367`'s processor and a generation
 * (`S01` to `S71`); two of the processor's own rows, functions returning a write-only field's value (`gettable`, a
 * synthetic `getVault`); supertypes from a library, whose marks the processor reads from its classes; and two that
 * build. In a row's Kotlin, `WO` is `JsonProperty(access = WRITE_ONLY)` and `J.` names Jackson's annotations.
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessAttributeLayersTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `an access attribute that is a write-only value is refused by the processor or by the generation`(row: Row) {
        val (layer, words) = run(row)
        layer.assert().describedAs("$row: $words").isEqualTo(row.layer)
        when (row.layer) {
            PROCESSOR -> words.assert().contains("@Access ${row.member} ", "write-only")
            ATTRIBUTE -> words.assert().contains(
                "$STATE's attribute ${row.attribute}, @Access ${row.member}, which Wow's JSON reads as the property " +
                    "${row.property} and writes none of",
            )
            MARKS -> words.assert().contains("Write-only marks Wow's JSON does not take: $STATE.${row.property}")
            QUERY_FIELDS -> words.assert().contains("DocumentStateProperties.${row.property}")
            BUILDS -> words.assert().isEmpty()
        }
    }

    /**
     * Who refuses a row first, as a build runs them: the processor, then the generation, by an access attribute that
     * is a write-only value, by a write-only mark it does not take, or by a query field the state's schema does not
     * hold ([QUERY_FIELDS], no refusal of an access attribute: a check the worker runs after); or none.
     */
    enum class Layer { PROCESSOR, ATTRIBUTE, MARKS, QUERY_FIELDS, BUILDS }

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

    private fun run(row: Row): Pair<Layer, String> {
        val libraries = listOfNotNull(row.library?.let(::compileLibrary))
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            classpaths = libraries
            sources = listOf(SourceFile.kotlin("Document.kt", document(row)))
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        if (result.exitCode != KotlinCompilation.ExitCode.OK) return PROCESSOR to result.messages
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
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
        private const val STATE = "sample.DocumentState"

        /** A row's Kotlin, `WO` and `J.` written out. */
        private fun kotlin(source: String): String = source
            .replace(Regex("""@(\w+:)?WO\b"""), "@$1JsonProperty(access = JsonProperty.Access.WRITE_ONLY)")
            .replace(Regex("""\bJ\."""), "com.fasterxml.jackson.annotation.")

        /** The document of [row]: an aggregate of a context, its command and event, and its state. */
        private fun document(row: Row): String = kotlin(
            """
            package sample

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

        private const val DEPT_ID = "@JvmInline value class DeptId(val value: String)"

        @JvmStatic
        fun rows(): List<Row> =
            table() + marked() + marked2() + bundledAndRenamed() + bundledAndRenamed2() + overridden() + overridden2() +
                generated() + accepted() + accepted2() + library()

        /** #7849's table: six shapes the processor took, which Wow's JSON reads and writes none of, and three it refuses. */
        private fun table() = listOf(
            Row(
                "#7849 1",
                ATTRIBUTE,
                "region",
                members = "@Access @get:J.JsonIgnore @set:JsonProperty var region = \"\""
            ),
            Row(
                "#7849 2",
                ATTRIBUTE,
                "region",
                supertypes = "(@Access val region: String = \"\")",
                annotations = "@J.JsonAutoDetect(getterVisibility = J.JsonAutoDetect.Visibility.NONE)",
            ),
            Row("#7849 3", ATTRIBUTE, "region", supertypes = "(@Access internal val region: String = \"\")"),
            Row(
                "#7849 4",
                ATTRIBUTE,
                "region",
                supertypes = "(@Access @get:J.JsonIgnore @param:JsonProperty(\"region\") val region: String = \"\")",
            ),
            Row(
                "#7849 5",
                ATTRIBUTE,
                "region",
                supertypes = "(@Access val region: String = \"\", val shelf: Int = 0)",
                members = "@J.JsonCreator constructor(@JsonProperty(\"region\", access = JsonProperty.Access.WRITE_ONLY) " +
                    "region: String) : this(region, 0)",
            ),
            Row(
                "#7849 6",
                ATTRIBUTE,
                "region",
                supertypes = "(@Access val region: String = \"\", val shelf: Int = 0)",
                members = "companion object { @JvmStatic @J.JsonCreator fun of(@JsonProperty(\"region\", access = " +
                    "JsonProperty.Access.WRITE_ONLY) region: String) = DocumentState(region, 0) }",
            ),
            Row(
                "#7849 7",
                PROCESSOR,
                "region",
                supertypes = "(@Access @param:WO val region: String = \"\", val shelf: Int = 0)",
                members = "@J.JsonCreator constructor(@JsonProperty(\"region\") region: String) : this(region, 0)",
            ),
            Row(
                "#7849 7b",
                PROCESSOR,
                "region",
                supertypes = "(@Access @param:WO val region: String = \"\", val shelf: Int = 0)",
                members = "companion object { @JvmStatic @J.JsonCreator fun of(@JsonProperty(\"region\") region: String) " +
                    "= DocumentState(region, 0) }",
            ),
            Row("#7849 8", PROCESSOR, "isOpen", members = "@Access @set:WO var isOpen: Boolean = false"),
        )

        /** Marks on the member itself, which the processor reads from the source, where Jackson drops some. */
        private fun marked() = listOf(
            Row(
                "S01",
                PROCESSOR,
                "secret",
                "function secret",
                "@Access @JvmSynthetic @WO fun secret(): String = department"
            ),
            Row(
                "S02",
                PROCESSOR,
                "pin",
                members = "@Access @get:JvmSynthetic @get:WO val pin: String get() = department"
            ),
            Row("S03", PROCESSOR, "pin", members = "@Access @field:J.JsonIgnore @field:WO var pin: String = \"\""),
            Row("S04", PROCESSOR, "pin", supertypes = "(@param:WO @field:J.JsonIgnore @Access val pin: String = \"\")"),
            Row("S04b", PROCESSOR, "pin", supertypes = "(@J.JsonIgnore @param:WO @Access val pin: String = \"\")"),
            Row(
                "S05",
                PROCESSOR,
                "dept",
                supertypes = "(@param:WO @Access val dept: DeptId = DeptId(\"\"))",
                extra = DEPT_ID,
            ),
            Row(
                "S06",
                PROCESSOR,
                "dept",
                members = "@Access @get:WO val dept: DeptId get() = DeptId(department)",
                extra = DEPT_ID,
            ),
            Row("S11", PROCESSOR, "isOpen", supertypes = "(@param:WO @Access val isOpen: Boolean = false)"),
            Row("S12", PROCESSOR, "isOpen", members = "@Access @field:WO var isOpen: Boolean = false"),
            Row(
                "S13",
                PROCESSOR,
                "pin",
                members = "@Access @get:J.JsonIgnore @set:J.JsonIgnore @set:WO var pin: String = \"\""
            ),
            Row("S14", PROCESSOR, "pin", supertypes = "(@param:WO @Access internal val pin: String = \"\")"),
        )

        /** The rest of [marked]. */
        private fun marked2() = listOf(
            Row("S15", PROCESSOR, "pin", members = "@Access @get:WO internal val pin: String get() = department"),
            Row(
                "S16",
                PROCESSOR,
                "pin",
                members = "@JvmField @Access @field:J.JsonIgnore @field:WO val pin: String = \"\""
            ),
            Row("S17", PROCESSOR, "pin", members = "@Access @field:WO lateinit var pin: String"),
            Row("S20", PROCESSOR, "isSealed", "function isSealed", "@Access @WO fun isSealed(): Boolean = true"),
            Row("S21", PROCESSOR, "code", "function secret", "@Access(\"code\") @WO fun secret(): String = department"),
            Row(
                "S22",
                PROCESSOR,
                "pin",
                members = "@Access @get:J.JsonIgnore @get:WO val pin: String get() = department"
            ),
            Row("S41", PROCESSOR, "pin", members = "@Access @get:WO val pin: String = \"x\""),
            Row(
                "S42",
                PROCESSOR,
                "secret",
                "function secret",
                "@Access @JvmSynthetic @JsonProperty(\"secret\", access = JsonProperty.Access.WRITE_ONLY) " +
                    "fun secret(): String = department",
            ),
            Row("S56", PROCESSOR, "pin", members = "@Access @J.JsonIgnore @field:WO var pin: String = \"\""),
            Row("S58", PROCESSOR, "pin", members = "@Access @get:JvmSynthetic @get:WO var pin: String = \"\""),
            Row("S59", PROCESSOR, "pin", members = "@Access @get:JvmSynthetic @field:WO var pin: String = \"\""),
            Row("S62", PROCESSOR, "isNamed", members = "@Access @field:WO var isNamed: String = \"\""),
        )

        /** Marks in a bundle, beside a creator, under a `@JvmName`, on a setter, and a getter's field's. */
        private fun bundledAndRenamed() = listOf(
            Row(
                "S18",
                PROCESSOR,
                "pin",
                members = "@Access @get:GetSecret val pin: String get() = department",
                extra = BUNDLE
            ),
            Row(
                "S19",
                PROCESSOR,
                "secret",
                "function secret",
                "@Access @GetSecret fun secret(): String = department",
                extra = BUNDLE
            ),
            Row(
                "S23",
                PROCESSOR,
                "pin",
                members = "@Access @set:WO var pin: String get() = department; set(value) { department = value }",
            ),
            Row(
                "S24",
                PROCESSOR,
                "region",
                supertypes = "(@Access @param:WO val region: String = \"\", val shelf: Int = 0)",
                members = "@J.JsonCreator constructor(@JsonProperty(\"region\") region: String) : this(region, 0)",
            ),
            Row(
                "S33",
                PROCESSOR,
                "pin",
                members = "@Access @get:JvmName(\"fetchPin\") @get:WO val pin: String get() = department"
            ),
        )

        /** The rest of [bundledAndRenamed]. */
        private fun bundledAndRenamed2() = listOf(
            Row(
                "S57",
                PROCESSOR,
                "pin",
                supertypes = "(@param:WO @field:Hide @Access val pin: String = \"\")",
                extra = "@J.JacksonAnnotationsInside @J.JsonIgnore @Target(AnnotationTarget.FIELD, " +
                    "AnnotationTarget.ANNOTATION_CLASS) annotation class Hide",
            ),
            Row(
                "S70",
                PROCESSOR,
                "xCoord",
                members = "@Access @set:WO var xCoord: String get() = department; set(value) { department = value }",
            ),
            Row(
                "S70b",
                PROCESSOR,
                "eTag",
                members = "@Access @set:WO var eTag: String get() = department; set(value) { department = value }",
            ),
            Row(
                "S71",
                PROCESSOR,
                "xCoord",
                supertypes = "(@param:WO xCoord: String = \"\")",
                members = "@Access val xCoord: String get() = department",
            ),
            // The compiler's rows of a function returning a write-only field's value, which Jackson makes no getter of:
            // `gettable`, which the processor takes as the getter of `table`, and a synthetic `getVault`.
            Row(
                "gettable",
                PROCESSOR,
                "gettable",
                "function gettable",
                "@field:WO private var table: String = \"\"\n@Access fun gettable(): String = table",
            ),
            Row(
                "synthetic getVault",
                PROCESSOR,
                "getVault",
                "function getVault",
                "@field:WO private var vault: String = \"\"\n@Access @JvmSynthetic fun getVault(): String = vault",
            ),
        )

        /** Marks on what the member overrides: an interface's, an abstract or open class's, generic or of a value class. */
        private fun overridden() = listOf(
            Row(
                "S07",
                PROCESSOR,
                "key",
                supertypes = " : Owned<DeptId>",
                members = "@Access override val key: DeptId get() = DeptId(department)",
                extra = "$DEPT_ID\ninterface Owned<T> { @get:WO val key: T }",
            ),
            Row(
                "S08",
                PROCESSOR,
                "key",
                supertypes = " : Owned<String>",
                members = "@Access override val key: String get() = department",
                extra = "interface Owned<T> { @get:WO val key: T }",
            ),
            Row(
                "S30",
                PROCESSOR,
                "pin",
                supertypes = " : Ignoring()",
                members = "@Access @field:WO var pin: String = \"\"",
                extra = "@J.JsonIgnoreProperties(value = [\"pin\"]) abstract class Ignoring",
            ),
            Row(
                "S32",
                PROCESSOR,
                "secret",
                "function secret",
                supertypes = " : Secretive",
                extra = "interface Secretive { @Access @WO fun secret(): String = \"s\" }",
            ),
            Row(
                "S35",
                PROCESSOR,
                "pin",
                supertypes = " : Based()",
                members = "@Access override val pin: String get() = department",
                extra = "abstract class Based { @field:WO open val pin: String = \"b\" }",
            ),
            Row(
                "S39",
                PROCESSOR,
                "pin",
                supertypes = "(@param:WO @Access val pin: String = \"\") : Hidden()",
                extra = "@J.JsonAutoDetect(getterVisibility = J.JsonAutoDetect.Visibility.NONE, fieldVisibility = " +
                    "J.JsonAutoDetect.Visibility.NONE) abstract class Hidden",
            ),
        )

        /** The rest of [overridden]. */
        private fun overridden2() = listOf(
            Row(
                "S43",
                PROCESSOR,
                "pin",
                supertypes = " : Pinned",
                members = "@Access @get:JvmSynthetic override val pin: String get() = department",
                extra = "interface Pinned { @get:WO val pin: String }",
            ),
            Row(
                "S44",
                PROCESSOR,
                "code",
                "function code",
                supertypes = " : Coding",
                members = "@Access @JvmSynthetic override fun code(): String = department",
                extra = "interface Coding { @WO fun code(): String }",
            ),
            Row(
                "S52",
                PROCESSOR,
                "code",
                "function code",
                supertypes = " : Coding<DeptId>",
                members = "@Access override fun code(): DeptId = DeptId(department)",
                extra = "$DEPT_ID\ninterface Coding<T> { @WO fun code(): T }",
            ),
            Row(
                "S53",
                PROCESSOR,
                "key",
                supertypes = " : Owned",
                members = "@Access override val key: DeptId get() = DeptId(department)",
                extra = "$DEPT_ID\ninterface Owned { @get:WO val key: DeptId }",
            ),
            Row(
                "S54",
                PROCESSOR,
                "key",
                supertypes = " : Owned<DeptId>()",
                members = "@Access override val key: DeptId get() = DeptId(department)",
                extra = "$DEPT_ID\nabstract class Owned<T> { @get:WO abstract val key: T }",
            ),
            Row(
                "S55",
                PROCESSOR,
                "key",
                supertypes = "(@Access override val key: DeptId = DeptId(\"\")) : Owned<DeptId>",
                extra = "$DEPT_ID\ninterface Owned<T> { @get:WO val key: T }",
            ),
        )

        /** What no mark on the member shows, which the generation refuses: Wow's JSON reads a property of it, writes none. */
        private fun generated() = listOf(
            Row(
                "S10",
                ATTRIBUTE,
                "vaultCode",
                property = "vault",
                members = "@field:WO private var vault: String = \"\"\n" +
                    "@Access val vaultCode: String @JvmName(\"getVault\") get() = vault",
            ),
            Row(
                "S26",
                ATTRIBUTE,
                "vaultValue",
                "function vaultValue",
                property = "vault",
                members = "@field:WO private var vault: String = \"\"\n" +
                    "@Access @JvmName(\"getVault\") fun vaultValue(): String = vault",
            ),
            Row(
                "S36",
                ATTRIBUTE,
                "getTag",
                "function getTag",
                property = "tag",
                members = "private var tagValue: String = \"\"\n@Access fun getTag(): String = tagValue\n" +
                    "@WO fun setTag(value: String) { tagValue = value }",
            ),
            Row(
                "S45",
                ATTRIBUTE,
                "pin",
                property = "hidden",
                members = "@field:WO private var hidden: String = \"\"\n" +
                    "@Access val pin: String @JvmName(\"getHidden\") get() = hidden",
            ),
            Row(
                "S46",
                MARKS,
                "pin",
                property = "pinValue",
                members = "@field:WO private var pinValue: String = \"\"\n" +
                    "@Access @get:JsonProperty(\"pinValue\") val pin: String get() = pinValue",
            ),
        )

        /** What both take, Wow's JSON writing each, and what the query fields' check stops. */
        private fun accepted() = listOf(
            Row(
                "S07c",
                BUILDS,
                "key",
                supertypes = " : Owned<DeptId>",
                members = "@Access override val key: DeptId get() = DeptId(department)",
                extra = "$DEPT_ID\ninterface Owned<T> { val key: T }",
            ),
            Row(
                "S09",
                BUILDS,
                "key",
                supertypes = " : Vault",
                members = "@Access @get:JsonProperty(\"key\") override val key: String get() = department",
                extra = "interface Vault { @get:WO val key: String }",
            ),
            Row(
                "S25",
                BUILDS,
                "getOpen",
                "function getOpen",
                "@field:WO private val isOpen: Boolean = true\n@Access fun getOpen(): Boolean = isOpen",
            ),
            Row(
                "S27",
                BUILDS,
                "code",
                supertypes = " : Coded()",
                members = "val code: String = \"x\"",
                extra = "abstract class Coded { @Access private val code: String = \"c\"; fun c() = code }",
            ),
            Row(
                "S28",
                BUILDS,
                "code",
                supertypes = " : Coded()",
                members = "fun code(): String = \"x\"",
                extra = "abstract class Coded { @Access private fun code(): String = \"c\"; fun c() = code() }",
            ),
            Row(
                "S52c",
                BUILDS,
                "code",
                "function code",
                supertypes = " : Coding<DeptId>",
                members = "@Access override fun code(): DeptId = DeptId(department)",
                extra = "$DEPT_ID\ninterface Coding<T> { fun code(): T }",
            ),
            Row("S60", BUILDS, "isNamed", supertypes = "(@Access val isNamed: String = \"n\")"),
            Row("S61", BUILDS, "isNamed", members = "@Access val isNamed: String get() = department"),
            Row("S63", BUILDS, "url", supertypes = "(@Access(\"url\") val URL: String = \"u\")"),
        )

        /** The rest of [accepted]. */
        private fun accepted2() = listOf(
            Row("S64", BUILDS, "url", members = "@Access(\"url\") var URL: String = \"u\""),
            Row("S65", BUILDS, "xCoord", supertypes = "(@Access val xCoord: String = \"x\")"),
            Row("S66", BUILDS, "xCoord", members = "@Access var xCoord: String = \"x\""),
            Row("S67", BUILDS, "eTag", members = "@Access val eTag: String = \"e\""),
            // The processor's query constant of a computed `xCoord` is `xCoord`, which the schema holds as `XCoord`.
            Row(
                "S68",
                QUERY_FIELDS,
                "xCoord",
                property = "STATE__X_COORD",
                members = "@Access val xCoord: String get() = department"
            ),
            Row("S69", BUILDS, "getXCode", "function getXCode", "@Access fun getXCode(): String = department"),
            Row(
                "S70c",
                QUERY_FIELDS,
                "xCoord",
                property = "STATE__X_COORD",
                members = "@Access var xCoord: String get() = department; set(value) { department = value }",
            ),
            Row(
                "ignored",
                BUILDS,
                "orgPath",
                members = "@Access @get:J.JsonIgnore val orgPath: String get() = department"
            ),
            Row("plain function", BUILDS, "orgPath", "function orgPath", "@Access fun orgPath(): String = department"),
        )

        /** Supertypes from a library, whose marks the processor reads from its classes. */
        private fun library() = listOf(
            Row(
                "library field",
                PROCESSOR,
                "region",
                supertypes = " : lib.Shelf()",
                library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
                    "import me.ahoo.wow.api.annotation.Access\n" +
                    "abstract class Shelf { @Access @field:WO var region: String = \"\" }",
            ),
            Row(
                "library default getter",
                PROCESSOR,
                "label",
                supertypes = " : lib.Labelled",
                library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
                    "import me.ahoo.wow.api.annotation.Access\n" +
                    "interface Labelled { @Access @get:WO val label: String get() = \"l\" }",
            ),
            Row(
                "library getter overridden",
                PROCESSOR,
                "key",
                supertypes = " : lib.Owned",
                members = "@Access override val key: String get() = department",
                library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
                    "interface Owned { @get:WO val key: String }",
            ),
            Row(
                "library function overridden",
                PROCESSOR,
                "code",
                "function code",
                supertypes = " : lib.Coding",
                members = "@Access override fun code(): String = department",
                library = "package lib\nimport com.fasterxml.jackson.annotation.JsonProperty\n" +
                    "interface Coding { @WO fun code(): String }",
            ),
        )

        private const val BUNDLE = "@J.JacksonAnnotationsInside @WO @Target(AnnotationTarget.PROPERTY_GETTER, " +
            "AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS) annotation class GetSecret"
    }
}

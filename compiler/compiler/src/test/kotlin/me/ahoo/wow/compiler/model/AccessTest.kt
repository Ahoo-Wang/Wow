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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AccessAttributeManifest.Type
import me.ahoo.wow.manifest.AccessAttributeName
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/** `@Access`: the access attributes the model processor finds on a state, checks, generates and writes. */
@OptIn(ExperimentalCompilerApi::class)
class AccessTest {
    /** Runs the generated model: the access attributes of a document drafted for sales, shared with bob. */
    private fun scenario(): SourceFile = SourceFile.kotlin(
        "DocumentScenario.kt",
        """
        @file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

        package sample

        import kotlinx.coroutines.runBlocking
        import me.ahoo.wow.api.decide.Command
        import me.ahoo.wow.kernel.CommandOutcome
        import me.ahoo.wow.kernel.Kernel
        import me.ahoo.wow.kernel.memory.InMemoryEventLog

        fun access(): Map<String, Any?> = runBlocking {
            val model = documentModel("office")
            val ref = model.type.ref("tenant", "d-1")
            val outcome = Kernel(InMemoryEventLog()).execute(model, Command("c", "r", ref, Draft("sales", setOf("bob"))))
            model.accessOf((outcome as CommandOutcome.Committed).state as DocumentState)
        }
        """.trimIndent(),
    )

    @Test
    fun `the access attributes are generated, derived by the model and written into the Manifest`() {
        val compiled = compiled(
            document(
                """
                @Access val departmentName: String get() = department
                @Access("shared") fun shares(): Set<String> = sharedWith
                @Access("org") val path: String? get() = orgPath
                @Access val clearance: Level get() = level
                @Access val pages: Int get() = 3
                @Access val words: Long get() = 7L
                @Access val published: Boolean get() = false
                @Access val reviewers: List<Level> get() = listOf(level)
                """.trimIndent(),
            ),
            scenario(),
        )
        compiled.result.classLoader.loadClass("sample.DocumentScenarioKt").getMethod("access").invoke(null)
            .assert().isEqualTo(
                mapOf(
                    "departmentName" to "sales",
                    "org" to null,
                    "clearance" to compiled.result.classLoader.loadClass("sample.Level").enumConstants[1],
                    "pages" to 3,
                    "words" to 7L,
                    "published" to false,
                    "reviewers" to setOf(compiled.result.classLoader.loadClass("sample.Level").enumConstants[1]),
                    "shared" to setOf("bob"),
                ),
            )
        val model = compiled.source("DocumentModel.kt")
        model.assert()
            .contains("access(sample.DocumentStateAccess.DEPARTMENT_NAME) { state -> state.departmentName }")
            .contains("access(sample.DocumentStateAccess.SHARED) { state -> state.shares() }")
            .contains("access(sample.DocumentStateAccess.ORG) { state -> state.path }")
        assertReferences(compiled.source("DocumentStateAccess.kt"))
        compiled.fragment().contexts.single().aggregates.single().access.assert().containsExactly(
            AccessAttributeManifest("departmentName", Type.STRING),
            AccessAttributeManifest("org", Type.STRING),
            AccessAttributeManifest("clearance", Type.STRING),
            AccessAttributeManifest("pages", Type.INTEGER),
            AccessAttributeManifest("words", Type.INTEGER),
            AccessAttributeManifest("published", Type.BOOLEAN),
            AccessAttributeManifest("reviewers", Type.STRING, multiple = true),
            AccessAttributeManifest("shared", Type.STRING, multiple = true),
        )
    }

    /** The references of the attributes, typed by the state, in `<State>Access`. */
    private fun assertReferences(references: String) {
        val attribute = "me.ahoo.wow.api.access.AccessAttribute"
        references.assert()
            .contains(
                "public object DocumentStateAccess : me.ahoo.wow.api.access.AccessAttributes<sample.DocumentState>() {"
            )
            .contains(
                "public val DEPARTMENT_NAME: $attribute.Single<sample.DocumentState, kotlin.String> = " +
                    "$attribute.single(\"departmentName\", kotlin.String::class.javaObjectType)",
            )
            .contains(
                "public val SHARED: $attribute.Multiple<sample.DocumentState, kotlin.String> = " +
                    "$attribute.multiple(\"shared\", kotlin.String::class.javaObjectType)",
            )
            .contains("public val CLEARANCE: $attribute.Single<sample.DocumentState, sample.Level>")
            .contains("public val PAGES: $attribute.Single<sample.DocumentState, kotlin.Int>")
    }

    @Test
    fun `a state without access attributes generates no reference object, no call and no Manifest section`() {
        val compiled = compiled(document(""))
        compiled.source("DocumentModel.kt").assert().doesNotContain("access(")
        compiled.compilation.workingDir.walkTopDown().none { it.name == "DocumentStateAccess.kt" }.assert().isTrue()
        compiled.fragment().contexts.single().aggregates.single().access.assert().isEmpty()
    }

    @Test
    fun `the references of an internal state, or of an internal enum's values, are internal`() {
        val compiled = compiled(
            document(
                """
                @Access internal val tier: Tier get() = Tier.GOLD
                @Access internal val code: Code get() = Code(department)
                @Access internal val rank: Rank get() = Rank(Tier.GOLD)
                """.trimIndent(),
                extra = """
                internal enum class Tier { GOLD }
                @JvmInline internal value class Code(val value: String)
                @JvmInline value class Rank internal constructor(internal val tier: Tier)
                """.trimIndent(),
            ),
        )
        val single = "me.ahoo.wow.api.access.AccessAttribute.Single<sample.DocumentState"
        compiled.source("DocumentStateAccess.kt").assert()
            .contains("internal object DocumentStateAccess")
            .contains("internal val TIER: $single, sample.Tier>")
            // An internal value class, and a value class of an internal enum: each internal.
            .contains("internal val CODE: $single, kotlin.String>")
            .contains("internal val RANK: $single, sample.Tier>")
    }

    @Test
    fun `an access attribute of another type is a compile error`() {
        listOf(
            "Double" to "1.0",
            "java.math.BigDecimal" to "java.math.BigDecimal.ONE",
            "Map<String, String>" to "mapOf()",
            "Set<String>?" to "null",
            "List<String?>" to "listOf()",
            "List<List<String>>" to "listOf()",
            "List<*>" to "listOf<String>()",
            "Array<String>" to "arrayOf()",
            "Any" to "\"\"",
        ).forEach { (type, value) ->
            failing("@Access val wrong: $type get() = $value").assert()
                .contains("@Access property wrong returns")
                .contains(
                    "not a String, Int, Long, Boolean or enum, a value class wrapping one, or a List, Set or Collection"
                )
        }
    }

    @Test
    fun `a nullable single value is an attribute that may be absent`() {
        compiled(document("@Access val maybe: Level? get() = null")).fragment().contexts.single().aggregates.single()
            .access.assert().containsExactly(AccessAttributeManifest("maybe", Type.STRING))
    }

    @Test
    fun `a value class wrapping an allowed value is published as the value it wraps`() {
        val compiled = compiled(
            document(
                """
                @Access val departmentId: DepartmentId get() = DepartmentId(department)
                @Access val reviewer: DepartmentId? get() = null
                @Access val readers: Set<DepartmentId> get() = sharedWith.map(::DepartmentId).toSet()
                @Access val grade: Grade get() = Grade(level)
                """.trimIndent(),
                extra = """
                @JvmInline value class DepartmentId(val value: String)
                @JvmInline value class Grade(val level: Level)
                """.trimIndent(),
            ),
            scenario(),
        )
        val high = compiled.result.classLoader.loadClass("sample.Level").enumConstants[1]
        compiled.result.classLoader.loadClass("sample.DocumentScenarioKt").getMethod("access").invoke(null)
            .assert().isEqualTo(
                mapOf("departmentId" to "sales", "reviewer" to null, "readers" to setOf("bob"), "grade" to high),
            )
        compiled.source("DocumentModel.kt").assert()
            .contains("access(sample.DocumentStateAccess.DEPARTMENT_ID) { state -> state.departmentId.value }")
            .contains("access(sample.DocumentStateAccess.REVIEWER) { state -> state.reviewer?.value }")
            .contains("access(sample.DocumentStateAccess.READERS) { state -> state.readers.map { it.value } }")
            .contains("access(sample.DocumentStateAccess.GRADE) { state -> state.grade.level }")
        compiled.source("DocumentStateAccess.kt").assert()
            .contains(
                "public val DEPARTMENT_ID: me.ahoo.wow.api.access.AccessAttribute.Single<sample.DocumentState, kotlin.String>"
            )
            .contains(
                "public val READERS: me.ahoo.wow.api.access.AccessAttribute.Multiple<sample.DocumentState, kotlin.String>"
            )
            .contains(
                "public val GRADE: me.ahoo.wow.api.access.AccessAttribute.Single<sample.DocumentState, sample.Level>"
            )
        compiled.fragment().contexts.single().aggregates.single().access.assert().containsExactly(
            AccessAttributeManifest("departmentId", Type.STRING),
            AccessAttributeManifest("reviewer", Type.STRING),
            AccessAttributeManifest("readers", Type.STRING, multiple = true),
            AccessAttributeManifest("grade", Type.STRING),
        )
    }

    @Test
    fun `a value class of a library's class path is unwrapped too`() {
        val library = compileLibrary(
            SourceFile.kotlin(
                "Ids.kt",
                """
                package sample.ids

                @JvmInline value class TeamId(val value: Long)
                """.trimIndent(),
            ),
        )
        val (compilation, result) = compileModelAgainst(
            "generate",
            listOf(library),
            document("@Access val team: sample.ids.TeamId get() = sample.ids.TeamId(7)"),
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        Compiled(compilation, result).source("DocumentModel.kt").assert()
            .contains("access(sample.DocumentStateAccess.TEAM) { state -> state.team.value }")
    }

    @Test
    fun `a value class wrapping anything else, or hiding what it wraps, is a compile error`() {
        mapOf(
            "@JvmInline value class Amount(val value: Double)" to "Amount",
            "@JvmInline value class Secret(private val value: String)" to "Secret",
            "@JvmInline value class Maybe(val value: String?)" to "Maybe",
            "@JvmInline value class Nested(val value: Inner)\n@JvmInline value class Inner(val value: String)" to "Nested",
        ).forEach { (declaration, type) ->
            failing("@Access val wrong: $type get() = TODO()", extra = declaration).assert()
                .contains("@Access property wrong returns $type, not")
        }
    }

    @Test
    fun `an access attribute that is or derives from a @Sensitive value is a compile error (D485)`() {
        val sensitive = "me.ahoo.wow.api.query.annotation.Sensitive"
        val level = "me.ahoo.wow.api.query.annotation.SensitivityLevel"
        val fix = "an access attribute is answered raw on every read and published stream, and queries compare and " +
            "group it, so it holds no sensitive value: remove @Access, or derive the attribute from a value that " +
            "is not sensitive"
        val types = """
            @JvmInline @$sensitive($level.DISPLAY) value class Phone(val value: String)
            @JvmInline value class Card(@get:$sensitive($level.CONFIDENTIAL) val value: String)
            @$sensitive($level.DISPLAY) @Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
            annotation class Personal
            interface Contact { @get:$sensitive($level.DISPLAY) val mobile: String }
        """.trimIndent()
        mapOf(
            "@Access @field:$sensitive($level.CONFIDENTIAL) var region: String = \"\"" to
                "@Access property region is @Sensitive: $fix",
            "@Access @get:$sensitive($level.DISPLAY) val phone: String get() = department" to
                "@Access property phone is @Sensitive: $fix",
            "@Access @get:Personal val owner: String get() = department" to
                "@Access property owner is @Sensitive: $fix",
            "@Access override val mobile: String get() = department" to
                "@Access property mobile overrides Contact.mobile, which is @Sensitive: $fix",
            "@Access val contact: Phone get() = Phone(department)" to
                "@Access property contact returns Phone, whose values are @Sensitive (Phone): $fix",
            "@Access val contacts: List<Phone> get() = listOf()" to
                "@Access property contacts returns List<Phone>, whose values are @Sensitive (Phone): $fix",
            "@Access val card: Card get() = Card(department)" to
                "@Access property card returns Card, whose values are @Sensitive (Card.value): $fix",
            "@Access fun phoneOf(): Phone = Phone(department)" to
                "@Access function phoneOf returns Phone, whose values are @Sensitive (Phone): $fix",
            "@field:$sensitive($level.DISPLAY) private var cell: String = \"\"\n@Access fun getCell(): String = cell" to
                "@Access function getCell is the getter of DocumentState.cell, which is @Sensitive: $fix",
        ).forEach { (member, problem) ->
            val members = if ("mobile" in member) "$member\n" else "$member\noverride val mobile: String = \"\""
            failing(members, extra = types, supertypes = " : Contact").assert().contains(problem)
        }
        // An attribute beside a sensitive field, of a value that is not, is one.
        val compiled = compiled(
            document(
                "@field:$sensitive($level.CONFIDENTIAL) var phone: String = \"\"\n" +
                    "@Access val team: String get() = department",
            ),
        )
        compiled.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("team")
    }

    @Test
    fun `an access attribute of a @Sensitive enum, its values written by a @JsonValue member, is a compile error`() {
        val sensitive = "me.ahoo.wow.api.query.annotation.Sensitive"
        val level = "me.ahoo.wow.api.query.annotation.SensitivityLevel"
        // A value type, serialized as a string by its @JsonValue member: what @Sensitive on a class takes.
        val grade = "@$sensitive($level.DISPLAY)\n" +
            "enum class Grade(@get:com.fasterxml.jackson.annotation.JsonValue val code: String) { TOP(\"t\") }"
        listOf(
            "@Access val grade: Grade get() = Grade.TOP" to "@Access property grade returns Grade",
            "@Access fun grades(): Set<Grade> = setOf(Grade.TOP)" to "@Access function grades returns Set<Grade>",
        ).forEach { (member, where) ->
            failing(member, extra = grade).assert()
                .contains("$where, whose values are @Sensitive (Grade): $SENSITIVE_FIX")
        }
    }

    @Test
    fun `a Java access method that is, overrides or gets a member marked @Sensitive or write-only is a compile error`() {
        // A Java supertype of the state: its getters carry @Sensitive as Java's METHOD target allows, and a getter
        // Jackson joins to a field takes the marks of the field and of its setter.
        val contactable = SourceFile.java(
            "Contactable.java",
            """
            package sample;

            import com.fasterxml.jackson.annotation.JsonProperty;
            import me.ahoo.wow.api.annotation.Access;
            import me.ahoo.wow.api.query.annotation.Sensitive;
            import me.ahoo.wow.api.query.annotation.SensitivityLevel;

            public abstract class Contactable {
                @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private String code = "";
                @Sensitive(level = SensitivityLevel.DISPLAY) private String mobile = "";
                private String token = "";
                @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private boolean open;
                @Access public boolean isOpen() { return open; }
                @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private String named = "";
                @Access public String isNamed() { return named; }
                @Access public String getCode() { return code; }
                @Access public String getMobile() { return mobile; }
                @Access public String getToken() { return token; }
                @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) public void setToken(String token) { this.token = token; }

                @Access
                @Sensitive(level = SensitivityLevel.DISPLAY)
                public String phone() {
                    return "";
                }

                @Access
                @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                public abstract String pin();
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel(
            "generate",
            document("override fun pin(): String = department", supertypes = " : Contactable()"),
            contactable,
        )
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("@Access function phone is @Sensitive: $SENSITIVE_FIX")
            .contains("@Access function pin overrides Contactable.pin, which is @Sensitive: $SENSITIVE_FIX")
            .contains(
                "@Access function getMobile is the getter of Contactable.mobile, which is @Sensitive: $SENSITIVE_FIX"
            )
            .contains(
                "@Access function getCode is the getter of Contactable.code, which is write-only: $WRITE_ONLY_FIX"
            )
            .contains(
                "@Access function getToken is the getter of Contactable.token, which is write-only: $WRITE_ONLY_FIX"
            )
            .contains("@Access function isOpen is the getter of Contactable.open, which is write-only: $WRITE_ONLY_FIX")
            // Jackson takes an `is` function as a getter only when it returns a boolean.
            .doesNotContain("@Access function isNamed")
    }

    @Test
    fun `a misplaced or impure access member is a compile error`() {
        mapOf(
            "@Access fun withParameter(prefix: String): String = prefix" to
                "@Access function withParameter takes parameters: it reads the state only",
            "@Access suspend fun later(): String = department" to
                "@Access function later suspends: deriving an access attribute does no I/O",
            "@Access @Blocking fun blocking(): String = department" to
                "@Access function blocking is annotated @Blocking: deriving an access attribute does no I/O",
            "@Access private fun hidden(): String = department" to "@Access function hidden is private",
            "@Access private val secret: String get() = department" to "@Access property secret is private",
            // The generated model reads it from outside the state (#6833).
            "@Access protected val guarded: String get() = department" to "@Access property guarded is protected",
            "@Access protected fun shielded(): String = department" to "@Access function shielded is protected",
            "@Access val Int.extended: String get() = toString()" to "@Access property extended is an extension",
            "@Access fun String.extension(): String = this" to "@Access function extension is an extension",
        ).forEach { (member, problem) -> failing(member).assert().contains(problem) }
    }

    @Test
    fun `a name that is not lower camel case, built in or taken twice is a compile error`() {
        failing("@Access(\"org_path\") val path: String get() = department").assert()
            .contains(
                "@Access property path: access attribute name \"org_path\" is not valid: an access attribute's name is lower camel case"
            )
        failing("@Access(\"${"x".repeat(41)}\") val long: String get() = department").assert()
            .contains("of at most 40 characters")
        failing("@Access(\"owner\") val creator: String get() = department").assert()
            .contains("@Access property creator: access attribute name \"owner\" is a built-in attribute's")
        failing(
            """
            @Access val orgPath2: String get() = department
            @Access("orgpath2") fun other(): String = department
            """.trimIndent(),
        ).assert().contains("declares the access attributes orgPath2, orgpath2, whose names differ only in case")
    }

    @Test
    fun `an access policy takes the references of its own state, and the built-ins of every state`() {
        fun policies(extra: String) = SourceFile.kotlin(
            "Policies.kt",
            """
            package sample

            import me.ahoo.wow.api.access.AccessAttribute
            import me.ahoo.wow.api.access.accessPolicy

            class NoteState

            val documentAccess = accessPolicy<DocumentState> {
                readWrite { caller -> DocumentStateAccess.DEPARTMENT_NAME eq caller.claim("department") }
            }
            val noteAccess = accessPolicy<NoteState> { readWrite { caller -> AccessAttribute.OWNER eq caller.subject } }
            $extra
            """.trimIndent(),
        )
        val state = document("@Access val departmentName: String get() = department")
        compiled(state, policies(""))
        val wrong = "val wrong = accessPolicy<NoteState> { readWrite { DocumentStateAccess.DEPARTMENT_NAME eq \"x\" } }"
        val (_, result) = compileModel("generate", state, policies(wrong))
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("Policies.kt")
    }

    @Test
    fun `the Manifest's built-in names are the programming model's`() {
        AccessAttributeName.BUILT_IN.assert().isEqualTo(AccessAttribute.BUILT_IN)
    }

    @Test
    fun `Access on the aggregate root rather than its state is a compile error`() {
        failing("", root = "@Access val rootDepartment: String get() = \"\"").assert().contains(
            "aggregate root Document's field rootDepartment is annotated @Access, which only a member of an " +
                "aggregate's state takes",
        )
    }

    @Test
    fun `a value class from another module whose wrapped property is internal, such as UInt, is a compile error (#7861)`() {
        listOf("UInt" to "1u", "ULong" to "1uL").forEach { (type, value) ->
            failing("@Access val count: $type get() = $value").assert()
                .contains("@Access property count returns $type, not")
        }
        val library = compileLibrary(
            SourceFile.kotlin(
                "HiddenIds.kt",
                """
                package sample.ids

                @JvmInline value class HiddenId internal constructor(internal val value: String) {
                    companion object {
                        fun of(value: String): HiddenId = HiddenId(value)
                    }
                }
                """.trimIndent(),
            ),
        )
        val (_, result) = compileModelAgainst(
            "generate",
            listOf(library),
            document("@Access val hidden: sample.ids.HiddenId get() = sample.ids.HiddenId.of(department)"),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("@Access property hidden returns HiddenId, not")
        failing(
            "@Access val mode: Mode get() = Mode.A",
            extra = "open class BaseState { protected enum class Mode { A } }",
            supertypes = " : BaseState()",
        ).assert().contains("@Access property mode returns Mode, not")
    }
}

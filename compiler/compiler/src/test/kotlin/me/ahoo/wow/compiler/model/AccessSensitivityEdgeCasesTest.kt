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

/**
 * Edge-case behavioral tests for `@JsonValue` sensitivity resolution and multi-interface override matching (#7554).
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessSensitivityEdgeCasesTest {
    @Test
    fun `an enum @JsonValue returning a value class, plain class, generic or cycle resolves sensitivity accurately`() {
        mapOf(
            "@Access val a: SensitiveValuePropEnum get() = SensitiveValuePropEnum.TOP" to "FieldSensitiveCode.value",
            "@Access val a: LegacyInlineEnum get() = LegacyInlineEnum.TOP" to "LegacyInlineCode.value",
        ).forEach { (member, expectedCause) ->
            failing(member, extra = VALUE_AND_CYCLE_DECLARATIONS).assert()
                .contains("whose values are @Sensitive ($expectedCause): $SENSITIVE_FIX")
        }

        val allowed = compiled(
            document(
                """
                @Access val plainValue: PlainValueClassEnum get() = PlainValueClassEnum.TOP
                @Access val plainClass: PlainClassEnum get() = PlainClassEnum.TOP
                @Access val genericBox: GenericBoxEnum get() = GenericBoxEnum.TOP
                @Access val selfRef: SelfRefEnum get() = SelfRefEnum.TOP
                @Access val cyclic: CyclicHolderEnum get() = CyclicHolderEnum.TOP
                """.trimIndent(),
                extra = VALUE_AND_CYCLE_DECLARATIONS,
            ),
        )
        allowed.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("plainValue", "plainClass", "genericBox", "selfRef", "cyclic")
    }

    @Test
    fun `an enum @JsonValue unwraps arrays, collections, maps, custom subtypes, star projections and cycles`() {
        listOf(
            "@Access val a: ArrayPhoneEnum get() = ArrayPhoneEnum.TOP",
            "@Access val a: ListPhoneEnum get() = ListPhoneEnum.TOP",
            "@Access val a: MapPhoneEnum get() = MapPhoneEnum.TOP",
            "@Access val a: NestedContainerEnum get() = NestedContainerEnum.TOP",
            "@Access val a: KotlinCollectionEnum get() = KotlinCollectionEnum.TOP",
            "@Access val a: KotlinMapEnum get() = KotlinMapEnum.TOP",
        ).forEach { member ->
            failing(member, extra = CONTAINER_DECLARATIONS).assert()
                .contains("whose values are @Sensitive (Phone): $SENSITIVE_FIX")
        }

        val allowed = compiled(
            document(
                """
                @Access val selfCollection: SelfCollectionEnum get() = SelfCollectionEnum.TOP
                @Access val starList: StarListEnum get() = StarListEnum.TOP
                @Access val starMap: StarMapEnum get() = StarMapEnum.TOP
                @Access val plainList: PlainListEnum get() = PlainListEnum.TOP
                """.trimIndent(),
                extra = CONTAINER_DECLARATIONS,
            ),
        )
        allowed.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("selfCollection", "starList", "starMap", "plainList")
    }

    @Test
    fun `interface @JsonValue functions, Java implementations, @JsonValue(false) and getter naming match Jackson`() {
        val javaImpl = JAVA_VALUED_TYPES
        mapOf(
            "@Access val a: ImplFuncValued get() = ImplFuncValued.TOP" to "ImplFuncValued.code",
            "@Access val a: DefaultImplFuncValued get() = DefaultImplFuncValued.TOP" to "DefaultImplFuncValued.code",
            "@Access val a: ImplJavaFieldValued get() = ImplJavaFieldValued.TOP" to "ImplJavaFieldValued.CODE",
            "@Access val a: KotlinPropMatchingJavaFunc get() = KotlinPropMatchingJavaFunc.TOP" to
                "KotlinPropMatchingJavaFunc.code",
            "@Access val a: KotlinPhoneFuncEnum get() = KotlinPhoneFuncEnum.TOP" to "Phone",
            "@Access val a: JavaValuedTypes.JavaImplKotlinValued get() = JavaValuedTypes.JavaImplKotlinValued.TOP" to
                "JavaImplKotlinValued.getCode",
            "@Access val a: IsPrefixEnum get() = IsPrefixEnum.TOP" to "IsPrefixEnum.isSecret",
            "@Access val a: IsExactEnum get() = IsExactEnum.TOP" to "IsExactEnum.is",
            "@Access val a: IsUnicodeEnum get() = IsUnicodeEnum.TOP" to "IsUnicodeEnum.isÄ",
            "@Access val a: IssuePrefixEnum get() = IssuePrefixEnum.TOP" to "IssuePrefixEnum.issue",
            "@Access val a: UpperPropEnum get() = UpperPropEnum.TOP" to "UpperPropEnum.Code",
            "@Access val a: WithExtMembers get() = WithExtMembers.TOP" to "WithExtMembers.code",
            "@Access val a: DiamondValuedEnum get() = DiamondValuedEnum.TOP" to "DiamondValuedEnum.code",
        ).forEach { (member, expectedCause) ->
            val (_, result) = compileModel(
                "generate",
                document(member, extra = JSON_VALUE_DISPATCH_DECLARATIONS),
                javaImpl,
            )
            result.exitCode.assert().withFailMessage { "$member: ${result.messages}" }
                .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            result.messages.assert().contains("whose values are @Sensitive ($expectedCause): $SENSITIVE_FIX")
        }

        val allowed = compiled(
            document(
                """
                @Access val disabledProp: EnumWithDisabledPropSub get() = EnumWithDisabledPropSub.TOP
                @Access val disabledFunc: EnumWithDisabledFuncSub get() = EnumWithDisabledFuncSub.TOP
                @Access val disabledIfaceFunc: DisabledFuncValued get() = DisabledFuncValued.TOP
                """.trimIndent(),
                extra = JSON_VALUE_DISPATCH_DECLARATIONS,
            ),
            javaImpl,
        )
        allowed.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("disabledProp", "disabledFunc", "disabledIfaceFunc")
    }

    @Test
    fun `override resolution handles diamonds, implicit open overrides, non-open bases and same-module internal`() {
        // Diamond where neither intermediate interface declares mobile.
        failing(
            "@Access override val mobile: String = \"\"",
            extra = OVERRIDE_DECLARATIONS,
            supertypes = " : DiamondLeft, DiamondRight",
        ).assert().contains("@Access property mobile overrides DiamondTop.mobile, which is @Sensitive: $SENSITIVE_FIX")

        // Implicitly open `override` member in an open superclass.
        failing(
            """
            @Access override val mobile: String = ""
            @Access override fun secretCode(): String = ""
            """.trimIndent(),
            extra = OVERRIDE_DECLARATIONS,
            supertypes = " : MidOverride()",
        ).assert()
            .contains("@Access property mobile overrides Contact.mobile, which is @Sensitive: $SENSITIVE_FIX")
            .contains("@Access function secretCode is annotated @Blocking: deriving an access attribute does no I/O")

        // Same-module internal open property and function ARE overridden.
        failing(
            """
            @Access override val mobile: String = ""
            @Access override fun secretCode(): String = ""
            """.trimIndent(),
            extra = OVERRIDE_DECLARATIONS,
            supertypes = " : SameModuleInternalBase()",
        ).assert()
            .contains(
                "@Access property mobile overrides SameModuleInternalBase.mobile, which is @Sensitive: $SENSITIVE_FIX"
            )
            .contains("@Access function secretCode is annotated @Blocking: deriving an access attribute does no I/O")

        // Non-open base class member inherited while implementing an @Access interface.
        val nonOpenInherited = compiled(
            document(
                "",
                extra = OVERRIDE_DECLARATIONS,
                supertypes = " : NonOpenBase(), AccessIface",
            ),
        )
        nonOpenInherited.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("mobile", "secretCode")
    }

    @Test
    fun `private, static, cross-module internal, overloaded and extension supertype members do not taint overrides`() {
        val library = compileLibrary(LIB_INTERNAL_BASE)
        val (_, libResult) = compileModelAgainst(
            "generate",
            listOf(library),
            document(
                """
                @Access override val mobile: String = ""
                @Access override fun secretCode(): String = ""
                """.trimIndent(),
                extra = NON_OVERRIDABLE_DECLARATIONS,
                supertypes = " : lib.LibInternalBase(), PlainMembers, JavaStaticSecret, ExtSecret, OverloadedSecret",
            ),
            JAVA_STATIC_SECRET,
        )
        libResult.exitCode.assert().withFailMessage { libResult.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)

        // Same-library subclass overriding a library internal member DOES inherit its annotations.
        val (_, sameLibResult) = compileModelAgainst(
            "generate",
            listOf(library),
            document("", supertypes = " : lib.LibInternalChild()"),
        )
        sameLibResult.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        sameLibResult.messages.assert()
            .contains("@Access property mobile overrides LibInternalBase.mobile, which is @Sensitive: $SENSITIVE_FIX")
            .contains("@Access function secretCode is annotated @Blocking: deriving an access attribute does no I/O")

        // Private superclass members with the same names are not overridden.
        val privateAllowed = compiled(
            document(
                """
                @Access override val mobile: String = ""
                @Access override fun secretCode(): String = ""
                """.trimIndent(),
                extra = NON_OVERRIDABLE_DECLARATIONS,
                supertypes = " : PrivateSecretBase(), PlainMembers",
            ),
        )
        privateAllowed.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("mobile", "secretCode")

        // Extension property overriding an extension interface alongside a member interface is rejected only as extension.
        val extError = failing(
            """
            override val mobile: String = ""
            @Access override val String.mobile: String get() = this
            """.trimIndent(),
            extra = NON_OVERRIDABLE_DECLARATIONS,
            supertypes = " : PlainPropOnly, ExtPlainProp",
        )
        extError.assert().contains("@Access property mobile is an extension: it is a member of the state")
        extError.assert().doesNotContain("@Sensitive")
    }

    @Test
    fun `parameterized handler override resolves @Blocking through typealias and ignores mismatched overloads`() {
        val aliased = compiled(handlerDocument("AliasedHandlerDoc.kt", "PlainHandler, AliasedBlockingHandler"))
        aliased.source("DocumentModel.kt").assert().contains("decideBlocking<sample.Draft>")

        val nonMatching = compiled(handlerDocument("OtherHandlerDoc.kt", "PlainHandler, OtherOnlyBlockingHandler"))
        nonMatching.source("DocumentModel.kt").assert()
            .contains("decide<sample.Draft>")
            .doesNotContain("decideBlocking<sample.Draft>")
    }

    private fun handlerDocument(fileName: String, supertypes: String): SourceFile = SourceFile.kotlin(
        fileName,
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.Blocking
        import me.ahoo.wow.api.annotation.BoundedContext
        import me.ahoo.wow.api.annotation.CreateAggregate

        @BoundedContext(name = "office")
        object OfficeContext

        @CreateAggregate
        data class Draft(val department: String, val sharedWith: Set<String>)
        data class Drafted(val department: String, val sharedWith: Set<String>)

        typealias DraftAlias = Draft
        data class OtherCommand(val value: String)

        interface PlainHandler {
            fun onCommand(command: Draft): Drafted
        }

        interface AliasedBlockingHandler {
            @Blocking
            fun onCommand(command: OtherCommand): Drafted = Drafted(command.value, emptySet())

            @Blocking
            fun onCommand(command: DraftAlias): Drafted
        }

        interface OtherOnlyBlockingHandler {
            @Blocking
            fun onCommand(command: OtherCommand): Drafted = Drafted(command.value, emptySet())
        }

        @AggregateRoot
        class Document(private val state: DocumentState) : $supertypes {
            override fun onCommand(command: Draft): Drafted = Drafted(command.department, command.sharedWith)
        }

        class DocumentState {
            var department: String = ""
            fun onSourcing(event: Drafted) { department = event.department }
        }
        """.trimIndent(),
    )

    private companion object {
        const val SENSITIVE = "me.ahoo.wow.api.query.annotation.Sensitive"
        const val LEVEL = "me.ahoo.wow.api.query.annotation.SensitivityLevel"
        const val JSON_VALUE = "com.fasterxml.jackson.annotation.JsonValue"

        val JAVA_VALUED_TYPES = SourceFile.java(
            "JavaValuedTypes.java",
            """
            package sample;

            import com.fasterxml.jackson.annotation.JsonValue;
            import me.ahoo.wow.api.query.annotation.Sensitive;
            import me.ahoo.wow.api.query.annotation.SensitivityLevel;

            public final class JavaValuedTypes {
                public enum JavaImplKotlinValued implements ValuedWithExt {
                    TOP;
                    @Override
                    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                    public String getCode() { return "secret"; }
                    @Override
                    public String getPlain() { return "plain"; }
                }

                public interface JavaFuncValued {
                    @JsonValue
                    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                    String code();
                }

                public interface JavaDefaultFuncValued {
                    @JsonValue
                    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                    default String code() { return "secret"; }
                }

                public interface JavaFieldValued {
                    @JsonValue
                    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                    String CODE = "secret";
                }

                public interface JavaGetterFuncValued {
                    @JsonValue
                    default String getCode() { return "secret"; }
                }
            }
            """.trimIndent(),
        )

        val LIB_INTERNAL_BASE = SourceFile.kotlin(
            "LibInternalBase.kt",
            """
            package lib

            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.Blocking
            import me.ahoo.wow.api.query.annotation.Sensitive
            import me.ahoo.wow.api.query.annotation.SensitivityLevel

            open class LibInternalBase {
                @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
                internal open val mobile: String = "secret"

                @Blocking
                internal open fun secretCode(): String = "secret"
            }

            open class LibInternalChild : LibInternalBase() {
                @Access
                public override val mobile: String = "override"

                @Access
                public override fun secretCode(): String = "override"
            }
            """.trimIndent(),
        )

        val JAVA_STATIC_SECRET = SourceFile.java(
            "JavaStaticSecret.java",
            """
            package sample;

            import me.ahoo.wow.api.query.annotation.Sensitive;
            import me.ahoo.wow.api.query.annotation.SensitivityLevel;

            public interface JavaStaticSecret {
                @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                static String secretCode() { return "secret"; }
            }
            """.trimIndent(),
        )

        val VALUE_AND_CYCLE_DECLARATIONS = """
            @JvmInline
            value class FieldSensitiveCode(
                @field:$SENSITIVE($LEVEL.CONFIDENTIAL) val value: String,
            )

            @Suppress("INLINE_CLASS_DEPRECATED")
            inline class LegacyInlineCode(
                @field:$SENSITIVE($LEVEL.CONFIDENTIAL) val value: String,
            )

            @JvmInline
            value class PlainCode(val value: String) {
                val label: String get() = value
            }

            class PlainHolder(val value: String)

            open class GenericBox<T>(@get:$JSON_VALUE val item: T)

            class CycleA {
                @$JSON_VALUE fun b(): CycleB = CycleB()
            }

            class CycleB {
                @$JSON_VALUE fun a(): CycleA = CycleA()
            }

            enum class SensitiveValuePropEnum(@get:$JSON_VALUE val raw: FieldSensitiveCode) {
                TOP(FieldSensitiveCode("s")),
            }

            enum class LegacyInlineEnum(@get:$JSON_VALUE val raw: LegacyInlineCode) {
                TOP(LegacyInlineCode("s")),
            }

            enum class PlainValueClassEnum(@get:$JSON_VALUE val raw: PlainCode) {
                TOP(PlainCode("ok")),
            }

            enum class PlainClassEnum(@get:$JSON_VALUE val raw: PlainHolder) {
                TOP(PlainHolder("ok")),
            }

            enum class GenericBoxEnum(@get:$JSON_VALUE val box: GenericBox<String>) {
                TOP(GenericBox("ok")),
            }

            enum class SelfRefEnum {
                TOP;
                @$JSON_VALUE fun self(): SelfRefEnum = this
            }

            enum class CyclicHolderEnum(@get:$JSON_VALUE val a: CycleA) {
                TOP(CycleA()),
            }
        """.trimIndent()

        val CONTAINER_DECLARATIONS = """
            @JvmInline
            @$SENSITIVE($LEVEL.DISPLAY)
            value class Phone(val value: String)

            class KotlinPhoneCollection(private val inner: List<Phone>) : Collection<Phone> by inner
            class KotlinPhoneMap(private val inner: Map<String, Phone>) : Map<String, Phone> by inner
            class SelfCollection(private val inner: List<SelfCollection>) : Collection<SelfCollection> by inner

            enum class ArrayPhoneEnum {
                TOP;
                @$JSON_VALUE fun phones(): Array<Phone> = arrayOf(Phone("138"))
            }
            enum class ListPhoneEnum {
                TOP;
                @$JSON_VALUE fun phones(): List<Phone> = listOf(Phone("138"))
            }
            enum class MapPhoneEnum {
                TOP;
                @$JSON_VALUE fun phones(): Map<String, Phone> = mapOf("k" to Phone("138"))
            }
            enum class NestedContainerEnum {
                TOP;
                @$JSON_VALUE fun phones(): Map<String, List<Phone>> = emptyMap()
            }
            enum class KotlinCollectionEnum {
                TOP;
                @$JSON_VALUE fun phones(): KotlinPhoneCollection = KotlinPhoneCollection(emptyList())
            }
            enum class KotlinMapEnum {
                TOP;
                @$JSON_VALUE fun phones(): KotlinPhoneMap = KotlinPhoneMap(emptyMap())
            }
            enum class SelfCollectionEnum {
                TOP;
                @$JSON_VALUE fun items(): SelfCollection = SelfCollection(emptyList())
            }
            enum class StarListEnum {
                TOP;
                @$JSON_VALUE fun items(): List<*> = emptyList<String>()
            }
            enum class StarMapEnum {
                TOP;
                @$JSON_VALUE fun items(): Map<String, *> = emptyMap<String, String>()
            }
            enum class PlainListEnum {
                TOP;
                @$JSON_VALUE fun items(): List<String> = listOf("ok")
            }
        """.trimIndent()

        val JSON_VALUE_DISPATCH_DECLARATIONS = """
            @JvmInline
            @$SENSITIVE($LEVEL.DISPLAY)
            value class Phone(val value: String)

            interface ValuedWithExt {
                val String.extProp: String get() = this
                val plain: String
                @get:$JSON_VALUE
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                val code: String
            }

            interface KotlinPhoneFuncValued {
                @$JSON_VALUE
                fun phone(): Phone = Phone("138")
            }

            interface DiamondValuedTop {
                @get:$JSON_VALUE
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                val code: String
            }
            interface DiamondValuedLeft : DiamondValuedTop
            interface DiamondValuedRight : DiamondValuedTop

            enum class ImplFuncValued : JavaValuedTypes.JavaFuncValued {
                TOP;
                override fun code(): String = "secret"
            }

            enum class DefaultImplFuncValued : JavaValuedTypes.JavaDefaultFuncValued {
                TOP;
                val String.ext: String get() = this
                val other: String get() = "x"
            }

            enum class ImplJavaFieldValued : JavaValuedTypes.JavaFieldValued {
                TOP,
            }

            enum class KotlinPropMatchingJavaFunc : JavaValuedTypes.JavaGetterFuncValued {
                TOP;
                @get:JvmName("rawCode")
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                val code: String get() = "secret"
            }

            enum class KotlinPhoneFuncEnum : KotlinPhoneFuncValued {
                TOP,
            }

            enum class DisabledFuncValued : JavaValuedTypes.JavaFuncValued {
                TOP;
                @$JSON_VALUE(false)
                override fun code(): String = "secret"
            }

            enum class IsPrefixEnum(@get:$JSON_VALUE @get:$SENSITIVE($LEVEL.CONFIDENTIAL) val isSecret: Boolean) {
                TOP(true),
            }

            enum class IsExactEnum(@get:$JSON_VALUE @get:$SENSITIVE($LEVEL.CONFIDENTIAL) val `is`: String) {
                TOP("s"),
            }

            enum class IsUnicodeEnum(@get:$JSON_VALUE @get:$SENSITIVE($LEVEL.CONFIDENTIAL) val isÄ: String) {
                TOP("s"),
            }

            enum class IssuePrefixEnum(@get:$JSON_VALUE @get:$SENSITIVE($LEVEL.CONFIDENTIAL) val issue: String) {
                TOP("s"),
            }

            enum class UpperPropEnum(@get:$JSON_VALUE @get:$SENSITIVE($LEVEL.CONFIDENTIAL) val Code: String) {
                TOP("s"),
            }

            enum class WithExtMembers : ValuedWithExt {
                TOP;
                val String.otherExt: String get() = this
                val extra: String get() = "e"
                override val plain: String get() = "p"
                override val code: String get() = "s"
                fun String.extFn(): String = this
            }

            enum class DiamondValuedEnum(override val code: String) : DiamondValuedLeft, DiamondValuedRight {
                TOP("s"),
            }

            open class SensitivePropBase(
                @get:$JSON_VALUE
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                open val code: String,
            )

            class DisabledPropSub(@get:$JSON_VALUE(false) override val code: String) : SensitivePropBase(code)

            enum class EnumWithDisabledPropSub(@get:$JSON_VALUE val holder: DisabledPropSub) {
                TOP(DisabledPropSub("s")),
            }

            open class SensitiveFuncBase {
                @$JSON_VALUE
                open fun phone(): Phone = Phone("138")
            }

            class DisabledFuncSub : SensitiveFuncBase() {
                @$JSON_VALUE(false)
                override fun phone(): Phone = Phone("138")
            }

            enum class EnumWithDisabledFuncSub(@get:$JSON_VALUE val holder: DisabledFuncSub) {
                TOP(DisabledFuncSub()),
            }
        """.trimIndent()

        val OVERRIDE_DECLARATIONS = """
            interface DiamondTop {
                @get:$SENSITIVE($LEVEL.DISPLAY)
                val mobile: String
            }
            interface DiamondLeft : DiamondTop
            interface DiamondRight : DiamondTop

            interface Contact {
                @get:$SENSITIVE($LEVEL.DISPLAY)
                val mobile: String

                @Blocking
                fun secretCode(): String
            }

            open class MidOverride : Contact {
                override val mobile: String = ""
                override fun secretCode(): String = ""
            }

            open class SameModuleInternalBase {
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                internal open val mobile: String = ""

                @Blocking
                internal open fun secretCode(): String = ""
            }

            open class NonOpenBase {
                val mobile: String = ""
                fun secretCode(): String = ""
            }

            interface AccessIface {
                @Access val mobile: String
                @Access fun secretCode(): String
            }
        """.trimIndent()

        val NON_OVERRIDABLE_DECLARATIONS = """
            interface PlainMembers {
                val mobile: String
                fun secretCode(): String
            }

            interface PlainPropOnly {
                val mobile: String
            }

            interface ExtPlainProp {
                val String.mobile: String
            }

            interface ExtSecret {
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                val String.mobile: String get() = this

                @Blocking
                fun String.secretCode(): String = this
            }

            interface OverloadedSecret {
                @Blocking
                fun secretCode(arg: Int): String = arg.toString()
            }

            open class PrivateSecretBase {
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                private val mobile: String = "secret"

                @Blocking
                private fun secretCode(): String = "secret"
            }
        """.trimIndent()
    }
}

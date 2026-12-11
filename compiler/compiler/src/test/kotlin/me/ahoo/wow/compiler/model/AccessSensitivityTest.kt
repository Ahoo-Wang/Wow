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
 * `@Access` sensitivity checks for `@JsonValue` enums and multi-interface / diamond override hierarchies (#7554).
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessSensitivityTest {
    @Test
    fun `an enum sensitive only through its @JsonValue member is refused as an @Access attribute (#7554)`() {
        mapOf(
            "@Access val a: GetterMarked get() = GetterMarked.TOP" to "GetterMarked.code",
            "@Access val a: FieldMarked get() = FieldMarked.TOP" to "FieldMarked.code",
            "@Access val a: CrossSite get() = CrossSite.TOP" to "CrossSite.code",
            "@Access val a: MetaMarked get() = MetaMarked.TOP" to "MetaMarked.code",
            "@Access val a: InterfaceMarked get() = InterfaceMarked.TOP" to "InterfaceMarked.code",
            "@Access val a: DefaultInterfaceMarked get() = DefaultInterfaceMarked.TOP" to "DefaultInterfaceMarked.code",
            "@Access val a: WrappingPhone get() = WrappingPhone.TOP" to "Phone",
            "@Access val a: FunctionPhone get() = FunctionPhone.TOP" to "Phone",
            "@Access val a: List<GetterMarked> get() = listOf(GetterMarked.TOP)" to "GetterMarked.code",
            "@Access val a: WrappedEnum get() = WrappedEnum(GetterMarked.TOP)" to "GetterMarked.code",
        ).forEach { (member, expectedCause) ->
            failing(member, extra = ENUM_DECLARATIONS).assert()
                .contains("whose values are @Sensitive ($expectedCause): $SENSITIVE_FIX")
        }
    }

    @Test
    fun `a Java enum sensitive through its @JsonValue method is refused and @JsonValue(false) disables interface @JsonValue (#7554)`() {
        val javaEnum = SourceFile.java(
            "JavaSecretEnum.java",
            """
            package sample;

            import com.fasterxml.jackson.annotation.JsonValue;
            import me.ahoo.wow.api.query.annotation.Sensitive;
            import me.ahoo.wow.api.query.annotation.SensitivityLevel;

            public enum JavaSecretEnum {
                TOP("secret");
                private final String code;
                JavaSecretEnum(String code) { this.code = code; }
                @JsonValue
                @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                public String code() { return code; }
            }
            """.trimIndent(),
        )
        val (_, javaResult) = compileModel(
            "generate",
            document("@Access val javaGrade: JavaSecretEnum get() = JavaSecretEnum.TOP"),
            javaEnum,
        )
        javaResult.exitCode.assert().withFailMessage { javaResult.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        javaResult.messages.assert().contains(
            "@Access property javaGrade returns JavaSecretEnum, whose values are @Sensitive " +
                "(JavaSecretEnum.code): $SENSITIVE_FIX",
        )

        // @JsonValue(false) disables the interface's @JsonValue, so Jackson writes the enum constant name.
        val allowed = compiled(
            document(
                "@Access val disabled: DisabledJsonValue get() = DisabledJsonValue.TOP",
                extra = ENUM_DECLARATIONS,
            ),
        )
        allowed.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactly("disabled")
    }

    @Test
    fun `a property or value class overriding multiple supertypes detects @Sensitive in any supertype order (#7554)`() {
        listOf(
            " : Plain, Contact",
            " : Contact, Plain",
            " : Plain, Mid",
            " : Mid, Plain",
            " : Left, Right",
            " : Right, Left",
        ).forEach { supertypes ->
            failing(
                "@Access override val mobile: String = \"\"",
                extra = SUPERTYPE_DECLARATIONS,
                supertypes = supertypes,
            ).assert().describedAs(supertypes)
                .contains("@Access property mobile overrides", "which is @Sensitive: $SENSITIVE_FIX")
        }

        failing(
            "@Access override val mobile: String = \"\"",
            extra = SUPERTYPE_DECLARATIONS,
            supertypes = " : PlainBase(), Contact",
        ).assert().contains("@Access property mobile overrides Contact.mobile, which is @Sensitive: $SENSITIVE_FIX")

        val inheritedBase = """
            open class AccessBase { @Access open val mobile: String = "" }
            interface Contact { @get:$SENSITIVE($LEVEL.DISPLAY) val mobile: String }
        """.trimIndent()
        failing("", extra = inheritedBase, supertypes = " : AccessBase(), Contact")
            .assert().contains("@Access property mobile overrides Contact.mobile, which is @Sensitive: $SENSITIVE_FIX")

        listOf(
            "@Access val card: PlainFirstCard get() = PlainFirstCard(department)" to "PlainFirstCard.mobile",
            "@Access val card: SecretFirstCard get() = SecretFirstCard(department)" to "SecretFirstCard.mobile",
        ).forEach { (member, cause) ->
            failing(member, extra = SUPERTYPE_DECLARATIONS).assert()
                .contains("whose values are @Sensitive ($cause): $SENSITIVE_FIX")
        }
    }

    @Test
    fun `a Java multi-interface method override detects @Sensitive in either supertype order (#7554)`() {
        val javaInterfaces = SourceFile.java(
            "JavaMultiInterfaces.java",
            """
            package sample;

            import me.ahoo.wow.api.query.annotation.Sensitive;
            import me.ahoo.wow.api.query.annotation.SensitivityLevel;

            public final class JavaMultiInterfaces {
                public interface PlainJava { String getSecret(); }
                public interface SecretJava {
                    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
                    String getSecret();
                }
            }
            """.trimIndent(),
        )
        listOf(
            " : JavaMultiInterfaces.PlainJava, JavaMultiInterfaces.SecretJava",
            " : JavaMultiInterfaces.SecretJava, JavaMultiInterfaces.PlainJava",
        ).forEach { supertypes ->
            val (_, result) = compileModel(
                "generate",
                document("@Access override fun getSecret(): String = department", supertypes = supertypes),
                javaInterfaces,
            )
            result.exitCode.assert().withFailMessage { "$supertypes: ${result.messages}" }
                .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            result.messages.assert().contains(
                "@Access function getSecret overrides SecretJava.getSecret, which is @Sensitive: $SENSITIVE_FIX",
            )
        }
    }

    private companion object {
        const val SENSITIVE = "me.ahoo.wow.api.query.annotation.Sensitive"
        const val LEVEL = "me.ahoo.wow.api.query.annotation.SensitivityLevel"
        const val JSON_VALUE = "com.fasterxml.jackson.annotation.JsonValue"

        val ENUM_DECLARATIONS = """
            @$SENSITIVE($LEVEL.CONFIDENTIAL)
            @Target(AnnotationTarget.CLASS, AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
            @Retention(AnnotationRetention.RUNTIME)
            annotation class Secret

            @JvmInline
            @$SENSITIVE($LEVEL.DISPLAY)
            value class Phone(val value: String)

            interface Valued {
                @get:$JSON_VALUE
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                val code: String
            }

            interface DefaultValued {
                @get:$JSON_VALUE
                @get:$SENSITIVE($LEVEL.CONFIDENTIAL)
                val code: String
                    get() = "secret"
            }

            enum class GetterMarked(@get:$JSON_VALUE @get:$SENSITIVE($LEVEL.DISPLAY) val code: String) { TOP("t") }
            enum class FieldMarked(@field:$JSON_VALUE @field:$SENSITIVE($LEVEL.CONFIDENTIAL) val code: String) { TOP("t") }
            enum class CrossSite(@get:$JSON_VALUE @field:$SENSITIVE($LEVEL.DISPLAY) val code: String) { TOP("t") }
            enum class MetaMarked(@get:$JSON_VALUE @get:Secret val code: String) { TOP("t") }
            enum class InterfaceMarked(override val code: String) : Valued { TOP("t") }
            enum class DefaultInterfaceMarked : DefaultValued { TOP }
            enum class WrappingPhone(@get:$JSON_VALUE val phone: Phone) { TOP(Phone("138")) }
            enum class FunctionPhone {
                TOP;
                @$JSON_VALUE fun phone(): Phone = Phone("138")
            }
            @JvmInline value class WrappedEnum(val grade: GetterMarked)
            enum class DisabledJsonValue(@get:$JSON_VALUE(false) override val code: String) : Valued { TOP("t") }
        """.trimIndent()

        val SUPERTYPE_DECLARATIONS = """
            interface Plain { val mobile: String }
            interface Contact { @get:$SENSITIVE($LEVEL.DISPLAY) val mobile: String }
            interface DeepContact { @get:$SENSITIVE($LEVEL.CONFIDENTIAL) val mobile: String }
            interface Mid : DeepContact
            interface Top { @get:$SENSITIVE($LEVEL.DISPLAY) val mobile: String }
            interface Left : Top { override val mobile: String }
            interface Right : Top
            open class PlainBase { open val mobile: String = "" }
            @JvmInline value class PlainFirstCard(override val mobile: String) : Plain, Contact
            @JvmInline value class SecretFirstCard(override val mobile: String) : Contact, Plain
        """.trimIndent()
    }
}

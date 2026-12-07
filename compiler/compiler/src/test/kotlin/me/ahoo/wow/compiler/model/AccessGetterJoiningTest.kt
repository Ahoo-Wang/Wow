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

import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * `@Access` function-to-property joining for `@Sensitive` and write-only checks (#7862 item 4): follows Jackson 3's
 * `DefaultAccessorNamingStrategy` (`FirstCharBasedValidator(false, false)`) and explicit `@JsonProperty` /
 * `@JsonGetter` names (direct, bundled, or overridden).
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessGetterJoiningTest {
    private val sensitive = "me.ahoo.wow.api.query.annotation.Sensitive"
    private val level = "me.ahoo.wow.api.query.annotation.SensitivityLevel"
    private val json = "com.fasterxml.jackson.annotation"
    private val writeOnly = "$json.JsonProperty(access = $json.JsonProperty.Access.WRITE_ONLY)"

    private val joiningExtra = """
        @$json.JacksonAnnotationsInside
        @$json.JsonProperty("bundledPhone")
        @Target(AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
        annotation class AsBundledPhone

        @$json.JacksonAnnotationsInside
        @AsBundledPhone
        @Target(AnnotationTarget.FUNCTION)
        annotation class NestedBundledPhone

        typealias PhoneProp = NestedBundledPhone

        open class PhoneBase {
            @field:$sensitive($level.DISPLAY) private var basePhone: String = ""
            @$json.JsonProperty("basePhone") open fun inheritedPhone(): String = basePhone
        }
    """.trimIndent()

    @Test
    fun `an access function joined to a @Sensitive or write-only property via @JsonProperty or @JsonGetter is refused`() {
        val messages = failing(
            """
            @field:$sensitive($level.CONFIDENTIAL) private var phone: String = ""
            @Access @$json.JsonProperty("phone") fun mobile(): String = phone

            @field:$sensitive($level.DISPLAY) private var email: String = ""
            @Access @$json.JsonGetter("email") fun mailAddress(): String = email

            @field:$sensitive($level.DISPLAY) private var bundledPhone: String = ""
            @Access @PhoneProp fun contact(): String = bundledPhone

            @Access override fun inheritedPhone(): String = department

            @field:$sensitive($level.DISPLAY) @$json.JsonProperty("cell") private var rawCell: String = ""
            @Access @$json.JsonProperty("cell") fun cellAlias(): String = rawCell

            @field:$sensitive($level.DISPLAY) private var directName: String = ""
            @Access @$json.JsonProperty fun directName(): String = directName

            @field:$sensitive($level.DISPLAY) private var getterName: String = ""
            @Access @$json.JsonGetter fun getterName(): String = getterName

            @field:$writeOnly private var secretPin: String = ""
            @Access @$json.JsonProperty("secretPin") fun pinAlias(): String = secretPin
            """.trimIndent(),
            extra = joiningExtra,
            supertypes = " : PhoneBase()",
        )
        mapOf(
            "mobile" to "DocumentState.phone",
            "mailAddress" to "DocumentState.email",
            "contact" to "DocumentState.bundledPhone",
            "inheritedPhone" to "PhoneBase.basePhone",
            "cellAlias" to "DocumentState.rawCell",
            "directName" to "DocumentState.directName",
            "getterName" to "DocumentState.getterName",
        ).forEach { (fn, field) ->
            messages.assert().contains(
                "@Access function $fn is the getter of $field, which is @Sensitive: $SENSITIVE_FIX",
            )
        }
        messages.assert().contains(
            "@Access function pinAlias is the getter of DocumentState.secretPin, which is write-only: $WRITE_ONLY_FIX",
        )
    }

    @Test
    fun `an access function joined via @JsonNaming wire name to a @Sensitive property is refused`() {
        val snakeNaming = "tools.jackson.databind.annotation.JsonNaming(" +
            "tools.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy::class)"
        val source = com.tschuchort.compiletesting.SourceFile.kotlin(
            "SnakedAccess.kt",
            """
            package sample

            import $json.JsonProperty
            import me.ahoo.wow.api.annotation.Access
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import $sensitive
            import $level

            @BoundedContext(name = "office")
            object OfficeContext

            @CreateAggregate
            data class Draft(val phone: String)
            data class Drafted(val phone: String)

            @AggregateRoot
            class Document(private val state: DocumentState) {
                fun onCommand(command: Draft): Drafted = Drafted(command.phone)
            }

            @$snakeNaming
            class DocumentState {
                @field:Sensitive(SensitivityLevel.CONFIDENTIAL) private var phoneNumber: String = ""
                @Access @JsonProperty("phone_number") fun mobile(): String = phoneNumber
                @Access @JsonProperty("phoneNumber") fun mobileRaw(): String = phoneNumber
                fun onSourcing(event: Drafted) { phoneNumber = event.phone }
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", source)
        result.exitCode.assert().isEqualTo(com.tschuchort.compiletesting.KotlinCompilation.ExitCode.COMPILATION_ERROR)
        listOf("mobile", "mobileRaw").forEach { fn ->
            result.messages.assert().contains(
                "@Access function $fn is the getter of DocumentState.phoneNumber, which is @Sensitive: $SENSITIVE_FIX",
            )
        }
    }

    @Test
    fun `non-getter names such as gettable and get_pin and cyclic aliased bundles are accepted beside @Sensitive properties`() {
        val extra = """
            @$json.JacksonAnnotationsInside
            @CyclicAlias
            @Target(AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
            annotation class CyclicBundle

            typealias CyclicAlias = CyclicBundle
        """.trimIndent()
        val compiled = compiled(
            document(
                """
                @field:$sensitive($level.CONFIDENTIAL) private var table: String = ""
                @Access fun gettable(): String = department
                @field:$sensitive($level.CONFIDENTIAL) private var _pin: String = ""
                @Access("pinLabel") fun get_pin(): String = department
                @field:$sensitive($level.CONFIDENTIAL) private var vip: Boolean = false
                @Access fun isVip(): Boolean = false
                @field:$sensitive($level.CONFIDENTIAL) private var note: String = ""
                @Access @CyclicAlias fun cyclicLabel(): String = department
                @field:$sensitive($level.CONFIDENTIAL) @$json.JsonProperty("other") private var renamed: String = ""
                @Access @$json.JsonProperty("renamed") fun separateLabel(): String = department
                """.trimIndent(),
                extra = extra,
            ),
        )
        compiled.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactlyInAnyOrder("gettable", "pinLabel", "isVip", "cyclicLabel", "separateLabel")
    }
}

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
 * `@Access` on a write-only member (#7828): refused where the marks, read alone, make it write-only in Jackson's order,
 * the state's primary constructor's parameter among them, and only there.
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessWriteOnlyTest {
    @Test
    fun `an access attribute that is write-only by its marks is a compile error`() {
        val json = "com.fasterxml.jackson.annotation"
        val writeOnly = "$json.JsonProperty(access = $json.JsonProperty.Access.WRITE_ONLY)"
        val readWrite = "$json.JsonProperty(access = $json.JsonProperty.Access.READ_WRITE)"
        val types = """
            @$json.JacksonAnnotationsInside @$writeOnly
            @Target(AnnotationTarget.FIELD, AnnotationTarget.ANNOTATION_CLASS) annotation class Secret
            @$json.JacksonAnnotationsInside @Secret @Target(AnnotationTarget.FIELD) annotation class Vaulted
            interface Vault { @get:$writeOnly val key: String; @$writeOnly fun code(): String }
            abstract class Safe(@Access val located: String) {
                @get:$writeOnly abstract val pin: String
                @Access @field:$writeOnly var kept: String = ""
                @field:$writeOnly private var sealed: String = ""
                @Access fun getSealed(): String = sealed
            }
            typealias Vaulting = Safe
            object Marks { val access = $json.JsonProperty.Access.WRITE_ONLY }
        """.trimIndent()
        val messages = failing(
            """
            @Access @field:$writeOnly var region: String = ""
            @Access @get:$writeOnly val phone: String get() = department
            @Access @set:$writeOnly var token: String = ""
            @Access @$writeOnly var plain: String = ""
            @Access @field:Secret var hidden: String = ""
            @Access @field:Vaulted var deep: String = ""
            @Access @field:$json.JsonProperty("coded") @field:Secret var code: String = ""
            @field:$writeOnly private var vault: String = ""
            @Access fun getVault(): String = vault
            @Access @field:$json.JsonProperty(access = Marks.access) var unread: String = ""
            @field:$writeOnly private var x: String = ""
            @Access fun getX(): String = x
            @field:$writeOnly private var table: String = ""
            @Access fun gettable(): String = table
            @Access @get:$json.JsonProperty("cipherText") @set:$writeOnly var cipher: String = ""
            @Access override val key: String get() = department
            @Access override val pin: String get() = department
            @Access override fun code(): String = department
            @Access @$writeOnly fun secret(): String = department
            """.trimIndent(),
            extra = types,
            supertypes = "(@param:$writeOnly @Access val given: String = \"\", @$writeOnly @Access val held: String = \"\"," +
                " @param:$writeOnly located: String = \"\") : Vaulting(located), Vault",
        )
        listOf("region", "phone", "token", "plain", "hidden", "deep", "code", "cipher", "given", "held", "kept", "located").forEach { member ->
            messages.assert().contains("@Access property $member is write-only: $WRITE_ONLY_FIX")
        }
        messages.assert()
            .contains("@Access property key overrides Vault.key, which is write-only: $WRITE_ONLY_FIX")
            .contains("@Access property pin overrides Safe.pin, which is write-only: $WRITE_ONLY_FIX")
            .contains("@Access function code overrides Vault.code, which is write-only: $WRITE_ONLY_FIX")
            .contains("@Access function secret is write-only: $WRITE_ONLY_FIX")
            // An access KSP read no value of is no mark taken as `AUTO`: the build says so.
            .contains("@JsonProperty of sample.DocumentState.unread: KSP evaluated no value for its argument access")
        // A getter Jackson joins to a marked field by its name, as Jackson's default names it.
        mapOf("getVault" to "DocumentState.vault", "getSealed" to "Safe.sealed", "getX" to "DocumentState.x")
            .plus("gettable" to "DocumentState.table").forEach { (function, field) ->
                messages.assert().contains("@Access function $function is the getter of $field, which is write-only")
            }
    }

    @Test
    fun `an access attribute that its marks do not make write-only is one`() {
        val json = "com.fasterxml.jackson.annotation"
        val writeOnly = "$json.JsonProperty(access = $json.JsonProperty.Access.WRITE_ONLY)"
        val readWrite = "$json.JsonProperty(access = $json.JsonProperty.Access.READ_WRITE)"
        // Written by Wow's JSON, by their marks: a getter's mark that wins over a setter's or a field's, a field's over
        // its parameter's, a field of its own over a supertype's marked one, a supertype's property marked on that
        // supertype's constructor, which is not the state's primary constructor (the Manifest's generation refuses
        // these, marks Wow's JSON does not take, #7835), and a value class's member, which Jackson writes the class by;
        // a function whose mark says otherwise, or that is no getter of a marked field (a Kotlin `isFlagged`, which
        // Jackson's Kotlin module names `isFlagged`, and `getURL`, which Jackson names `URL`); a bundle that bundles
        // itself alone; and a rename declared after a bundle, which overrides it.
        val compiled = compiled(
            document(
                """
                @Access @get:$readWrite @set:$writeOnly var shown: String = ""
                @Access @get:$readWrite @field:$writeOnly var mixed: String = ""
                @Access override var moved: String = ""
                @Access val badge: Pin get() = Pin(department)
                @Access @$readWrite fun shared(): String = department
                @Access @field:Loop var looped: String = ""
                @Access @field:Secret @field:$json.JsonProperty("shownCode") var shownCode: String = ""
                @field:$writeOnly private var kept: String = ""
                @Access fun keptOf(): String = kept
                @field:$writeOnly private var flagged: Boolean = false
                @Access fun isFlagged(): Boolean = flagged
                @field:$writeOnly private var url: String = ""
                @Access fun getURL(): String = url
                """.trimIndent(),
                extra = "@JvmInline value class Pin(@$writeOnly val value: String)\n" +
                    "open class Shelf(@param:$writeOnly @Access val placed: String = \"\") " +
                    "{ @field:$writeOnly open var moved: String = \"\" }\n" +
                    "@$json.JacksonAnnotationsInside @Loop " +
                    "@Target(AnnotationTarget.FIELD, AnnotationTarget.ANNOTATION_CLASS) annotation class Loop\n" +
                    "@$json.JacksonAnnotationsInside @$writeOnly @Target(AnnotationTarget.FIELD) annotation class Secret",
                supertypes = "(@param:$writeOnly @field:$readWrite @Access val listed: String = \"\") : Shelf()",
            ),
        )
        compiled.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactlyInAnyOrder(
                "listed", "shown", "mixed", "moved", "placed", "badge", "shared", "looped", "shownCode", "keptOf",
                "isFlagged", "getURL",
            )
    }
}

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
 * `@Access` on a write-only member (#7828) is not the compiler's to refuse (#7849): whether a member is a write-only
 * value is Jackson's answer for the compiled class, which generating the Manifest asks (`WriteOnlyAttributes` in
 * `:manifest-tools`, whose rows these shapes are now). The compiler reads no write-only mark, and the fragment lists
 * each such attribute, so the generation sees it. Two of these the compiler refused though Wow's JSON writes them: the
 * primary constructor's `WRITE_ONLY` parameter beside a secondary `@JsonCreator` (`given`), and a `WRITE_ONLY` setter
 * of an `is` property, which Jackson takes as a property of another name (`isOpen`).
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessWriteOnlyTest {
    @Test
    fun `an access attribute marked write-only is the generation's to refuse, not the compiler's`() {
        val json = "com.fasterxml.jackson.annotation"
        val writeOnly = "$json.JsonProperty(access = $json.JsonProperty.Access.WRITE_ONLY)"
        val compiled = compiled(
            document(
                """
                @Access @field:$writeOnly var region: String = ""
                @Access @get:$writeOnly val phone: String get() = department
                @Access @set:$writeOnly var token: String = ""
                @field:$writeOnly private var vault: String = ""
                @Access fun getVault(): String = vault
                @Access @$writeOnly fun secret(): String = department
                @Access @set:$writeOnly var isOpen: Boolean = false
                @$json.JsonCreator constructor(@$json.JsonProperty("given") given: String, shelf: Int) : this(given)
                """.trimIndent(),
                supertypes = "(@param:$writeOnly @Access val given: String = \"\")",
            ),
        )
        compiled.fragment().contexts.single().aggregates.single().access.map { it.name }.assert()
            .containsExactlyInAnyOrder("given", "region", "phone", "token", "getVault", "secret", "isOpen")
    }
}

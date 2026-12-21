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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.UnmaskableSensitives
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A sensitive property under a name no query path takes that Jackson only reads, never writes. */
data class WrittenOnly(
    val sku: String,
    @JsonProperty("pin code", access = JsonProperty.Access.WRITE_ONLY)
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val pinCode: String = "",
)

/** A sensitive property whose JSON name holds a dot: no query path names it as one segment (#7624). */
data class Dotted(
    val sku: String,
    @get:JsonProperty("contact.email")
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val email: String,
)

/** A tree under a name no query path takes, holding nothing sensitive. */
data class Twig(val label: String, val next: Twig?)

data class TwigHolder(@JsonProperty("first twig") val first: Twig)

/**
 * The check of the sensitive values no query path names ([UnmaskableSensitives]): it refuses a sensitive value under
 * a name of more than one segment (`contact.email`), as every masked read refuses it, and leaves to the reader a
 * `writeOnly` property, which no read answers, and a name over values of nothing sensitive, recursive ones included.
 */
class UnmaskableNamesTest {
    private fun schemaOf(type: Class<*>): Map<String, Any?> =
        defOf(SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type)), type)

    @Test
    fun `a writeOnly property is not looked into, as no read answers it`() {
        // On a command, whose body carries a write-only value; a state's snapshot does not (#9143).
        val command = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.commandFragment(WrittenOnly::class.java))
        val pin = (defOf(command, WrittenOnly::class.java)["properties"] as Map<*, *>)["pin code"] as Map<*, *>
        pin["writeOnly"].assert().isEqualTo(true)
        pin["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
    }

    @Test
    fun `a sensitive value under a name with a dot should fail the generation, as every masked read refuses it`() {
        assertThrows<IllegalStateException> { schemaOf(Dotted::class.java) }.message.assert()
            .contains("Sensitive values no query path can name", "state[\"contact.email\"]")
    }

    @Test
    fun `a name no query path takes, over a recursive type of nothing sensitive, is generated`() {
        (schemaOf(TwigHolder::class.java)["properties"] as Map<*, *>).keys.assert().containsExactly("first twig")
    }
}

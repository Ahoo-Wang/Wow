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

package me.ahoo.wow.query.schema

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A malformed `x-wow-*` keyword fails the schema build with a message that names the field ([ManifestKeywords]). */
class ManifestKeywordsTest {
    private fun declare(property: Map<String, Any?>) =
        ManifestQuerySchemaSource(
            ManifestFixtures.stateManifest(mapOf("value" to property))
        ).declare(ManifestFixtures.ORDER)

    @Test
    fun `a mask without a sensitivity level fails the schema build`() {
        val masked =
            mapOf("type" to "string", ManifestQueryKeywords.MASK to mapOf("keepPrefix" to 1, "keepSuffix" to 1))
        assertThrows<QuerySchemaConflictException> { declare(masked) }.message.assert()
            .isEqualTo("Invalid Manifest query keyword on [state.value]: x-wow-mask requires x-wow-sensitive.")
    }

    @Test
    fun `a decimal without its scale fails the schema build`() {
        val decimal = mapOf("type" to "string", ManifestQueryKeywords.DECIMAL to emptyMap<String, Any?>())
        assertThrows<QuerySchemaConflictException> { declare(decimal) }.message.assert()
            .isEqualTo("Invalid x-wow-decimal on [state.value]: scale is required")
    }

    @Test
    fun `contradictory mask and temporal keywords fail with exact refusal messages`() {
        val sensitive = ManifestQueryKeywords.SENSITIVE to mapOf("level" to "confidential")
        val mask = ManifestQueryKeywords.MASK
        val temporal = ManifestQueryKeywords.TEMPORAL
        val cases = listOf(
            mapOf("type" to "string", sensitive, mask to mapOf("redact" to false, "keepPrefix" to 3)) to
                "Invalid x-wow-mask on [state.value]: redact must be true when present",
            mapOf("type" to "string", sensitive, mask to mapOf("strategy" to "", "keepPrefix" to 3)) to
                "Invalid x-wow-mask on [state.value]: a custom strategy keeps no prefix or suffix",
            mapOf("type" to "string", sensitive, mask to mapOf("redact" to false, "strategy" to "X")) to
                "Invalid x-wow-mask on [state.value]: redact must be true when present",
            mapOf("type" to "string", sensitive, mask to mapOf("redact" to true, "strategy" to 5)) to
                "Invalid x-wow-mask on [state.value]: a redacted mask keeps no strategy, prefix or suffix",
            mapOf("type" to "integer", temporal to mapOf("unit" to "days", "pattern" to "")) to
                "Invalid x-wow-temporal on [state.value]: declares either a unit or a pattern, not both",
        )
        cases.forEach { (property, expected) ->
            assertThrows<QuerySchemaConflictException> { declare(property) }.message
                .assert().describedAs("$property").isEqualTo(expected)
        }
    }
}

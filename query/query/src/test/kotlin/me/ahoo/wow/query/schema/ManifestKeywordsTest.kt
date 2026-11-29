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
}

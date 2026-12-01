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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A sensitive value under a JSON name that holds a dot (#7624): no query path names it as one property, so every
 * masked path refuses its payload, as the build refuses it at generation (`UnmaskableNamesTest` of `manifest-tools`),
 * both by one rule ([QueryField.isSegment]).
 */
class DottedNameMasksTest {
    private val state = "shop.Contact"

    /** A Manifest whose state holds a sensitive string under [name]. */
    private fun manifest(name: String): Manifest {
        val sensitive = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val schema = mapOf("type" to "object", "properties" to mapOf(name to sensitive))
        return ManifestFixtures.manifest(defs = mapOf(state to schema), state = state)
    }

    @Test
    fun `a sensitive value under a name with a dot should be refused on every masked path`() {
        val dotted = manifest("contact.email")
        val masks = PayloadMasks(dotted)
        val refused = "Masked query schema property is not a valid QueryField"
        listOf(
            { masks.state(ManifestFixtures.ORDER, WowJson.mapper.readTree("""{"contact.email":"a@b.c"}""")) },
            { ManifestQuerySchemaSource(dotted).declare(ManifestFixtures.ORDER) },
        ).forEach { path ->
            assertThrows<QuerySchemaConflictException> { path() }.message.assert().contains(refused, "contact.email")
        }
        // Under a name a path takes, the same value is masked.
        val masked = PayloadMasks(manifest("contact-email"))
            .state(ManifestFixtures.ORDER, WowJson.mapper.readTree("""{"contact-email":"a@b.c"}"""))
        masked["contact-email"].asString().assert().isNotEqualTo("a@b.c")
    }
}

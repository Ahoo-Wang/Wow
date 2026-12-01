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
package me.ahoo.wow.clickhouse.sink

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * A property a schema marks `writeOnly` is never answered (#7711), and the Sink writes records as committed, a stored
 * value of one among them: `wow_catalog` marks it whole, `confidential`, as it marks a scheduled command, at its path,
 * whatever its type, through a reference or a part, so the document column that holds it is opaque to a
 * `lineage: source` dataset and its flat column is masked.
 */
class CatalogWriteOnlyMarksTest {
    private val defs = mapOf(
        "Wallet" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "pin" to mapOf("type" to "integer", "writeOnly" to true),
                "card" to mapOf("\$ref" to "#/\$defs/Card"),
                "secret" to mapOf("\$ref" to "#/\$defs/Secret"),
                "note" to mapOf("type" to "string"),
                // Write-only and sensitive at a lower level, or with a mask that keeps an end: write-only wins.
                "shown" to mapOf(
                    "type" to "string",
                    "writeOnly" to true,
                    "x-wow-sensitive" to mapOf("level" to "display"),
                ),
                "referred" to mapOf("\$ref" to "#/\$defs/Shown", "writeOnly" to true),
                "later" to mapOf("\$ref" to "#/\$defs/Later", "writeOnly" to true),
                "kept" to mapOf(
                    "type" to "string",
                    "writeOnly" to true,
                    "x-wow-sensitive" to mapOf("level" to "confidential"),
                    "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 4),
                ),
            ),
        ),
        "Card" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "cvv" to mapOf("type" to "string", "writeOnly" to true),
                "last4" to mapOf("type" to "string"),
            ),
        ),
        "Secret" to mapOf("type" to "string", "writeOnly" to true),
        // Its reference write-only, the definition at a level this version does not know with a mask that keeps an end.
        "Later" to mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to "later"),
            "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 4),
        ),
        // Its reference write-only, the definition sensitive at the same level with a mask that keeps an end.
        "Shown" to mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to "confidential"),
            "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 4),
        ),
    )

    @Test
    fun `a write-only property should be marked confidential at its path, whatever its type`() {
        val marks = SchemaMarks(defs, "shop").of("#/\$defs/Wallet", "state", event = "", revision = 0)
        marks.mapNotNull { it.sensitive }.assert().containsExactlyInAnyOrder(
            CatalogSensitive("state.pin", "confidential", ""),
            CatalogSensitive("state.card.cvv", "confidential", ""),
            CatalogSensitive("state.secret", "confidential", ""),
            CatalogSensitive("state.shown", "confidential", ""),
            CatalogSensitive("state.kept", "confidential", ""),
            CatalogSensitive("state.referred", "confidential", ""),
            // The unknown level ranks first, as readers read it; the write-only mark keeps the whole mask.
            CatalogSensitive("state.later", "later", ""),
        )
    }
}

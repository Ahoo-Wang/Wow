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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.query.schema.ManifestFixtures.schemaOf
import me.ahoo.wow.query.schema.ManifestFixtures.stateManifest
import org.junit.jupiter.api.Test

/**
 * A string compares, sorts and pages as its text, so a value whose written form does not order as its values is
 * granted equality and no order (#7578): an ISO-8601 duration (`PT10M` before `PT5M`, `PT1H` before `PT5M`), a period
 * (`P1Y` before `P2M`, a year before two months), a time with its offset (`10:00+08:00`, 02:00 at UTC, after
 * `03:00Z`), and a `@QueryTemporal(pattern)` whose fields are not written from the year down at fixed widths
 * (`dd/MM/yyyy`), whose relative-time windows are written as text bounds too. A time without an offset, a date and a
 * pattern written from the year down order as their text, and keep it.
 */
class TextOrderTest {
    private val ordering = listOf(QueryCapability.RANGE, QueryCapability.SORT, QueryCapability.CURSOR_SORT)

    private fun pattern(pattern: String) = mapOf("type" to "string", "x-wow-temporal" to mapOf("pattern" to pattern))

    private val manifest = stateManifest(
        properties = mapOf(
            "handlingTime" to mapOf("type" to "string", "format" to "duration"),
            "timeout" to mapOf("type" to "string", "format" to "duration", CLASS_KEYWORD to "kotlin.time.Duration"),
            "warranty" to mapOf("type" to "string", "format" to "duration", CLASS_KEYWORD to "java.time.Period"),
            "opensAt" to mapOf("type" to "string", "format" to "time"),
            "breaks" to mapOf("type" to "array", "items" to mapOf("type" to "string", "format" to "duration")),
            "issuedOn" to pattern("dd/MM/yyyy"),
            "closesAt" to mapOf("type" to "string", "format" to "time", CLASS_KEYWORD to "java.time.LocalTime"),
            "printedAt" to pattern("yyyy-MM-dd HH:mm:ss"),
            "note" to mapOf("type" to "string"),
        ),
    )

    @Test
    fun `a duration, a period, an offset time and a pattern not written from the year down compare by equality only`() =
        runTest {
            val schema = schemaOf(ManifestQuerySchemaSource(manifest))
            listOf("handlingTime", "timeout", "warranty", "opensAt", "breaks", "issuedOn").forEach { name ->
                val granted = schema.field(QueryField("state.$name"))!!.capabilities
                granted.assert().describedAs(name).doesNotContainAnyElementsOf(ordering)
                granted.assert().describedAs(name)
                    .contains(QueryCapability.EXACT_MATCH, QueryCapability.AGGREGATE_TERMS)
            }
            listOf("closesAt", "printedAt", "note").forEach { name ->
                schema.field(QueryField("state.$name"))!!.capabilities.assert().describedAs(name)
                    .contains(QueryCapability.RANGE, QueryCapability.SORT)
            }
        }

    @Test
    fun `the descriptor names no semantic type for a duration, as it named none before`() = runTest {
        val fields = schemaOf(ManifestQuerySchemaSource(manifest)).describe(null, null).fields.associateBy { it.path }
        listOf("handlingTime", "timeout", "warranty", "opensAt", "closesAt", "note").forEach { name ->
            fields.getValue("state.$name").semantic.assert().describedAs(name).isNull()
        }
        fields.getValue("state.issuedOn").semantic.assert().isEqualTo(Temporal.Formatted("dd/MM/yyyy"))
    }

    @Test
    fun `a pattern orders as text when it writes its fields from the year down, each at a fixed width`() {
        listOf("yyyy", "yyyy-MM", "yyyy-MM-dd", "yyyyMMdd", "uuuu-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm:ss.SSS")
            .forEach { ordered ->
                Temporal.Formatted(ordered).storageScalar().storageFamilies(QueryCapability.RANGE).assert()
                    .describedAs(ordered).isNotEmpty()
            }
        listOf(
            "dd/MM/yyyy",
            "MM-dd",
            "yyyy-dd",
            "yyyy-M-d",
            "yy-MM-dd",
            "yyyy-MMM-dd",
            "yyyy-MM-dd hh:mm a",
            "yyyy-MM-dd HH:mm:ssXXX",
            "yyyy-MM-dd HH:mm:ss VV",
            "EEE yyyy-MM-dd",
        ).forEach { unordered ->
            val value = Temporal.Formatted(unordered).storageScalar()
            ordering.forEach { capability ->
                value.storageFamilies(capability).assert().describedAs("$unordered $capability").isEmpty()
            }
            value.storageFamilies(QueryCapability.EXACT_MATCH).assert().describedAs(unordered).isNotEmpty()
        }
    }

    private fun Temporal.Formatted.storageScalar() = QueryValueSchema(
        me.ahoo.wow.api.query.QueryValueKind.SCALAR,
        valueTypes = setOf(QueryValueType.STRING),
        semanticType = this,
    )
}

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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.core.TokenStreamLocation
import tools.jackson.core.io.ContentReference

/**
 * Contract tests for [PublicationCodec]: percentile quantile decimal scaling, unknown time-unit and uncompilable schema
 * withholding, masks, and that a publication decodes the same as its JSON.
 */
class PublicationCodecTest {
    private fun baseDescriptor(
        fields: Map<String, PublicationField> = mapOf(
            "tenant_id" to PublicationField(types = listOf("string"), nullable = false),
            "amount" to PublicationField(types = listOf("decimal")),
        ),
        metrics: List<PublicationMetric> = emptyList(),
    ): Publication = Publication(
        name = "shop.orders",
        context = "shop",
        dataset = "orders",
        scope = PublicationScope(tenant = "tenant_id"),
        storage = PublicationStorage(backend = "clickhouse", table = "wow_datasets.ds_shop_orders_v1"),
        schema = PublicationSchema(fields),
        metrics = metrics,
    )

    private fun served(publication: Publication): DecodedPublication.Servable {
        val decoded = PublicationCodec.decode(publication)
        check(decoded is DecodedPublication.Servable) { (decoded as DecodedPublication.Withheld).reason }
        return decoded
    }

    @Test
    fun `percentile quantiles scale from (0, 1) to (0, 100) by exact decimal shift`() {
        val descriptor = baseDescriptor(
            metrics = listOf(
                PublicationMetric(name = "p95", metric = "percentile", field = "amount", quantile = 0.95),
                PublicationMetric(name = "p7", metric = "percentile", field = "amount", quantile = 0.07),
                PublicationMetric(name = "p999", metric = "percentile", field = "amount", quantile = 0.999),
            ),
        )
        val servable = served(descriptor)
        servable.skippedMetrics.assert().isEmpty()
        val percentiles = servable.dataset.metrics.associate {
            it.name to (it.metric as AggregationMetric.Percentile).percentile
        }
        percentiles.assert().isEqualTo(mapOf("p95" to 95.0, "p7" to 7.0, "p999" to 99.9))
    }

    @Test
    fun `percentile quantiles outside (0, 1) or scaling outside (0, 100) withhold the publication`() {
        val invalid = listOf(0.0, -0.5, 1.0, 1.5, 95.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MIN_VALUE / 2.0)
        invalid.forEach { q ->
            val descriptor = baseDescriptor(
                metrics = listOf(
                    PublicationMetric(name = "bad_p", metric = "percentile", field = "amount", quantile = q)
                ),
            )
            val decoded = PublicationCodec.decode(descriptor)
            val withheld = decoded as DecodedPublication.Withheld
            withheld.protection.assert().describedAs("quantile=$q").isFalse()
        }
        // The largest Double strictly below 1.0 stays strictly below 100.0 after exact decimal shift.
        val justBelowOne = Math.nextDown(1.0)
        val decoded = served(
            baseDescriptor(
                metrics = listOf(
                    PublicationMetric(name = "edge", metric = "percentile", field = "amount", quantile = justBelowOne),
                ),
            ),
        )
        val p = (decoded.dataset.metrics.single().metric as AggregationMetric.Percentile).percentile
        (p > 99.9 && p < 100.0).assert().isTrue()
    }

    @Test
    fun `unknown timeUnit on temporal epoch, duration, array items, or metric semantics withholds the publication`() {
        fun temporal(type: String, unit: String) = PublicationField(
            types = listOf("integer"),
            semantic = PublicationSemantic(type, timeUnit = unit),
        )

        fun fieldsWith(name: String, field: PublicationField) = baseDescriptor(
            fields = mapOf("tenant_id" to PublicationField(types = listOf("string")), name to field),
        )
        val cases = listOf(
            fieldsWith("ts", temporal("TEMPORAL_EPOCH", "FORTNIGHTS")),
            fieldsWith("ts", temporal("TEMPORAL_EPOCH", " ")),
            fieldsWith("elapsed", temporal("DURATION", "WEEKS")),
            fieldsWith(
                "timestamps",
                PublicationField(kind = "array", items = temporal("TEMPORAL_EPOCH", "BAD_UNIT")),
            ),
            baseDescriptor(
                metrics = listOf(
                    PublicationMetric(
                        name = "avg_dur",
                        metric = "avg",
                        field = "amount",
                        semantic = PublicationSemantic("DURATION", timeUnit = "BAD_UNIT"),
                    ),
                ),
            ),
        )
        cases.forEach { descriptor ->
            val decoded = PublicationCodec.decode(descriptor)
            val withheld = decoded as DecodedPublication.Withheld
            withheld.protection.assert().isFalse()
            withheld.reason.assert().contains("Unknown timeUnit")
        }
    }

    @Test
    fun `decoding a publication equals decoding its JSON, and reports the KPIs it skips`() {
        val descriptor = baseDescriptor(
            metrics = listOf(
                PublicationMetric(name = "orders", metric = "count"),
                PublicationMetric(name = "median_amount", metric = "median", field = "amount"),
            ),
        )
        val fromDto = served(descriptor)
        val json = WowJson.mapper.writeValueAsString(descriptor)
        json.assert().doesNotContain("etag", "attributes", "datasetName")
        val fromJson = decodeJson(json) as DecodedPublication.Servable

        fromDto.skippedMetrics.assert().containsExactly("median_amount")
        fromJson.skippedMetrics.assert().containsExactly("median_amount")
        fromJson.dataset.name.assert().isEqualTo(fromDto.dataset.name)
        fromJson.dataset.metrics.assert().isEqualTo(fromDto.dataset.metrics)
        fromJson.dataset.storage.assert().isEqualTo(fromDto.dataset.storage)

        val unreadableProtection = PublicationCodec.decode(
            baseDescriptor().copy(
                accessSources = listOf(
                    PublicationAccessSource(
                        alias = "o",
                        context = "shop",
                        aggregate = "order",
                        policyMode = "declarative",
                        policyRule = "{}",
                    ),
                ),
            ),
        ) as DecodedPublication.Withheld
        unreadableProtection.protection.assert().isTrue()

        val unavailableByStorage = PublicationCodec.unavailable(
            descriptor.datasetName,
            descriptor.storage,
            "unavailable-reason",
        )
        unavailableByStorage.datasetName.assert().isEqualTo(descriptor.datasetName)
        unavailableByStorage.unavailable.assert().isEqualTo("unavailable-reason")
    }

    @Test
    fun `decode handles blank optional fields and incomplete semantics cleanly`() {
        fun string(semantic: PublicationSemantic) = PublicationField(types = listOf("string"), semantic = semantic)
        val descriptor = baseDescriptor(
            fields = mapOf(
                "tenant_id" to PublicationField(types = listOf("string"), group = " ", nullable = false),
                "amount" to PublicationField(
                    types = listOf("decimal"),
                    semantic = PublicationSemantic("MONEY", currency = " ", currencyField = " "),
                ),
                "fmt" to string(PublicationSemantic("TEMPORAL_FORMATTED", pattern = " ")),
                "dur" to PublicationField(types = listOf("integer"), semantic = PublicationSemantic("DURATION")),
                "ref_blank_ctx" to string(
                    PublicationSemantic("REFERENCE", contextName = " ", aggregateName = "order"),
                ),
                "ref_blank_agg" to string(
                    PublicationSemantic("REFERENCE", contextName = "shop", aggregateName = " "),
                ),
                "ref_blank_tenant" to string(
                    PublicationSemantic("REFERENCE", contextName = "shop", aggregateName = "order", tenantField = " "),
                ),
            ),
            metrics = listOf(
                PublicationMetric(name = "cnt", metric = "count", group = " "),
                PublicationMetric(name = "dc_missing", metric = "distinct_count", field = " "),
                PublicationMetric(name = "p_missing_field", metric = "percentile", field = " ", quantile = 0.5),
            ),
        ).copy(
            identity = " ",
            eventTime = " ",
            description = " ",
            unavailable = " ",
            storage = PublicationStorage(backend = " ", table = "wow_datasets.t", deduplicate = " "),
        )
        val servable = served(descriptor)
        servable.dataset.identity.assert().isNull()
        servable.dataset.eventTime.assert().isNull()
        servable.dataset.description.assert().isNull()
        servable.dataset.unavailable.assert().isNull()
        servable.dataset.fieldGroups.assert().isEmpty()
        servable.skippedMetrics.assert().containsExactly("dc_missing", "p_missing_field")
    }

    @Test
    fun `decode parses kebab-case access modes and joinKind fallbacks`() {
        val descriptor = baseDescriptor().copy(
            accessSources = listOf(
                PublicationAccessSource(
                    alias = "c",
                    context = "crm",
                    aggregate = "customer",
                    joinKind = "LEFT",
                    role = "",
                    accessMode = "mask-columns",
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                ),
                PublicationAccessSource(
                    alias = "i",
                    context = "inv",
                    aggregate = "item",
                    joinKind = "INNER",
                    role = "",
                    accessMode = "",
                    accessColumnPrefix = "__access_i_",
                    rawAccessColumn = "__access_i__raw",
                ),
            ),
        )
        val servable = served(descriptor)
        servable.dataset.scope.accessSources.map { it.role to it.mode }.assert().containsExactly(
            DatasetAccessSourceRole.LEFT to DatasetJoinAccessMode.MASK_COLUMNS,
            DatasetAccessSourceRole.INNER to DatasetJoinAccessMode.RESTRICT,
        )
    }

    @Test
    fun `uncompilable typed schema is withheld before serving while untyped and unavailable publications stay servable`() {
        val tenant = "tenant_id" to PublicationField(types = listOf("string"))
        fun withFields(vararg fields: Pair<String, PublicationField>) =
            baseDescriptor(fields = mapOf(tenant, *fields))
        val uncompilable = listOf(
            "masked integer without redact" to withFields(
                "salary" to PublicationField(
                    types = listOf("integer"),
                    sensitive = PublicationSensitivity("confidential", keepSuffix = 2),
                ),
            ),
            "array without items" to withFields("tags" to PublicationField(kind = "array")),
            "scalar without types" to withFields("label" to PublicationField(kind = "scalar")),
            "money semantic on string" to withFields(
                "amount" to PublicationField(
                    types = listOf("string"),
                    semantic = PublicationSemantic("MONEY", currency = "USD"),
                ),
            ),
            "conflicting scalar and nested path" to withFields(
                "a" to PublicationField(types = listOf("string")),
                "a.b" to PublicationField(types = listOf("string")),
            ),
            "typed publication with untyped masked field" to withFields(
                "secret" to PublicationField(sensitive = PublicationSensitivity("confidential")),
            ),
        )
        uncompilable.forEach { (label, descriptor) ->
            val withheld = PublicationCodec.decode(descriptor) as DecodedPublication.Withheld
            withheld.protection.assert().describedAs(label).isFalse()
        }

        // Fully untyped publication (no field states kind, types, or items) stays servable.
        val untyped = baseDescriptor(
            fields = mapOf(
                "tenant_id" to PublicationField(),
                "phone" to PublicationField(sensitive = PublicationSensitivity("confidential")),
            ),
        )
        (PublicationCodec.decode(untyped) is DecodedPublication.Servable).assert().isTrue()

        // Unavailable publication preserves its unavailable reason rather than turning into an unreadable refusal.
        val unavailable = uncompilable.first().second.copy(unavailable = "needs revision")
        served(unavailable).dataset.unavailable.assert().isEqualTo("needs revision")
    }

    @Test
    fun `redact decodes to QueryMask REDACT across string, integer, and decimal fields`() {
        fun redacted(type: String) = PublicationField(
            types = listOf(type),
            sensitive = PublicationSensitivity("confidential", redact = true),
        )
        val descriptor = baseDescriptor(
            fields = mapOf(
                "tenant_id" to PublicationField(types = listOf("string")),
                "ssn" to redacted("string"),
                "salary" to redacted("integer"),
                "bonus" to redacted("decimal"),
            ),
        )
        val fromJson = decodeJson(WowJson.mapper.writeValueAsString(descriptor)) as DecodedPublication.Servable
        listOf("ssn", "salary", "bonus").forEach { col ->
            val rule = (
                fromJson.dataset.declaration.fields.getValue(QueryField(col)).maskRule as DeclarationValue.Set
                ).value
            rule.mask.assert().describedAs(col).isEqualTo(QueryMask.REDACT)
        }
    }

    @Test
    fun `a parse failure is named by its class and place, never by the text of the payload`() {
        val marker = "SECRET-RAW-MARKER-4419"
        val unreadable = assertThrows<IllegalStateException> {
            CatalogFeedReading.read("""{"broken": $marker}""".toByteArray())
        }
        unreadable.message.assert().contains("tools.jackson.").doesNotContain(marker)
        unreadable.cause.assert().isNull()

        fun failure(loc: TokenStreamLocation?) = object : JacksonException("secret-text", loc, null) {}

        val unknown = ContentReference.unknown()
        fun loc(bytes: Long = -1L, chars: Long = -1L, line: Int = -1, col: Int = -1) =
            TokenStreamLocation(unknown, bytes, chars, line, col)

        parseFailureReason(failure(loc(10L, 5L, 2, 7)))
            .assert().endsWith(" at line 2, column 7").doesNotContain("secret-text")
        parseFailureReason(failure(loc(line = 4)))
            .assert().endsWith(" at line 4").doesNotContain("secret-text")
        parseFailureReason(failure(loc(col = 5)))
            .assert().endsWith(" at column 5").doesNotContain("secret-text")
        parseFailureReason(failure(loc(bytes = 42L)))
            .assert().endsWith(" at byte offset 42").doesNotContain("secret-text")
        parseFailureReason(failure(loc(chars = 19L)))
            .assert().endsWith(" at char offset 19").doesNotContain("secret-text")
        parseFailureReason(failure(TokenStreamLocation.NA))
            .assert().doesNotContain(" at ").doesNotContain("secret-text")
        parseFailureReason(failure(null))
            .assert().doesNotContain(" at ").doesNotContain("secret-text")
        parseFailureReason(IllegalStateException("secret-text"))
            .assert().isEqualTo(IllegalStateException::class.java.name)
    }
}

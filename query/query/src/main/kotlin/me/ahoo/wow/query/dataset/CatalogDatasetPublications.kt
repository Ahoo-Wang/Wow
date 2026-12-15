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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode

/**
 * Storage-neutral wire DTOs and [QueryDataset] conversion for the analytics catalog's publication feed
 * (`GET /analytics-catalog/publications`) and its on-disk Last-Known-Good (LKG) snapshot.
 */
@InternalWowApi
@OptIn(ExperimentalWowApi::class, WowSpi::class)
object CatalogDatasetPublications {
    const val DEFAULT_CHANNEL: String = "stable"
    const val STATUS_PUBLISHED: String = "PUBLISHED"
    const val STATUS_NEEDS_REVISION: String = "NEEDS_REVISION"
    const val STATUS_RETIRED: String = "RETIRED"
    const val DEDUPLICATE_NONE: String = "NONE"

    private val VALUE_TYPES: Map<String, QueryValueType> = listOf(
        QueryValueType.STRING,
        QueryValueType.INTEGER,
        QueryValueType.DECIMAL,
        QueryValueType.BOOLEAN,
    ).associateBy { it.value }

    /** Wire envelope returned by `GET /analytics-catalog/publications`. */
    @InternalWowApi
    data class Feed(
        val channel: String = DEFAULT_CHANNEL,
        val cursor: Long = 0L,
        val incremental: Boolean = false,
        val datasets: List<Descriptor> = emptyList(),
    )

    /** Wire DTO for one active resolved dataset descriptor in the catalog publication feed. */
    @InternalWowApi
    data class Descriptor(
        val name: String,
        val context: String,
        val dataset: String,
        val title: String? = null,
        val schema: Schema = Schema(),
        val scope: Scope = Scope(),
        val identity: String? = null,
        val eventTime: String? = null,
        val storage: Storage = Storage(),
        val accessSources: List<AccessSource> = emptyList(),
        val metrics: List<Metric> = emptyList(),
        val catalogVersion: Int = 0,
        val channel: String = DEFAULT_CHANNEL,
        val etag: String = "",
        val status: String = STATUS_PUBLISHED,
        val servingMode: String = "CATALOG_HOSTED",
        val unavailable: String? = null,
        val tags: Set<String> = emptySet(),
        val updatedAt: Long = 0L,
    ) {
        val aggregateType: AggregateType get() = AggregateType(context, dataset)
    }

    @InternalWowApi
    data class Schema(val fields: Map<String, Field> = emptyMap())

    @InternalWowApi
    data class Field(
        val kind: String? = null,
        val types: List<String> = emptyList(),
        val nullable: Boolean? = null,
        val title: String? = null,
        val description: String? = null,
        val semantic: Semantic? = null,
        val items: Field? = null,
        val sensitive: Sensitivity? = null,
    )

    @InternalWowApi
    data class Semantic(
        val type: String = "",
        val contextName: String? = null,
        val aggregateName: String? = null,
    )

    @InternalWowApi
    data class Sensitivity(
        val level: String? = null,
        val keepPrefix: Int = 0,
        val keepSuffix: Int = 0,
    )

    @InternalWowApi
    data class Scope(
        val tenant: String? = null,
        val owner: String? = null,
        val space: String? = null,
        val tenantless: Boolean = false,
    )

    @InternalWowApi
    data class Storage(
        val backend: String = "",
        val table: String = "",
        val deduplicate: String = DEDUPLICATE_NONE,
    )

    @InternalWowApi
    data class AccessSource(
        val alias: String = "",
        val context: String = "",
        val aggregate: String = "",
        val joinKind: String = "INNER",
        val accessColumnPrefix: String? = null,
        val rawAccessColumn: String? = null,
    )

    @InternalWowApi
    data class Metric(
        val name: String = "",
        val title: String? = null,
        val description: String? = null,
        val metric: String = "",
        val field: String? = null,
    )

    /** On-disk Last-Known-Good (LKG) publication snapshot for cold-start resilience when the catalog is unreachable. */
    @InternalWowApi
    data class LkgSnapshot(
        val channel: String = DEFAULT_CHANNEL,
        val cursor: Long = 0L,
        val savedAt: Long = 0L,
        val datasets: List<Descriptor> = emptyList(),
    )

    /** Converts a storage-neutral catalog publication [descriptor] into a runtime [QueryDataset]. */
    fun toQueryDataset(descriptor: Descriptor): QueryDataset {
        val dataset = QueryDataset.of(descriptor.aggregateType) {
            applyScope(this, descriptor.scope)
            descriptor.identity?.takeIf(String::isNotBlank)?.let(::identity)
            descriptor.eventTime?.takeIf(String::isNotBlank)?.let(::eventTime)
            descriptor.title?.let(::title)
            storage(buildStorageNode(descriptor.storage))
            // Trusted catalog endpoint boundary: catalog compiled protection from wow_catalog lineage.
            lineage(QueryDatasetLineage.DECLARED)
            applyFields(this, descriptor.schema.fields)
        }
        return descriptor.unavailable?.takeIf(String::isNotBlank)?.let(dataset::withUnavailable) ?: dataset
    }

    private fun applyScope(builder: QueryDatasetBuilder, scope: Scope) {
        scope.tenant?.takeIf(String::isNotBlank)?.let(builder::tenant) ?: builder.tenantless()
        scope.owner?.takeIf(String::isNotBlank)?.let(builder::owner)
        scope.space?.takeIf(String::isNotBlank)?.let(builder::space)
    }

    private fun buildStorageNode(storage: Storage): ObjectNode = WowJson.mapper.createObjectNode().apply {
        storage.backend.takeIf(String::isNotBlank)?.let { put(QueryDataset.STORAGE_BACKEND, it) }
        storage.table.takeIf(String::isNotBlank)?.let { put("table", it) }
        if (storage.deduplicate.isNotBlank() && storage.deduplicate != DEDUPLICATE_NONE) {
            put("deduplicate", storage.deduplicate)
        }
    }

    private fun applyFields(builder: QueryDatasetBuilder, fields: Map<String, Field>) {
        fields.forEach { (fieldName, declared) ->
            builder.field(fieldName) { declareField(this, declared) }
            val sensitive = declared.sensitive ?: return@forEach
            val level = sensitive.level?.let(::parseSensitivityLevel) ?: return@forEach
            builder.sensitive(fieldName, level, QueryMask.Keep.of(sensitive.keepPrefix, sensitive.keepSuffix))
        }
    }

    private fun declareField(builder: QueryFieldDeclarationBuilder, declared: Field) {
        declared.kind?.let(::parseKind)?.let(builder::kind)
        val types = declared.types.mapNotNull { VALUE_TYPES[it.lowercase()] }
        if (types.isNotEmpty()) builder.types(*types.toTypedArray())
        declared.nullable?.let(builder::nullable)
        declared.title?.let(builder::title)
        declared.description?.let(builder::description)
        declared.items?.let { item -> builder.items { declareField(this, item) } }
        applySemantic(builder, declared.semantic)
    }

    private fun applySemantic(builder: QueryFieldDeclarationBuilder, semantic: Semantic?) {
        when (semantic?.type) {
            "TEMPORAL_DATE" -> builder.semantic(Temporal.Date)
            "REFERENCE" -> {
                val contextName = semantic.contextName
                val aggregateName = semantic.aggregateName
                if (!contextName.isNullOrBlank() && !aggregateName.isNullOrBlank()) {
                    builder.reference(contextName, aggregateName)
                }
            }
        }
    }

    private fun parseKind(raw: String): QueryValueKind? =
        WireNames.entryOf<QueryValueKind>(raw.lowercase())
            ?: QueryValueKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

    private fun parseSensitivityLevel(raw: String): SensitivityLevel? =
        WireNames.entryOf<SensitivityLevel>(raw.lowercase())
            ?: SensitivityLevel.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
}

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

package me.ahoo.wow.elasticsearch.query.schema

import co.elastic.clients.elasticsearch._types.mapping.Property
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.elasticsearch.query.ElasticsearchIndexMapping
import me.ahoo.wow.elasticsearch.query.ElasticsearchMappedField
import me.ahoo.wow.elasticsearch.query.ElasticsearchSchedulePaths
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageType
import me.ahoo.wow.query.schema.QueryValueSchema

/**
 * The bindings of a snapshot's schedules: `schedules`, `schedules.{key}` and `schedules.{key}.<part>`. They are read of
 * the `nested` array of `{key, rule}` every snapshot index maps, never of the keys its documents hold, so a key is
 * filtered and sorted by from the first start, before anything is scheduled under it (#10753).
 *
 * The path a schedule binds to keeps its key (`schedules.pay.millis`), which no field of the index is named:
 * [ElasticsearchSchedulePaths] compiles it to the entry of that key. Two keys are so two fields to the core, though
 * both are read of `schedules.rule.millis`. The binding's scope is the nested array; it is a fact of the storage and
 * asks no `element-match` of a query, as the logical value is a map and no array.
 *
 * An index whose `schedules` are not that array (an earlier layout, kept under `ddl: none`) binds none of it: a query
 * of a schedule is refused rather than answered of the wrong fields.
 */
internal object ElasticsearchScheduleBindings {
    /**
     * What a part of a rule executes. No aggregation: a bucket or a metric reads `schedules.rule.<part>` of every entry
     * of a record, whatever its key, and no source of a composite aggregation takes a key to filter them by.
     */
    private val PART_CAPABILITIES = listOf(
        QueryCapability.PRESENCE,
        QueryCapability.EXACT_MATCH,
        QueryCapability.LITERAL_MATCH,
        QueryCapability.RANGE,
        QueryCapability.SORT,
        QueryCapability.CURSOR_SORT,
    )

    /** Whether [path], logical or stored (both name it so), is the schedules of a snapshot or lies under them. */
    fun covers(model: QueryModel, path: QueryPathTemplate): Boolean = model == QueryModel.SNAPSHOT &&
        (path.segments.firstOrNull() as? QueryPathSegment.Property)?.name == ElasticsearchSchedulePaths.SCHEDULES

    /** What [mapping] proves of [path], a path the schedules [covers], whose logical value is [value]. */
    fun of(
        mapping: ElasticsearchIndexMapping,
        path: QueryPathTemplate,
        value: QueryValueSchema,
    ): Map<QueryCapability, QueryFieldBindingTemplate> {
        val schedules = mapping.fields[ElasticsearchSchedulePaths.SCHEDULES]?.takeIf { it.kind == Property.Kind.Nested }
            ?: return emptyMap()
        return when (path.segments.size) {
            1 -> mapOf(QueryCapability.PRESENCE to binding(path, schedules, scope = null))
            2 -> mapOf(QueryCapability.PRESENCE to binding(path, schedules))
            else -> {
                val part = path.segments
                    .drop(2)
                    .joinToString(".") { (it as? QueryPathSegment.Property)?.name.orEmpty() }
                val mapped = mapping.fields[ElasticsearchSchedulePaths.rulePath(part)] ?: return emptyMap()
                PART_CAPABILITIES.filter { mapped.supports(it, value) }.associateWith { binding(path, mapped) }
            }
        }
    }

    private fun binding(
        path: QueryPathTemplate,
        mapped: ElasticsearchMappedField,
        scope: QueryField<*>? = SCOPE,
    ): QueryFieldBindingTemplate =
        QueryFieldBindingTemplate(path, setOf(QueryStorageType(mapped.kind.jsonValue())), scope)

    private val SCOPE: QueryField<*> = QueryField(ElasticsearchSchedulePaths.SCHEDULES)
}

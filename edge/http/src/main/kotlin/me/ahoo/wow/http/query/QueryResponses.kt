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

package me.ahoo.wow.http.query

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.query.schema.QueryModelRef
import tools.jackson.databind.node.ObjectNode

/** A query model of an aggregate type: the `{model}` of its route. */
internal data class QueryTarget(val type: AggregateType, val model: String) {
    val ref: QueryModelRef
        get() = when (model) {
            QueryRoutes.SNAPSHOT -> QueryModelRef.Snapshot(type)
            QueryRoutes.EVENTS -> QueryModelRef.Events(type)
            else -> error("Unknown query model [$model] for [$type].")
        }
}

/**
 * One dataset of `GET /wow/dataset`: its name (`{context}.{dataset}`), title, optional description/version/tags, and
 * authoritative query route [path].
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class DatasetEntry(
    val name: String,
    val context: String,
    val dataset: String,
    val title: String?,
    val path: String,
    val description: String? = null,
    val version: String? = null,
    val tags: List<String>? = null,
)

/** What `GET /wow/dataset` answers: the datasets the caller sees. */
internal data class DatasetList(val datasets: List<DatasetEntry>)

/** What a `kind: "aggregate"` query answers: its rows, one per group. */
internal data class AggregationResult(val rows: List<ObjectNode>)

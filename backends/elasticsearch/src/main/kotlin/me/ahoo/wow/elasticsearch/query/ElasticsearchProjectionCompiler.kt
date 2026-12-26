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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.core.search.SourceFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.RecordProjection
import tools.jackson.databind.node.ObjectNode

/**
 * A query's projection in two steps. Whatever keeps any of the documents' payload, a snapshot's state or a stream's
 * events, reads the whole `_source`: given a source filter, Elasticsearch writes the `_source` anew with its decimals
 * as doubles, so `2.50` would read as `2.5` and a number of more digits than a double's as another one. The other
 * fields of a record hold strings, integers and booleans only, which a filter keeps as they are, so a projection
 * without the payload leaves it on the server ([compile]). The record read is then projected exactly ([project]) by
 * [RecordProjection], the reference semantics.
 */
internal object ElasticsearchProjectionCompiler {
    /**
     * The source filter of [projection]; null, for the whole `_source`, where it keeps any of the documents' field
     * [payload], the one that may hold a decimal. It names whole top-level fields: a part of one is stored elsewhere
     * than the record shows it where the document's shape is its own, as a schedule is an entry of an array rather than
     * the value of its key, so the record is first rebuilt of the whole field and then projected.
     */
    fun compile(projection: Projection, payload: String, admitted: AdmittedQuery<*>): SourceFilter? {
        if (projection.include.isEmpty()) {
            val dropped = projection.exclude.any { admitted.physicalPath(it) == payload }
            return if (dropped) SourceFilter.of { it.excludes(payload) } else null
        }
        val fields = projection.include.map { admitted.physicalPath(it).substringBefore('.') }.distinct()
        return if (payload in fields) null else SourceFilter.of { it.includes(fields) }
    }

    /** [record], read through [compile]'s source filter, with only what [admitted]'s projection keeps. */
    fun project(admitted: AdmittedQuery<Queryable<*>>, record: ObjectNode): ObjectNode {
        val projection = admitted.query.projection
        fun paths(fields: List<QueryField<*>>) = fields.map { admitted.field(it).logicalField.path.split('.') }
        return RecordProjection.project(record, paths(projection.include), paths(projection.exclude))
    }
}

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

import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.resolve.ResolvedField

internal object ElasticsearchSortCompiler {
    /**
     * Each sort at its admitted physical field, missing values first ascending and last descending, and through the
     * nested mapping its binding lies in ([ResolvedField.physicalScope]). A part of a schedule sorts by the entry of its
     * key alone ([ElasticsearchSchedulePaths]): a record without that key sorts as missing, and two keys are two sorts
     * of one field, told apart by the entry each filters.
     */
    fun compile(sort: List<Sort>, admitted: AdmittedQuery<*>): List<SortOptions> = sort.map {
        val resolved = admitted.field(it.field)
        val path = admitted.physicalPath(it.field)
        val schedule = ElasticsearchSchedulePaths.of(path)
        SortOptions.of { sortBuilder ->
            sortBuilder.field { fieldBuilder ->
                fieldBuilder.field(schedule?.part?.let(ElasticsearchSchedulePaths::rulePath) ?: path)
                    .order(it.direction.toSortOrder())
                    .missing(if (it.direction == Sort.Direction.ASC) "_first" else "_last")
                resolved.physicalScope?.let { scope ->
                    fieldBuilder.nested { nested ->
                        schedule?.let { entry -> nested.filter(ElasticsearchSchedulePaths.entry(entry.key)) }
                        nested.path(scope.path)
                    }
                }
                fieldBuilder
            }
        }
    }

    fun Sort.Direction.toSortOrder(): SortOrder {
        return when (this) {
            Sort.Direction.ASC -> SortOrder.Asc
            Sort.Direction.DESC -> SortOrder.Desc
        }
    }
}

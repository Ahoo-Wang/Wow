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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.admission.AdmittedQuery

/**
 * Pure access plan for a wide-table dataset's governed sources: partitions active sources into [masks]
 * (`LEFT + MASK_COLUMNS`, bound before row sources so left-to-right SQL parameter order stays exact) and [rows]
 * (`PRIMARY`, `INNER`, `LEFT + RESTRICT`), pairs every source with its explicit [SourceGrant] from
 * [AdmittedQuery.grantOf], and separates out the [residual] caller filter.
 *
 * An access plan compiles only when every governed source has a grant; any missing grant fails closed via
 * [AdmittedQuery.grantOf].
 */
@InternalWowApi
class DatasetAccessPlan(
    val masks: List<Pair<QueryDatasetAccessSource, SourceGrant>>,
    val rows: List<Pair<QueryDatasetAccessSource, SourceGrant>>,
    val residual: FilterExpression,
) {
    /** Whether the dataset declares no governed (non-`REFERENCE_ONLY`) access sources. */
    val isEmpty: Boolean
        get() = masks.isEmpty() && rows.isEmpty()

    @InternalWowApi
    companion object {
        /** Builds the [DatasetAccessPlan] for [dataset] and [admitted], failing closed if any active source has no grant. */
        fun of(
            dataset: QueryDataset?,
            admitted: AdmittedQuery<*>,
            filter: FilterExpression = (admitted.query as? FilterCapable<*>)?.filter ?: MatchAllFilter,
        ): DatasetAccessPlan {
            val sources = dataset?.scope?.accessSources
                ?.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
                .orEmpty()
            if (sources.isEmpty()) {
                return DatasetAccessPlan(emptyList(), emptyList(), filter)
            }
            val (_, remaining) = DatasetAccessSql.extractSourceRestrictions(filter)
            val (maskSources, rowSources) = sources.partition(DatasetAccessSql::isMaskSource)
            return DatasetAccessPlan(
                masks = maskSources.map { it to admitted.grantOf(it.alias) },
                rows = rowSources.map { it to admitted.grantOf(it.alias) },
                residual = remaining,
            )
        }
    }
}

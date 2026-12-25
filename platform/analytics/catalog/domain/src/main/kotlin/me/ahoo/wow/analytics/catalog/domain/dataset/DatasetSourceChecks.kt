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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceStatus
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** Source usability and governance checks shared by [DatasetBinder] and [DatasetRollupBinder]. */
internal object DatasetSourceChecks {
    private const val POLICY_RULE = "policy"
    private const val ACCESS_ATTR_PREFIX = "access_"

    /**
     * A Wow source's `access` when its service says the default rule reads its aggregate's rows (`wow_catalog`): the
     * one value that does. Any other, unknown or misspelled, a pre-release row's `DEFAULT` among them, reads as a
     * policy's ([governs]).
     */
    private const val DEFAULT_RULE = "default"

    /** Whether [state] is a Wow table whose aggregate's rows an access policy decides. */
    fun governs(state: SourceState): Boolean =
        state.exists && state.kind == SourceKind.WOW && state.enrichment?.access != DEFAULT_RULE

    /**
     * Why the catalog's source [id] ([state]) is not one a dataset reads, or null when it is; with [approvedOnly], one
     * an approver has not approved is not either.
     */
    fun unusable(id: String, state: SourceState?, approvedOnly: Boolean): String? = when {
        state == null || !state.exists -> "The catalog has no source $id."
        state.missing -> "The source $id's table is gone."
        state.governedUntrusted() -> governedProblem(id, state)
        state.unsupportedReadProblem(id) != null -> state.unsupportedReadProblem(id)
        state.status == SourceStatus.DRAFT -> "The source $id is a draft: it is reviewed first."
        approvedOnly && !state.approved -> "The source $id awaits an approver's approval."
        unbindableGoverned(state) -> governedProblem(id, state)
        else -> null
    }

    /** Whether [state] is a source the catalog may never read, as opposed to one temporarily absent or under review. */
    fun unbindable(state: SourceState): Boolean =
        state.unsupportedReadProblem("") != null || unbindableGoverned(state)

    private fun unbindableGoverned(state: SourceState): Boolean {
        if (state.governedUntrusted()) return true
        if (!governs(state)) return false
        val enrichment = state.enrichment ?: return true
        if (enrichment.access != POLICY_RULE) return true
        if (enrichment.accessAttributes.isEmpty()) return true
        val attrs = enrichment.accessAttributes.map { "$ACCESS_ATTR_PREFIX${it.name}" }
        return !DatasetLineage.hasDescribedAccessColumns(state, attrs)
    }

    /**
     * Why the governed Wow source [id] ([state]) cannot be bound into a catalog-hosted dataset:
     * distinguishes missing physical `access`/`access_*` columns or unlisted `wow_catalog` columns from sources
     * without usable row-level policy projection metadata.
     */
    fun governedProblem(id: String, state: SourceState): String {
        if (state.governedUntrusted()) {
            return "The source $id is read by no dataset while that holds: ${state.policyClaims().joinToString(" ")}"
        }
        val enrichment = state.enrichment
        val aggregate = enrichment?.let { "${it.context}.${it.aggregate}" } ?: "its aggregate"
        if (enrichment?.access == POLICY_RULE && enrichment.accessAttributes.isNotEmpty()) {
            val attrs = enrichment.accessAttributes.map { "$ACCESS_ATTR_PREFIX${it.name}" }
            return DatasetLineage.accessColumnProblem(id, state, aggregate, attrs)
        }
        val why = if (enrichment?.access.isNullOrEmpty()) {
            "its wow_catalog row does not say whether an access policy decides the rows of $aggregate, which reads " +
                "as one does: that service's Sink says so when its node runs the query engine"
        } else {
            "the access policy of $aggregate decides its rows"
        }
        return "The source $id cannot be read by the catalog's datasets: $why, and only the service that owns " +
            "$aggregate can evaluate the policy. Serve this dataset from that service instead: a dataset file bound " +
            "to $aggregate (scope.access)."
    }
}

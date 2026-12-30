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

@file:OptIn(ExperimentalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization

/** What a caller may know of a dataset: that there is none, that it cannot be read now, or which of its columns. */
sealed interface DatasetRead {
    /**
     * The caller is told what it is told of a dataset that does not exist, whether there is none or the caller may not
     * read it: it learns nothing of the difference.
     */
    data object Refused : DatasetRead

    /** The caller may read the dataset, whose queries are refused now for [reason]. */
    data class Unavailable(val reason: String) : DatasetRead

    /** The caller reads the dataset's rows, all but the values of the [denied] columns. */
    data class Readable(val denied: Set<String> = emptySet()) : DatasetRead
}

/** Decides what a caller may know of a dataset, by its id (`<context>.<name>`), as the dataset's queries decide it. */
fun interface DatasetReads {
    /** What [caller] may know of [dataset]. Whoever cannot decide it throws: nothing is read of the dataset then. */
    suspend fun of(dataset: String, caller: Caller): DatasetRead
}

/**
 * [DatasetReads] by what guards this node's dataset queries, asked in the order a query asks them: that the node serves
 * the dataset ([datasets]), that the caller sees it ([visibility]), that no read authorizer refuses its descriptor
 * ([readAuthorizer], [QueryType.DESCRIBE]), and what the enterprise's policy leaves of it ([policyResolver]), which is
 * not asked of a [service][Caller.service], as its queries do not ask it.
 *
 * It answers for a row's actions, which show that a row holds the id of something, and act on it. So it refuses where
 * the policy lets no row be read: one whose row filter holds for none, however it is put together ([deniesAll]), one
 * that answers in groups alone ([DatasetPolicyDecision.minGroupCount]), and one that names a column the dataset does not
 * have, as a query does; and it denies each column whose value the policy hides in any way. A failure of an authorizer
 * or a policy is thrown, not taken for an answer.
 */
internal class CatalogDatasetReads(
    private val datasets: QueryDatasets,
    private val visibility: DatasetVisibility,
    private val readAuthorizer: ReadAuthorizer,
    private val policyResolver: DatasetPolicyResolver,
) : DatasetReads {
    override suspend fun of(dataset: String, caller: Caller): DatasetRead {
        val served = nameOf(dataset)?.let { datasets[it] } ?: return DatasetRead.Refused
        if (!visibility.visible(served, QueryCaller.of(caller, QueryEntry.HTTP))) return DatasetRead.Refused
        val read = ReadAction.of(QueryModelRef.Dataset(served.name), QueryType.DESCRIBE, QueryEntry.HTTP)
        if (readAuthorizer.authorize(caller, read) is Authorization.Denied) return DatasetRead.Refused
        val denied = if (caller.service) {
            emptySet()
        } else {
            deniedOf(policyResolver.resolve(caller, served, read), served) ?: return DatasetRead.Refused
        }
        // Said last: a caller that may not read the dataset is not told that there is one.
        return served.unavailable?.let(DatasetRead::Unavailable) ?: DatasetRead.Readable(denied)
    }

    /** The columns of [served] whose values [decision] hides; null when it lets the caller read no row. */
    private fun deniedOf(decision: DatasetPolicyDecision, served: QueryDataset): Set<String>? {
        val restricted = decision.columnActions.filterValues { it != ColumnAction.ALLOW }.keys
        val declared = served.declaration.fields.keys.mapTo(HashSet()) { it.path }
        return restricted.takeIf {
            decision.authorized &&
                (decision.minGroupCount ?: 0) <= 1 &&
                !deniesAll(decision.rowFilter, declared) &&
                declared.containsAll(restricted)
        }
    }

    /**
     * Whether [predicate], or its negation when [negated], holds for no row whatever the row's values are, read in
     * negation normal form as the dataset's queries read it: a comparison with a claim the caller does not hold, or of
     * an attribute that is no field of the dataset ([declared]), holds neither way, and any other may hold for some
     * row, so it denies nothing by itself.
     */
    private fun deniesAll(
        predicate: AccessPredicate,
        declared: Set<String>,
        negated: Boolean = false,
    ): Boolean = when (predicate) {
        AccessPredicate.Allowed -> negated
        AccessPredicate.Denied -> !negated
        AccessPredicate.Unknown -> true
        is AccessPredicate.Comparison -> predicate.attribute.name !in declared
        is AccessPredicate.Not -> deniesAll(predicate.predicate, declared, !negated)
        is AccessPredicate.AllOf -> if (negated) {
            predicate.predicates.all { deniesAll(it, declared, negated = true) }
        } else {
            predicate.predicates.any { deniesAll(it, declared) }
        }
        is AccessPredicate.AnyOf -> if (negated) {
            predicate.predicates.any { deniesAll(it, declared, negated = true) }
        } else {
            predicate.predicates.all { deniesAll(it, declared) }
        }
    }

    private fun nameOf(dataset: String): DatasetName? = try {
        DatasetName.parse(dataset)
    } catch (_: IllegalArgumentException) {
        null
    }
}

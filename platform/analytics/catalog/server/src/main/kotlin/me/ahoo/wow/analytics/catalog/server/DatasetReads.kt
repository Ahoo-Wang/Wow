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

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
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

    /**
     * The caller reads the dataset's rows, all but the values of the [denied] columns. [table] is the view those rows
     * are of (`<database>.<view>`), so the one published version this says anything of; null when it is not said.
     */
    data class Readable(val denied: Set<String> = emptySet(), val table: String? = null) : DatasetRead
}

/** Decides what a caller may know of a dataset, by its id (`<context>.<name>`), as the dataset's queries decide it. */
fun interface DatasetReads {
    /**
     * What [acting] may know of [dataset]: the caller [origin] in the tenant and scope its call acts in. The tenant may
     * be another than its own, by a target the service reserves, which opens less to it than to that tenant's callers:
     * so whoever decides is always told [origin]. Whoever cannot decide it throws: nothing is read of the dataset then.
     */
    suspend fun of(dataset: String, acting: Caller, origin: Caller): DatasetRead

    /** What [caller] may know of [dataset] where it acts as itself, in its own tenant and scope. */
    suspend fun of(dataset: String, caller: Caller): DatasetRead = of(dataset, caller, caller)
}

/**
 * [DatasetReads] by what guards this node's dataset queries, asked in the order a query asks them: that the node serves
 * the dataset ([datasets]), that the target the call names opens it ([opens]), that the caller sees it ([visibility]),
 * that the read authorizer allows its descriptor ([readAuthorizer], [QueryType.DESCRIBE]), and what the enterprise's
 * policy leaves of it ([policyResolver]), which is not asked of a [service][Caller.service], as its queries do not ask
 * it.
 *
 * It answers for the catalog's publications alone, each by the view it reads ([DatasetRead.Readable.table]), and for
 * what stands for one the node cannot serve now, which may name no view. Any other dataset the node serves, such as a
 * file's, which takes the place of the publication of its name, is refused before a guard is asked: what the guards say
 * of it is said of other rows than the publication's.
 *
 * It answers for a row's actions, which show that a row holds the id of something, and act on it. So it refuses where
 * the policy lets no row be read: one whose row filter holds for none, however it is put together ([deniesAll]), one
 * that answers in groups alone ([DatasetPolicyDecision.minGroupCount]), and one that names a column the dataset does not
 * have, as a query does; and it denies each column whose value the policy hides in any way. Of a dataset that cannot be
 * read now it asks the policy only whether it authorizes the caller, as a query does: no row is read, and what stands
 * for a publication may not declare the columns the policy names. A failure of an authorizer or a policy is thrown, not
 * taken for an answer.
 */
internal class CatalogDatasetReads(
    private val datasets: QueryDatasets,
    private val visibility: DatasetVisibility,
    private val readAuthorizer: ReadAuthorizer,
    private val policyResolver: DatasetPolicyResolver,
) : DatasetReads {
    override suspend fun of(dataset: String, acting: Caller, origin: Caller): DatasetRead {
        val served = nameOf(dataset)?.let { datasets[it] } ?: return DatasetRead.Refused
        // Of the catalog's publications alone, whose protection their declaration already holds: no file can state it.
        if (served.lineage != QueryDatasetLineage.DECLARED) return DatasetRead.Refused
        val table = tableOf(served)
        if (table == null && served.unavailable == null) return DatasetRead.Refused
        if (!opens(served, acting, origin)) return DatasetRead.Refused
        if (!visibility.visible(served, QueryCaller.of(acting, QueryEntry.HTTP))) return DatasetRead.Refused
        val read = ReadAction.of(QueryModelRef.Dataset(served.name), QueryType.DESCRIBE, QueryEntry.HTTP)
        if (readAuthorizer.authorize(acting, read) != Authorization.Allowed) return DatasetRead.Refused
        val decision = if (acting.service) null else policyResolver.resolve(acting, served, read)
        // Said last: a caller that may not read the dataset is not told that there is one.
        served.unavailable?.let { reason ->
            return if (decision?.authorized == false) DatasetRead.Refused else DatasetRead.Unavailable(reason)
        }
        val denied = if (decision == null) {
            emptySet()
        } else {
            deniedOf(decision, served) ?: return DatasetRead.Refused
        }
        return DatasetRead.Readable(denied, table)
    }

    /** The view [served] reads; null when it names none, as what stands for a publication never read here does. */
    private fun tableOf(served: QueryDataset): String? =
        served.storage.get(TABLE)?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)

    /**
     * Whether [served] is open where the caller [origin] acts as [acting], as it is to a query there: in its own tenant,
     * and anywhere to a caller that may act across scopes. In another tenant, which a target the service reserves names,
     * only when the owner it names holds the caller to that owner's rows ([restrictsToOwner]): that owner is all that
     * keeps it from the tenant's other rows.
     */
    private fun opens(served: QueryDataset, acting: Caller, origin: Caller): Boolean =
        origin.crossScope || acting.tenantId == origin.tenantId || restrictsToOwner(served, acting)

    /**
     * Whether the owner [acting] acts for holds its reads of [served] to that owner's rows, by the rule of the node's
     * queries (`OwnerRestrictions`), which is internal to Wow: of each governed primary source, whose policy decides the
     * owner of the rows, by the rule it carries. One of its tenant records no owner, and one whose policy another
     * service decides carries no rule, so neither does. Without such a source the default rule compares the owner, of a
     * dataset the [visibility] shows only where it has that column.
     */
    private fun restrictsToOwner(served: QueryDataset, acting: Caller): Boolean {
        val owner = acting.scope.ownerId ?: return false
        return served.scope.accessSources.filter { it.role == DatasetAccessSourceRole.PRIMARY }.all { source ->
            val rule = source.accessRule
            source.ownership == Ownership.OWNER && rule != null && requiresOwner(readOf(rule, acting), owner)
        }
    }

    /** What [rule], of a source whose rows belong to their owner, lets [acting] read: as an access policy of it does. */
    private fun readOf(rule: AccessRule, acting: Caller): AccessPredicate =
        accessPolicy(Any::class.java) {
            read(rule)
            write(denyAll())
        }.read(acting, Ownership.OWNER)

    /**
     * Whether [predicate] holds for no row of another owner than [owner], by its form: it compares the owner itself, in
     * one conjunct at least, or in every branch of a choice.
     */
    private fun requiresOwner(predicate: AccessPredicate, owner: String): Boolean = when (predicate) {
        is AccessPredicate.Comparison ->
            predicate.attribute == AccessAttribute.OWNER &&
                predicate.operator == AccessOperator.EQUAL && predicate.values == listOf(owner)
        is AccessPredicate.AllOf -> predicate.predicates.any { requiresOwner(it, owner) }
        is AccessPredicate.AnyOf ->
            predicate.predicates.isNotEmpty() && predicate.predicates.all { requiresOwner(it, owner) }
        else -> false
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

    private companion object {
        /** The key of a publication's storage that names the view it reads. */
        const val TABLE = "table"
    }
}

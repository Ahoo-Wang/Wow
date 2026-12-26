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

package me.ahoo.wow.query.admission

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.withUniqueSort
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.resolve.QueryResolver
import me.ahoo.wow.query.resolve.ResolvedField
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.aggregationTieKey
import me.ahoo.wow.query.schema.uniqueKey
import me.ahoo.wow.query.spec.SystemField
import java.time.Duration
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * A query that admission let through, with the entry it ran under, the execution [timeout] its budget gives and the
 * resolution of every field reference it carries. Only [QueryAdmission] creates it, so a [QueryBackend] cannot
 * receive a query that skipped admission.
 *
 * [query] is the normalized query in its original AST types. Every node of it that carries a field is a fresh
 * instance, and [field] / [systemField] answer that node's [ResolvedField] by identity: backends read resolutions
 * instead of looking fields up. A count ([me.ahoo.wow.api.query.CountQuery]) carries its effective limit, the
 * caller's or its budget's.
 */
@WowSpi
class AdmittedQuery<out Q : Any> internal constructor(
    val query: Q,
    /** The schema admission checked [query] against; the core reads its records, backends never do. */
    internal val schema: QueryModelSchema,
    val entry: QueryEntry,
    private val fields: IdentityHashMap<Any, ResolvedField>,
    /** Per-query freshness signal shared across derived copies of this admitted query (no silent default). */
    private val observedFreshness: AtomicReference<FreshnessSignal>,
    /**
     * How long the query may run, or `null` for no limit: the backend passes it to its storage
     * (`SET LOCAL statement_timeout`, `maxTimeMS`), and the core fails the query with [QueryTimeoutException] once it
     * is spent.
     */
    val timeout: Duration? = null,
    /** The client's resolved top-level filter before trusted admission conjuncts were ANDed on top. */
    internal val clientFilter: FilterExpression = MatchAllFilter,
    /** The trusted conjuncts admission appended, resolved as one filter and never shifted by client transforms. */
    private val trustedFilter: FilterExpression = MatchAllFilter,
    /** Explicit per-source access grants populated by admission for governed dataset sources. */
    private val sourceGrants: Map<String, SourceGrant> = emptyMap(),
    /** Per-query override set by a backend: `true` if answered provisionally from a missing table, `false` if present. */
    private val observedRebuilding: AtomicReference<Boolean?> = AtomicReference(null),
) {
    /** The query model the query was admitted against. */
    val model: QueryModel
        get() = schema.model

    /**
     * Whether the query was admitted against a [provisional][QueryModelSchema.provisional] schema, compiled for
     * storage that did not exist yet: a backend that finds the storage refuses it rather than run it on bindings the
     * storage never proved.
     */
    val provisional: Boolean
        get() = schema.provisional

    /**
     * Whether the query was admitted against a cold-start provisional schema whose backing log already holds commits,
     * or observed that condition during execution: counts are not exact and HTTP answers carry
     * `Wow-Freshness: rebuilding` (unless superseded by a higher-precedence signal such as parked entries).
     */
    @InternalWowApi
    val rebuilding: Boolean
        get() = observedRebuilding.get() ?: schema.rebuilding

    /** Effective [FreshnessSignal] for this query execution, combining sampled state with cold-start rebuilding. */
    @InternalWowApi
    val freshness: FreshnessSignal
        get() = if (rebuilding) observedFreshness.get().merge(FreshnessSignal.REBUILDING) else observedFreshness.get()

    /** Records that this specific query execution answered provisionally while its backing table was missing. */
    @InternalWowApi
    fun markRebuilding() {
        observedRebuilding.set(true)
        observedFreshness.updateAndGet { it.merge(FreshnessSignal.REBUILDING) }
    }

    /** Records that this specific query execution read the live table, overriding any stale provisional flag. */
    @InternalWowApi
    fun markPresent() {
        observedRebuilding.set(false)
    }

    /**
     * Explicit access decision for governed dataset source [alias]; fails closed when admission recorded no decision
     * for that source.
     */
    @InternalWowApi
    fun grantOf(alias: String): SourceGrant =
        sourceGrants[alias] ?: throw QueryExecutionException("Source [$alias] has no access decision.")

    /**
     * The tenants every record [query] matches must belong to, or `null` when its filter does not constrain the
     * tenant. An empty set means contradictory tenant conjuncts match no record.
     */
    @InternalWowApi
    val requiredTenants: Set<String>?
        get() = (query as? FilterCapable<*>)?.filter?.let(::tenantsRequiredBy)

    /**
     * The one tenant every record [query] matches belongs to, or `null` when [requiredTenants] does not narrow to a
     * single tenant (unconstrained, several tenants, or contradictory tenant conjuncts). An `OR` pins a tenant only
     * when every branch constrains to the same single tenant (or an enclosing `AND` intersects it down to one), so a
     * trusted cross-tenant query is never read as one tenant's. A backend whose order breaks ties by the tenant reads
     * that key as a constant under a pinned tenant: it orders nothing and bounds nothing.
     */
    @InternalWowApi
    val pinnedTenant: String?
        get() = requiredTenants?.singleOrNull()

    /**
     * The tenants [filter] requires of every record it matches: a single tenant, the union of an `OR` whose every
     * branch constrains the tenant, or the intersection of all tenant-constraining operands of an `AND`; `null` when
     * unconstrained.
     */
    private fun tenantsRequiredBy(filter: FilterExpression): Set<String>? = when (filter) {
        is TenantIdFilter -> setOf(filter.value)
        is OrFilter -> {
            val union = LinkedHashSet<String>()
            for (operand in filter.operands) {
                val branch = tenantsRequiredBy(operand) ?: return null
                union.addAll(branch)
            }
            union
        }
        is AndFilter ->
            filter.operands
                .mapNotNull(::tenantsRequiredBy)
                .reduceOrNull { left, right -> left intersect right }
        else -> null
    }

    /**
     * What a list or an offset page of [query] orders its records by after the query's own sort, so that the order is
     * total: the fields of the model's [unique key][uniqueKey] a cursor of that sort would append ([withUniqueSort]),
     * each at its physical path. They stand beside the query's sort, which is the caller's and whose fields a budget
     * and [Sort.MAX_FIELDS] count. Under a [pinned tenant][pinnedTenant] the key's tenant is left out, a constant that
     * orders nothing. Empty for a cursor, whose sort admission ends with the key already, and for a model without an
     * identity, whose ties are in no stated order.
     */
    @InternalWowApi
    val tieBreakers: List<Sort>
        get() {
            val sort = (query as? Queryable<*>)?.sort?.map { Sort(field(it.field).logicalField, it.direction) }
                ?: return emptyList()
            val constant = pinnedTenant?.let { schema.profile?.systemField(SystemField.TENANT_ID) }
            return sort.withUniqueSort(schema.uniqueKey().filterNot { it == constant }).drop(sort.size)
                .mapNotNull { tie -> sortedAt(tie.field)?.let { Sort(it, tie.direction) } }
        }

    /**
     * The physical fields that order the records an ANY, FIRST or LAST metric chooses among, after the metric's own
     * order ([aggregationTieKey]): a snapshot's aggregate id, then tenant; a stream's aggregate id, tenant and
     * version; a dataset's identity, then tenant. Empty for a model without an identity, whose ties are in no stated
     * order.
     */
    @InternalWowApi
    val aggregationTieKey: List<QueryField<*>>
        get() = schema.aggregationTieKey().mapNotNull(::sortedAt)

    /**
     * Where the store sorts by [key], a field of the model's unique key; `null` when it cannot (no SORT binding): the
     * rest of the key then orders the tie. A protected field, a dataset's tenant column, is one like any other: no
     * caller may sort by it, but without it the order is not total.
     */
    private fun sortedAt(key: QueryField<*>): QueryField<*>? =
        schema.field(key)?.binding(QueryCapability.SORT)?.physicalField

    /** The resolution of one field reference of [query], by the identity of its [QueryField] instance. */
    fun field(reference: QueryField<*>): ResolvedField = resolved(reference)

    /** The resolution of the system field a system-field filter of [query] (ID, TENANT_ID, DELETION, ...) targets. */
    fun systemField(filter: FilterExpression): ResolvedField = resolved(filter)

    /** The absolute physical path [reference] resolved to: where a backend reads the field. */
    fun physicalPath(reference: QueryField<*>): String = field(reference).physicalField.path

    /**
     * The physical paths of the record's fields a `SEARCH` may name with [capability], the descriptor's
     * `record.search.fields`: what a storage that searches the whole model by its fields searches for a `SEARCH` that
     * names none.
     */
    @InternalWowApi
    fun recordSearchPaths(capability: QueryCapability): List<String> =
        schema.recordSearchFields.mapNotNull { it.binding(capability)?.physicalField?.path }

    /** The physical path of the system field a system-field filter of [query] targets. */
    fun systemPath(filter: FilterExpression): String = systemField(filter).physicalField.path

    /** A node admission did not resolve is a backend defect; the node carries caller values, so it is not named. */
    private fun resolved(node: Any): ResolvedField = fields[node]
        ?: throw QueryExecutionException("A [${nodeName(node)}] node is not a node of this admitted query.")

    /** The name of [node]'s kind: a field is a [QueryField], whatever class implements it. */
    private fun nodeName(node: Any): String = if (node is QueryField<*>) "QueryField" else node.javaClass.simpleName

    /**
     * The same admission for a query the core derived from [query], such as the aggregation it sends a backend
     * after removing residual operators; [derived] must reuse this query's field nodes.
     */
    internal fun <D : Any> withQuery(
        derived: D
    ): AdmittedQuery<D> = AdmittedQuery(
        derived,
        schema,
        entry,
        fields,
        observedFreshness,
        timeout,
        clientFilter,
        trustedFilter,
        sourceGrants,
        observedRebuilding,
    )

    /**
     * The same admission with the client's filter replaced by [client] and the trusted admission conjuncts re-applied
     * unchanged on top; [client] must reuse this query's resolved field nodes.
     */
    internal fun <D : Any> withClientFilter(
        client: FilterExpression,
        rebuild: (FilterExpression) -> D,
    ): AdmittedQuery<D> {
        val combined = QueryResolver.normalizer.simplifyAnd(listOf(client, trustedFilter))
        return AdmittedQuery(
            rebuild(combined),
            schema,
            entry,
            fields,
            observedFreshness,
            timeout,
            client,
            trustedFilter,
            sourceGrants,
            observedRebuilding,
        )
    }

    /**
     * The same query under [timeout]: how admission applies its budget's timeout, and how trusted callers of
     * [QueryAdmission.Trusted] (conformance tests, tools) give one.
     */
    fun withTimeout(timeout: Duration?): AdmittedQuery<Q> = if (timeout == this.timeout) {
        this
    } else {
        AdmittedQuery(
            query,
            schema,
            entry,
            fields,
            observedFreshness,
            timeout,
            clientFilter,
            trustedFilter,
            sourceGrants,
            observedRebuilding,
        )
    }

    override fun toString(): String = "AdmittedQuery(entry=$entry, model=$model, query=$query)"
}

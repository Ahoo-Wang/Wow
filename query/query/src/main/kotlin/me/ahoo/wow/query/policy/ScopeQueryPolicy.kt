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

package me.ahoo.wow.query.policy

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.tenant.TenantPolicy
/**
 * Who each aggregate type belongs to besides its tenant, as the Manifest's
 * [AggregateManifest.ownership] says: [ScopeQueryPolicy] restricts a caller's queries by its owner only for an
 * [Ownership.OWNER] aggregate.
 */
@InternalWowApi
fun interface QueryOwnership {
    /** The ownership of [type]; [Ownership.OWNER] for a type no Manifest declares. */
    fun ownershipOf(type: AggregateType): Ownership

    @InternalWowApi
    companion object {
        /** Every aggregate belongs to its owner, the default. */
        @JvmField
        val OWNERS: QueryOwnership = QueryOwnership { Ownership.OWNER }

        /** The ownership of every aggregate [manifest] declares, the others [Ownership.OWNER]. */
        @JvmStatic
        fun of(manifest: Manifest): QueryOwnership {
            val tenants = manifest.contexts.flatMap { context ->
                context.aggregates.filter { it.ownership == Ownership.TENANT }
                    .map { AggregateType(context.name, it.name) }
            }.toSet()
            if (tenants.isEmpty()) {
                return OWNERS
            }
            return QueryOwnership { type -> if (type in tenants) Ownership.TENANT else Ownership.OWNER }
        }
    }
}

/**
 * The caller's scope as a [QueryPolicy], appended at admission step 2 to every query:
 *
 * - the tenant [tenants] gives the caller, when it gives one; else, for a [cross-tenant][QueryCaller.crossTenant]
 *   caller, its tenants (none for every tenant): a type whose tenant is fixed keeps its own;
 * - the default rule ([ScopeAccess]) of the [caller][QueryCaller.caller] in the scope it acts in
 *   ([AccessPolicies.defaultRuleOf] for aggregates, [AccessPolicies.datasetDefaultRuleOf] for datasets): of an
 *   aggregate type that [ownerships] says belongs to its owner, an owner equality when the scope names one (an
 *   owner-level caller), nothing for a caller that reaches its whole tenant, and that no owner is recorded for any
 *   other; and a space equality when the scope names a space. A dataset bound to an aggregate follows that aggregate's
 *   default rule; an unbound dataset is read by [Ownership.OWNER] ([AccessPolicies.UNBOUND_DATASET_OWNERSHIP]). The
 *   kernel holds a command to the same rule. It is the access rule of an aggregate without an access policy of its own:
 *   one with a policy ([AccessPolicies.governs]), and a dataset whose rows are such an aggregate's, read by that policy
 *   instead ([AccessQueryPolicy]). On the events, the owner and space compared are the aggregate's current ones each
 *   stream records among its access attributes (`access.owner`, `access.space`), not those of its commit: an
 *   aggregate's history shows to its owner of now, and a stream not yet stamped to no owner or space, nor as one
 *   without an owner;
 * - the deletion scope the model defaults to (a snapshot query sees active aggregates) unless the query states its
 *   own deletion filter. Admission's step 3 would add the same default; stating it here keeps the whole scope one
 *   audited policy.
 *
 * An HTTP caller is first checked again against the read side's rules over [tenants] and [crossTenant]
 * ([QueryTargets.recheck]), whoever built it. Trusted in-process code, which states no caller, is restricted by none of
 * them. A model that does not carry one of these fields rejects the filter at validation, so the scope fails closed
 * rather than being dropped: a dataset without an owner column answers no caller held to an owner, or to none.
 */
@InternalWowApi
class ScopeQueryPolicy(
    private val tenants: TenantPolicy = TenantPolicy.CALLERS,
    override val order: Int = ORDER,
    /**
     * Who each aggregate type belongs to besides its tenant ([QueryOwnership.of] the Manifest): no default, since both
     * the owner this policy restricts and the reserved targets' rule its [QueryTargets] checks read it (#8454).
     */
    private val ownerships: QueryOwnership,
    /**
     * What a reserved target of another tenant opens of each type ([AccessPolicies.ownerRestrictions], or
     * [OwnerRestrictions.BY_OWNERSHIP] with no policy): no default, since the reserved targets' rule its [QueryTargets]
     * checks reads it (#8499).
     */
    restrictions: OwnerRestrictions,
    crossTenant: Boolean = false,
    private val access: AccessPolicies = AccessPolicies.NONE,
) : QueryPolicy {
    /** The read side's scope rules, which an HTTP caller is checked against again. */
    private val targets = QueryTargets(tenants, ownerships, restrictions, crossTenant)

    override suspend fun evaluate(caller: QueryCaller, context: QueryContext<*>): FilterExpression {
        targets.recheck(context.ref, caller)
        val aggregate = context.ref.aggregate
        // Every query of an aggregate, trusted or not, is admitted here: a missing policy refused at the read is, and
        // so is one of the aggregate a dataset's rows are bound to.
        aggregate?.let(access::requireReadable)
        val dataset = (context.schema.profile as? DatasetQueryModelProfile)?.dataset
        val bound = dataset?.scope?.access?.aggregate
        bound?.let(access::requireReadable)
        // A governed primary source's policy decides its own rows' owner and space: never another aggregate's, nor those
        // of one this node hosts, whose own policy, or the default rule without one, is the one that holds.
        val primaryGoverned = dataset != null && access.primarySources(dataset).isNotEmpty()
        // An access policy of the aggregate's own decides its owner and space instead; so it does for a dataset of
        // the rows of an aggregate it governs. Without a policy, a bound dataset follows its aggregate's ownership,
        // and an unbound dataset is read by owner scope (AccessPolicies.datasetDefaultRuleOf).
        val rule = when {
            primaryGoverned -> AccessPredicate.Allowed
            dataset != null -> access.datasetDefaultRuleOf(dataset, ownerships, caller.caller)
            aggregate != null -> access.defaultRuleOf(aggregate, ownerships.ownershipOf(aggregate), caller.caller)
            else -> if (caller.caller == null) {
                AccessPredicate.Allowed
            } else {
                ScopeAccess.of(caller.caller, AccessPolicies.UNBOUND_DATASET_OWNERSHIP)
            }
        }
        val tenant = if (aggregate != null) tenants.queryTenantOf(aggregate, caller) else caller.tenantId
        val restrictions = buildList {
            (tenant?.let(::TenantIdFilter) ?: caller.crossTenant?.filter())?.let(::add)
            addAll(filterOf(rule, context, dataset).parts())
            context.schema.profile?.defaultScope(context.filter)?.takeUnless { it === MatchAllFilter }?.let(::add)
        }
        return when (restrictions.size) {
            0 -> MatchAllFilter
            1 -> restrictions.single()
            else -> AndFilter(restrictions)
        }
    }

    /**
     * The default rule [rule] ([ScopeAccess]) on [context]'s model: its owner and space are the snapshot's or the
     * dataset row's ([OwnerIdFilter], [SpaceIdFilter]), and on the events the stream's current ones, access attributes.
     */
    private fun filterOf(rule: AccessPredicate, context: QueryContext<*>, dataset: QueryDataset?): FilterExpression =
        AccessFilters.compileWith(rule) { comparison ->
            // The default rule compares the owner and the space alone, each for equality with one value, and the owner
            // for being recorded at all, of a caller that has none.
            val events = context.schema.model == QueryModel.EVENTS
            val value = comparison.values.singleOrNull() as String?
            val owner = comparison.attribute == AccessAttribute.OWNER
            when {
                value == null -> if (events) STREAM_WITHOUT_OWNER else recordWithoutOwner(dataset, context)
                events -> EqualFilter(if (owner) STREAM_OWNER else STREAM_SPACE, value)
                owner -> OwnerIdFilter(value)
                else -> SpaceIdFilter(value)
            }
        }

    /**
     * That a snapshot, or a row of [dataset], records no owner. A dataset's storage may write an empty string for none
     * in a non-nullable owner column (which lacks [QueryCapability.PRESENCE]) or `NULL` in a nullable one, and `""` is
     * never a real owner ([me.ahoo.wow.api.aggregate.Scope] refuses a blank one). A dataset without an owner column
     * says nothing of its rows' owners, so it is refused as it is to a caller with one, not read as rows without any.
     */
    private fun recordWithoutOwner(dataset: QueryDataset?, context: QueryContext<*>): FilterExpression {
        if (dataset == null) return IsNullFilter(SNAPSHOT_OWNER)
        val owner = dataset.scope.owner ?: return OwnerIdFilter("")
        val supportsPresence = context.schema.field(owner)?.binding(QueryCapability.PRESENCE) != null
        return if (supportsPresence) {
            OrFilter(listOf(IsNullFilter(owner), EqualFilter(owner, "")))
        } else {
            EqualFilter(owner, "")
        }
    }

    @InternalWowApi
    companion object {
        /** Before every other policy, so a scope failure is reported first. */
        const val ORDER: Int = Int.MIN_VALUE

        private val SNAPSHOT_OWNER = QueryField(SnapshotFields.OWNER_ID)
        private val STREAM_ACCESS = QueryField(EventStreamFields.ACCESS)
        private val STREAM_OWNER = QueryField("${EventStreamFields.ACCESS}.${AccessValues.OWNER}")
        private val STREAM_SPACE = QueryField("${EventStreamFields.ACCESS}.${AccessValues.SPACE}")

        /** A stream whose aggregate has no owner now: stamped, since one not stamped yet does not say whose it is. */
        private val STREAM_WITHOUT_OWNER =
            AndFilter(listOf(IsNotNullFilter(STREAM_ACCESS), IsNullFilter(STREAM_OWNER)))
    }
}

/** The filters this one holds of each record: none for [MatchAllFilter], the operands of an [AndFilter]. */
private fun FilterExpression.parts(): List<FilterExpression> = when (this) {
    MatchAllFilter -> emptyList()
    is AndFilter -> operands
    else -> listOf(this)
}

/** The tenants this reads as a filter: null for every tenant. */
private fun CrossTenant.filter(): FilterExpression? {
    val tenants = tenantIds?.map(::TenantIdFilter) ?: return null
    return tenants.singleOrNull() ?: OrFilter(tenants)
}

/** The filter of the query being admitted: every gateway operation's query carries one. */
internal val QueryContext<*>.filter: FilterExpression
    get() = (query as FilterCapable<*>).filter

/**
 * The tenant [caller]'s queries of [type] are restricted to: the type's fixed tenant,
 * as a command or a state read of it is, else the caller's; null for a caller bound to no tenant.
 */
internal fun TenantPolicy.queryTenantOf(type: AggregateType, caller: QueryCaller): String? =
    fixedTenant(type) ?: caller.tenantId

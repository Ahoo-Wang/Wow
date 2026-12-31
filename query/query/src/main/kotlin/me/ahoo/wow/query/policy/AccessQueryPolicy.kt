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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.evaluateAccessRule
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.tenant.TenantPolicy
import java.util.concurrent.ConcurrentHashMap

/**
 * Result of resolving access for one governed source of a wide-table dataset: whether the caller is [authorized]
 * (source `ReadAuthorizer`) and the row-level [predicate] when authorized.
 *
 * One not authorized was denied, by who decides the policy or for who the caller is, unless it is [undecided]: nobody
 * who decides the policy could be asked, or gave an answer. A denial may leave the source's columns empty; an undecided
 * one never does, since a total over them would go missing as if the service had said no: the whole query is refused.
 */
@InternalWowApi
data class SourceAccessDecision(
    val authorized: Boolean,
    val predicate: AccessPredicate = AccessPredicate.Allowed,
    val denyCode: String = FrameworkCodes.AUTH_FORBIDDEN,
    val undecided: Boolean = false,
) {
    init {
        require(!(authorized && undecided)) { "An undecided access is not authorized." }
    }

    /** Whether nobody decided a refusal: it says so, or its code does ([isUndecided]) where its resolver does not. */
    internal val nobodyDecided: Boolean
        get() = undecided || isUndecided(denyCode)
}

/**
 * Fallback resolver for governed dataset sources whose policy is neither hosted locally in [AccessPolicies] nor
 * carried as declarative Layer 1 IR ([QueryDatasetAccessSource.accessRule]); defaults to [FAIL_CLOSED].
 */
@InternalWowApi
fun interface DatasetAccessSourceResolver {
    suspend fun resolve(
        caller: Caller,
        source: QueryDatasetAccessSource,
        operation: QueryType,
    ): SourceAccessDecision

    /**
     * What admission asks, of a query that always has a caller: the caller it reads as, the target it named and the
     * tenant it came from.
     */
    suspend fun resolve(
        caller: QueryCaller,
        source: QueryDatasetAccessSource,
        operation: QueryType,
    ): SourceAccessDecision =
        resolve(caller.caller!!, source, operation, caller.targetScope, caller.originTenantId)

    /**
     * As for [caller] alone, unless the resolver overrides it to tell the target its query named, [targetScope], null for
     * none, in which [caller] acts already, and the tenant it came from, [originTenantId]: one that asks another service
     * does, whose credentials for the caller say that tenant and no target.
     */
    suspend fun resolve(
        caller: Caller,
        source: QueryDatasetAccessSource,
        operation: QueryType,
        targetScope: TargetScope?,
        originTenantId: String?,
    ): SourceAccessDecision = resolve(caller, source, operation)

    @InternalWowApi
    companion object {
        /**
         * Fails closed as a denial ([SourceAccessDecision.undecided] is `false`), so direct engine builds without a
         * remote resolver still mask `LEFT + MASK_COLUMNS` sources.
         */
        @JvmField
        val FAIL_CLOSED: DatasetAccessSourceResolver = DatasetAccessSourceResolver { _, _, _ ->
            SourceAccessDecision(authorized = false, predicate = AccessPredicate.Denied)
        }
    }
}

/**
 * The `read` predicate of each [governed][AccessPolicies.governs] aggregate as a [QueryPolicy]: what a caller may read
 * of it, compiled to a filter ([AccessFilters]) and appended at admission step 2, right after the scope. An aggregate
 * it does not govern is left to the default rule ([ScopeQueryPolicy]).
 *
 * - **Who it reads for.** A caller as it is ([QueryCaller.caller]): its subject, scope and claims are what the
 *   predicate compares. Trusted in-process code (no caller) and a [service][Caller.service] reading as itself are read
 *   by no access policy: a service is trusted, bounded by the models `wow.callers.<service>.reads` lets it read. The
 *   tenant still bounds them.
 * - **Snapshots.** Each declared attribute is compared on `access.<name>`, [AccessAttribute.OWNER] and
 *   [AccessAttribute.SPACE] on the snapshot's owner and space. A snapshot's attributes are always recorded, `{}` when it
 *   holds none (`SnapshotRecord.access` is never null), so its filter carries no check that they are: a store that
 *   indexes nothing for an empty object (Elasticsearch) would read such a check as false.
 * - **State reads.** The same filter, evaluated on the state's latest record
 *   ([me.ahoo.wow.query.QueryGateway.admitRecord]): its history, a version or a trace, is read by its current
 *   attributes.
 * - **Events.** The same predicate on what each stream records of its aggregate's current attributes, `access`, the
 *   owner and the space among them (`access.owner`, `access.space`): a stream is stamped again whenever its aggregate's
 *   attributes change, so the events of an aggregate show while it shows, whichever commit wrote them. A stream not
 *   yet stamped (`access` null) is never read. An events query need not name its aggregates.
 * - **Datasets.** A dataset whose scope binds a governed aggregate ([QueryDataset.scope]) reads the rows whose
 *   aggregate the predicate lets the caller read by that aggregate's current attributes, whatever a row recorded when
 *   it was written: the whole predicate is one restriction ([DatasetAccess]), which the dataset's storage compiles as
 *   one semi-join of the dataset's id column on the aggregates' current access records (on ClickHouse, the Sink's
 *   `_state`). A row whose aggregate the storage holds no attributes of is never read. A predicate that grants every
 *   aggregate restricts nothing and reads no access record; on a storage that does not declare
 *   [StorageSupport.datasetAccess] any other predicate reads none of the rows, logged once. A dataset with governed
 *   sources ([me.ahoo.wow.query.dataset.QueryDatasetScope.accessSources]) is read under each of theirs too, one
 *   restriction a source, and by none of its rows on a storage that does not declare [StorageSupport.datasetSources].
 *   A dataset with neither is left to the default rule.
 * - **Whose rows a dataset holds.** A query of a dataset is authorized as one, and here as a read of the snapshots of
 *   each aggregate this node decides its rows by, too: this node's [ReadAuthorizer] is asked of the aggregate the rows
 *   are bound to, with a policy or without, and of each governed source this node has the policy of. A source whose
 *   policy another service has is that service's authorizer's, which the resolver asks.
 *
 * An attribute the aggregate does not have ([AccessPolicies.declares]) matches nothing, and is logged once: the policy
 * fails closed. Between a change of an aggregate's attributes and the stamp of its earlier streams, an events query
 * reads those streams by the attributes they were stamped with; its state reads are never behind.
 */
@InternalWowApi
class AccessQueryPolicy @JvmOverloads constructor(
    private val access: AccessPolicies,
    private val sourceResolver: DatasetAccessSourceResolver = DatasetAccessSourceResolver.FAIL_CLOSED,
    /** Who may read the aggregates of this node whose rows a dataset holds: the node's own authorizer. */
    private val readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
) : QueryPolicy {
    private val undeclared = ConcurrentHashMap.newKeySet<Pair<AggregateType, String>>()

    /** The datasets whose storage reads no governed source, and those whose storage reads no aggregate's record. */
    private val sourcesUnread = ConcurrentHashMap.newKeySet<DatasetName>()
    private val unrestricted = ConcurrentHashMap.newKeySet<DatasetName>()

    /** Right after the scope, before the application's policies. */
    override val order: Int = ScopeQueryPolicy.ORDER + 1

    override suspend fun evaluate(caller: QueryCaller, context: QueryContext<*>): FilterExpression {
        val acting = caller.caller
        val profile = context.schema.profile
        if (acting == null) {
            if (profile is DatasetQueryModelProfile && context.schema.storage.datasetSources != SupportMode.NONE) {
                return trustedDatasetSources(profile.dataset)
            }
            return MatchAllFilter
        }
        if (acting.service) {
            if (profile is DatasetQueryModelProfile) {
                return authorizeServiceDataset(
                    profile.dataset,
                    caller,
                    acting,
                    context.queryType,
                    context.schema.storage,
                )
            }
            return MatchAllFilter
        }
        if (profile is DatasetQueryModelProfile) {
            val storage = context.schema.storage
            return both(
                datasetSources(profile.dataset, caller, acting, context.queryType, storage),
                boundAggregate(profile.dataset, caller, acting, context.queryType, storage),
            )
        }
        val type = context.ref.aggregate ?: return MatchAllFilter
        val policy = access.of(type) ?: return MatchAllFilter
        // Any model of an aggregate other than its events is its snapshots'.
        val fields = if (context.schema.model == QueryModel.EVENTS) STREAMS else SNAPSHOTS
        return compile(type, policy.read(acting, access.ownershipOf(type)), fields)
    }

    /**
     * Authorizes a service caller against this node's [readAuthorizer] for the dataset's bound aggregate and hosted
     * sources while bypassing row-level access policies (only caller-less trusted in-process code skips authorization).
     */
    private suspend fun authorizeServiceDataset(
        dataset: QueryDataset,
        caller: QueryCaller,
        acting: Caller,
        operation: QueryType,
        storage: StorageSupport,
    ): FilterExpression {
        dataset.scope.access?.aggregate?.let { bound ->
            readAuthorizer.authorizeOrThrow(caller) { readOf(bound, caller, operation) }
        }
        val active = dataset.scope.accessSources.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
        if (active.isEmpty()) return MatchAllFilter
        val supportsSources = storage.datasetSources != SupportMode.NONE
        val restrictions = ArrayList<FilterExpression>(active.size)
        for (source in active) {
            val filter = authorizeServiceSource(dataset, source, caller, acting, operation)
            if (filter === MatchNoneFilter && !supportsSources) return MatchNoneFilter
            if (supportsSources) restrictions += DatasetAccess.sourceRestriction(source.alias, filter)
        }
        return when (restrictions.size) {
            0 -> MatchAllFilter
            1 -> restrictions.single()
            else -> AndFilter(restrictions)
        }
    }

    private suspend fun authorizeServiceSource(
        dataset: QueryDataset,
        source: QueryDatasetAccessSource,
        caller: QueryCaller,
        acting: Caller,
        operation: QueryType,
    ): FilterExpression {
        if (!access.has(source.aggregate)) return MatchAllFilter
        access.requireReadable(source.aggregate)
        val authorization = readAuthorizer.authorize(acting, readOf(source.aggregate, caller, operation))
        if (authorization !is Authorization.Denied) return MatchAllFilter
        val undecided = isUndecided(authorization.code)
        val masks = source.role == DatasetAccessSourceRole.LEFT &&
            source.mode == DatasetJoinAccessMode.MASK_COLUMNS
        if (masks && !undecided) return MatchNoneFilter
        throw ReadDeniedException(
            authorization.code,
            "Access denied to governed source [${source.aggregate}] of dataset [${dataset.name}].",
        )
    }

    /** Explicitly grants every non-`REFERENCE_ONLY` source to trusted in-process and service callers. */
    private fun trustedDatasetSources(dataset: QueryDataset): FilterExpression {
        val restrictions = dataset.scope.accessSources
            .filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
            .map { DatasetAccess.sourceRestriction(it.alias, MatchAllFilter) }
        return when (restrictions.size) {
            0 -> MatchAllFilter
            1 -> restrictions.single()
            else -> AndFilter(restrictions)
        }
    }

    /** [predicate] of [type] on the records whose attributes are under [fields], each with its attributes recorded. */
    private fun compile(type: AggregateType, predicate: AccessPredicate, fields: AccessFields): FilterExpression {
        val filter = AccessFilters.compile(predicate) { attribute ->
            fields.of(attribute).takeIf { declares(type, attribute) }
        }
        val recorded = fields.recorded ?: return filter
        return when (filter) {
            MatchNoneFilter -> MatchNoneFilter
            MatchAllFilter -> recorded
            else -> AndFilter(listOf(recorded, filter))
        }
    }

    /** The rows both restrictions of a dataset grant: that of its governed sources and that of its aggregate. */
    private fun both(sources: FilterExpression, bound: FilterExpression): FilterExpression = when {
        sources === MatchNoneFilter || bound === MatchNoneFilter -> MatchNoneFilter
        sources === MatchAllFilter -> bound
        bound === MatchAllFilter -> sources
        else -> AndFilter(listOf(sources, bound))
    }

    /**
     * The restriction of the aggregate [dataset]'s rows are bound to, once [readAuthorizer] lets [caller] read it at all;
     * none without one, or without a policy of it.
     */
    private suspend fun boundAggregate(
        dataset: QueryDataset,
        caller: QueryCaller,
        acting: Caller,
        operation: QueryType,
        storage: StorageSupport,
    ): FilterExpression {
        val bound = dataset.scope.access?.aggregate ?: return MatchAllFilter
        readAuthorizer.authorizeOrThrow(caller) { readOf(bound, caller, operation) }
        val policy = access.of(bound) ?: return MatchAllFilter
        return dataset(dataset, bound, policy.read(acting, access.ownershipOf(bound)), storage)
    }

    /** What [caller] reads of [type] by a query of a dataset that holds its rows: its snapshots, by [operation]. */
    private fun readOf(type: AggregateType, caller: QueryCaller, operation: QueryType): ReadAction =
        ReadAction(QueryModelRef.Snapshot(type), operation, caller.entry, caller.vouched)

    /**
     * [predicate] of [type] on the rows of [dataset], each read by its aggregate's current access record: the one
     * restriction of [DatasetAccess], none for a grant of every aggregate, and nothing on a [storage] that cannot read
     * the records.
     */
    private fun dataset(
        dataset: QueryDataset,
        type: AggregateType,
        predicate: AccessPredicate,
        storage: StorageSupport,
    ): FilterExpression {
        val filter = AccessFilters.compile(predicate) { attribute ->
            DatasetAccess.fieldOf(attribute).takeIf { declares(type, attribute) }
        }
        if (filter === MatchAllFilter || filter === MatchNoneFilter) return filter
        if (storage.datasetAccess == SupportMode.NONE) {
            if (unrestricted.add(dataset.name)) {
                logger.warn {
                    "The storage of dataset ${dataset.name} cannot read the access attributes of $type, which its " +
                        "rows are of: its rows are read only by a policy that grants every aggregate."
                }
            }
            return MatchNoneFilter
        }
        return DatasetAccess.restriction(filter)
    }

    /**
     * Evaluates every governed source of a wide-table [dataset]: skips `REFERENCE_ONLY`, resolves local policy ->
     * Layer 1 declarative IR -> [sourceResolver] (fail-closed), throws [ReadDeniedException] on `PRIMARY`/`INNER`/
     * `RESTRICT` denial and on any source [nobody decided][SourceAccessDecision.nobodyDecided], and masks to
     * `MatchNoneFilter` on `LEFT + MASK_COLUMNS` denial. An aggregate of its tenant records no owner, so a comparison
     * of one, its absence included, matches nothing on such a source, as on the node that hosts it
     * ([AccessPolicies.declares]).
     */
    private suspend fun datasetSources(
        dataset: QueryDataset,
        caller: QueryCaller,
        acting: Caller,
        operation: QueryType,
        storage: StorageSupport,
    ): FilterExpression {
        val active = dataset.scope.accessSources.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
        if (active.isEmpty()) return MatchAllFilter
        if (storage.datasetSources == SupportMode.NONE) {
            if (sourcesUnread.add(dataset.name)) {
                logger.warn {
                    "The storage of dataset ${dataset.name} cannot read inlined access attributes of its governed " +
                        "sources: failing closed."
                }
            }
            return MatchNoneFilter
        }
        val restrictions = active.map { source ->
            val decision = resolveSource(caller, acting, source, operation)
            if (!decision.authorized) {
                val masks = source.role == DatasetAccessSourceRole.LEFT &&
                    source.mode == DatasetJoinAccessMode.MASK_COLUMNS
                if (masks && !decision.nobodyDecided) {
                    DatasetAccess.sourceRestriction(source.alias, MatchNoneFilter)
                } else {
                    throw ReadDeniedException(
                        decision.denyCode,
                        "Access denied to governed source [${source.aggregate}] of dataset [${dataset.name}].",
                    )
                }
            } else {
                val filter = AccessFilters.compile(decision.predicate) { attribute ->
                    DatasetAccess.fieldOf(attribute).takeIf {
                        when {
                            access.has(source.aggregate) -> declares(source.aggregate, attribute)
                            attribute == AccessAttribute.OWNER -> source.ownership == Ownership.OWNER
                            else -> true
                        }
                    }
                }
                DatasetAccess.sourceRestriction(source.alias, filter)
            }
        }
        return when (restrictions.size) {
            0 -> MatchAllFilter
            1 -> restrictions.single()
            else -> AndFilter(restrictions)
        }
    }

    /**
     * Who decides [source] for [caller], reading as [acting]: this node, its [readAuthorizer] first, where it hosts
     * the aggregate or holds its policy; else the rule the source carries, which its service exports only when no
     * authorizer of its own decides beside it ([AccessPolicies.governedAggregates]); else [sourceResolver].
     */
    private suspend fun resolveSource(
        caller: QueryCaller,
        acting: Caller,
        source: QueryDatasetAccessSource,
        operation: QueryType,
    ): SourceAccessDecision {
        val hosted = access.has(source.aggregate)
        val policy = if (hosted) {
            access.requireReadable(source.aggregate)
            access.of(source.aggregate)
        } else {
            access.of(source.aggregate)
        }
        val rule = source.accessRule
        return when {
            policy != null || hosted -> {
                val authorization = readAuthorizer.authorize(acting, readOf(source.aggregate, caller, operation))
                if (authorization is Authorization.Denied) {
                    SourceAccessDecision(
                        authorized = false,
                        predicate = AccessPredicate.Denied,
                        denyCode = authorization.code,
                        undecided = isUndecided(authorization.code),
                    )
                } else {
                    val ownership = access.ownershipOf(source.aggregate)
                    val predicate = policy?.read(acting, ownership)
                        ?: access.defaultRuleOf(source.aggregate, ownership, acting)
                    admitReservedTarget(caller, acting, ownership, predicate)
                }
            }
            rule != null -> admitReservedTarget(
                caller,
                acting,
                source.ownership,
                evaluateAccessRule(rule, acting, source.ownership),
            )
            else -> sourceResolver.resolve(caller, source, operation)
        }
    }

    /**
     * Applies the same cross-tenant reserved-target owner-restriction rule as `QueryTargets` / `AccessResolveRoutes`
     * to sources decided locally or by a carried declarative rule.
     */
    private fun admitReservedTarget(
        caller: QueryCaller,
        acting: Caller,
        ownership: Ownership,
        predicate: AccessPredicate,
    ): SourceAccessDecision {
        val target = caller.targetScope
        if (target != null && !acting.crossScope) {
            val opens = TenantPolicy.opens(target, caller.originTenantId) {
                val owner = target.scope?.ownerId
                owner != null && TenantPolicy.restrictsTo(owner, ownership, predicate)
            }
            if (!opens) {
                return SourceAccessDecision(
                    authorized = false,
                    predicate = AccessPredicate.Denied,
                    denyCode = FrameworkCodes.AUTH_FORBIDDEN,
                )
            }
        }
        return SourceAccessDecision(true, predicate)
    }

    /** Whether [type] has [attribute], logging once a comparison of one it does not have. */
    private fun declares(type: AggregateType, attribute: AccessAttribute<*, *>): Boolean {
        if (!access.declares(type, attribute)) {
            if (undeclared.add(type to attribute.name)) {
                logger.warn {
                    "The access policy of $type compares ${attribute.name}, which $type does not have as " +
                        "$attribute: that comparison matches nothing."
                }
            }
            return false
        }
        return true
    }

    /**
     * Where a model's records hold an aggregate's access attributes: each declared one under [access], the built-in
     * ones under [owner] and [space]; [recorded] holds of a record whose attributes are recorded, null for a model whose
     * records always hold them.
     */
    private class AccessFields(
        private val access: String,
        private val owner: QueryField<*>,
        private val space: QueryField<*>,
        alwaysRecorded: Boolean,
    ) {
        val recorded: FilterExpression? = if (alwaysRecorded) null else IsNotNullFilter(QueryField(access))

        fun of(attribute: AccessAttribute<*, *>): QueryField<*> = when (attribute) {
            AccessAttribute.OWNER -> owner
            AccessAttribute.SPACE -> space
            else -> QueryField("$access.${attribute.name}")
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}

        /** A snapshot's: its owner and space are the snapshot's own, and its attributes always recorded. */
        val SNAPSHOTS = AccessFields(
            SnapshotFields.ACCESS,
            QueryField(SnapshotFields.OWNER_ID),
            QueryField(SnapshotFields.SPACE_ID),
            alwaysRecorded = true,
        )

        /** A stream's: its owner and space among its access attributes, the aggregate's current ones; null not stamped. */
        val STREAMS = AccessFields(
            EventStreamFields.ACCESS,
            QueryField("${EventStreamFields.ACCESS}.${AccessValues.OWNER}"),
            QueryField("${EventStreamFields.ACCESS}.${AccessValues.SPACE}"),
            alwaysRecorded = false,
        )
    }
}

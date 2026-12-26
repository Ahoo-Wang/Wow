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
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.access.evaluateAccessRule
import me.ahoo.wow.api.access.resolveAccessPolicies
import me.ahoo.wow.api.access.ungovernedAccess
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
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.accessAttributeTypeOf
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
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.tenant.TenantPolicy
import java.util.concurrent.ConcurrentHashMap
/**
 * The access policies of a node's aggregates ([AccessPolicy], a bean of the service for each aggregate), each resolved
 * to its aggregate and checked against the Manifest once, when the engine is built ([of]). An aggregate with a policy
 * of its own is [governed][governs]: its reads are what the policy's `read` lets a caller read ([AccessQueryPolicy]).
 * Any other reads by the default rule, its caller's owner and space ([ScopeQueryPolicy]), as before access policies.
 */
@InternalWowApi
class AccessPolicies private constructor(
    private val policies: Map<AggregateType, AccessPolicy<*>>,
    private val aggregates: Map<AggregateType, AggregateManifest>,
    /** The refusal of each aggregate that declares access attributes without a policy, given where it is read. */
    private val refusedAtRead: Map<AggregateType, String> = emptyMap(),
    /** The aggregates of the Manifest another node hosts that a policy this node holds names. */
    private val elsewhere: Set<AggregateType> = emptySet(),
) {
    /** The aggregates with a policy of their own. */
    val governed: Set<AggregateType>
        get() = policies.keys

    /** The policy of [type], or null when it reads by the default rule. */
    fun of(type: AggregateType): AccessPolicy<*>? = policies[type]

    /** The ownership of [type], an aggregate with a policy: what the policy's default rule compares by. */
    fun ownershipOf(type: AggregateType): Ownership = aggregates.getValue(type).ownership

    /** The ownership of [type] when this node hosts it; null otherwise. */
    internal fun ownershipOrNull(type: AggregateType): Ownership? = aggregates[type]?.ownership

    /** Whether [type] reads by a policy of its own rather than by the default rule. */
    fun governs(type: AggregateType): Boolean = type in policies

    /**
     * Exposes [governs] and exported read-policy metadata ([GovernedAccessPolicy]) for `wow_catalog` publication:
     * `"declarative"` with canonical JSON IR and SHA-256 digest when `readRule` is present, or `"delegated"` when
     * `read` uses a Kotlin closure.
     */
    fun governedAggregates(): GovernedAggregates = object : GovernedAggregates {
        override fun governs(type: AggregateType): Boolean = this@AccessPolicies.governs(type)

        override fun policyOf(type: AggregateType): GovernedAccessPolicy? {
            val policy = this@AccessPolicies.of(type) ?: return null
            val readRule = policy.readRule
            return if (readRule != null) {
                GovernedAccessPolicy(
                    mode = "declarative",
                    digest = AccessRuleJson.digest(readRule),
                    ruleJson = AccessRuleJson.toCanonicalJson(readRule),
                )
            } else {
                GovernedAccessPolicy(mode = "delegated")
            }
        }
    }

    /** Whether [dataset]'s rows are those of an aggregate that reads by a policy of its own, which its scope binds. */
    fun governs(dataset: QueryDataset): Boolean = dataset.scope.access?.let { governs(it.aggregate) } == true

    /**
     * The governed sources of [dataset] whose rows are the dataset's own and whose policy decides their owner and
     * space: its primary one, unless its rows are bound to another aggregate, or to one this node hosts, whose own
     * policy, or the default rule without one, is the one that holds. Where there is one, no default rule compares the
     * owner ([ScopeQueryPolicy]).
     */
    internal fun primarySources(dataset: QueryDataset): List<QueryDatasetAccessSource> {
        val bound = dataset.scope.access?.aggregate
        return dataset.scope.accessSources.filter {
            it.role == DatasetAccessSourceRole.PRIMARY && (bound == null || it.aggregate == bound && !has(bound))
        }
    }

    /**
     * The read predicate of [source] for [caller] as far as this node knows it: the policy it holds of the source's
     * aggregate, else the rule the source carries; null for a source whose policy is decided elsewhere.
     */
    internal fun readOf(source: QueryDatasetAccessSource, caller: Caller): AccessPredicate? =
        of(source.aggregate)?.read(caller, ownershipOf(source.aggregate))
            ?: source.accessRule?.let { evaluateAccessRule(it, caller, source.ownership) }

    /**
     * What a reserved target of another tenant opens of each type ([OwnerRestrictions], #8499), by these policies:
     *
     * - a governed type by whether its policy's read predicate for the acting caller requires the target's owner
     *   ([TenantPolicy.restrictsTo]);
     * - a dataset whose primary source decides its rows' owner ([primarySources]) by that source's predicate
     *   ([readOf]). When this node does not know the predicate, the target does not open the dataset;
     * - any other dataset whose rows are bound to a governed aggregate by that aggregate's policy;
     * - any other type by its ownership, as [defaultRuleOf] holds it.
     *
     * [datasetOf] gives the datasets as they stand when asked: they join and change at run time.
     */
    fun ownerRestrictions(datasetOf: (AggregateType) -> QueryDataset?): OwnerRestrictions {
        val access = this
        return object : OwnerRestrictions {
            override fun refusalOf(type: AggregateType, target: TargetScope): String? {
                val source = primariesOf(type).firstOrNull()
                    ?: return governedOf(type)
                        ?.let { TenantPolicy.notRestrictedByOwner(target, type, access.ownershipOf(it), it) }
                if (access.governs(source.aggregate) || source.accessRule != null) {
                    return TenantPolicy.notRestrictedByOwner(target, type, source.ownership, source.aggregate)
                }
                return "The reserved target of tenant ${target.tenantId} and owner ${target.scope?.ownerId} opens no " +
                    "$type to a caller of another tenant: the access policy of ${source.aggregate}, its primary source, " +
                    "is decided by the service that has it. Write that policy's read as a declarative rule, which the " +
                    "dataset carries, or do not reserve the target."
            }

            override fun restricts(type: AggregateType, ownership: Ownership, acting: Caller, ownerId: String): Boolean {
                val primaries = primariesOf(type)
                if (primaries.isNotEmpty()) {
                    return primaries.all { source ->
                        access.readOf(source, acting)
                            ?.let { TenantPolicy.restrictsTo(ownerId, source.ownership, it) } == true
                    }
                }
                val governed = governedOf(type)
                if (governed == null) {
                    val bound = datasetOf(type)?.scope?.access?.aggregate
                    val effective = bound?.let { access.aggregates[it]?.ownership } ?: ownership
                    return TenantPolicy.restrictsTo(ownerId, effective, null)
                }
                val owned = access.ownershipOf(governed)
                return TenantPolicy.restrictsTo(ownerId, owned, access.policies.getValue(governed).read(acting, owned))
            }

            /** The governed sources that decide the owner of the rows of [type], a dataset; none for any other. */
            private fun primariesOf(type: AggregateType): List<QueryDatasetAccessSource> =
                datasetOf(type)?.let(access::primarySources).orEmpty()

            /** The aggregate whose policy governs [type]: itself, or a dataset's rows' aggregate; null for none. */
            private fun governedOf(type: AggregateType): AggregateType? = type.takeIf { access.governs(it) }
                ?: datasetOf(type)?.takeIf { access.governs(it) }?.scope?.access?.aggregate
        }
    }

    /**
     * The default rule ([ScopeAccess]) every read of [type], of [ownership], holds [caller] to (its snapshot and events
     * queries, its state reads, in process and over HTTP). It restricts nothing where a policy of its own governs
     * [type], which decides the owner and the space instead, nor for trusted in-process code, which has no [caller]:
     * neither is a caller without an owner.
     */
    fun defaultRuleOf(type: AggregateType, ownership: Ownership, caller: Caller?): AccessPredicate =
        if (caller == null || governs(type)) AccessPredicate.Allowed else ScopeAccess.of(caller, ownership)

    /**
     * Refuses a read of [type] when it declares access attributes and has no policy, which the engine was built to
     * refuse where it is read ([of] with a `missingAtRead` way out), as a spec's read side is, not when it is built.
     */
    fun requireReadable(type: AggregateType) {
        refusedAtRead[type]?.let { refusal -> throw IllegalStateException(refusal) }
    }

    /** Whether the node has [type]: one of the Manifest's aggregates. */
    fun has(type: AggregateType): Boolean = type in aggregates

    /**
     * Whether [type] is read through an access policy where it is hosted, as far as this node can tell: one it
     * [governs], or an aggregate of the Manifest another node hosts that a policy this node holds names
     * (`accessPolicy(aggregate = …)`). A policy of a state no aggregate of this node has, naming none, names no
     * aggregate here.
     */
    fun hasPolicy(type: AggregateType): Boolean = governs(type) || type in elsewhere

    /**
     * Whether [attribute] is one [type] has, as a policy of it may compare it: [AccessAttribute.SPACE] of every
     * aggregate, [AccessAttribute.OWNER] of one its owner holds, and a declared one by its name, type and multiplicity.
     */
    fun declares(type: AggregateType, attribute: AccessAttribute<*, *>): Boolean {
        val aggregate = aggregates[type] ?: return false
        return when (attribute) {
            AccessAttribute.OWNER -> aggregate.ownership == Ownership.OWNER
            AccessAttribute.SPACE -> true
            else -> aggregate.access.any { it.name == attribute.name && it.matches(attribute) }
        }
    }

    @InternalWowApi
    companion object {
        /** No policy: every aggregate reads by the default rule. */
        @JvmField
        val NONE: AccessPolicies = AccessPolicies(emptyMap(), emptyMap())

        /**
         * The access policies [policies] of the aggregates of [manifest] in [contexts], each resolved to the aggregate
         * [aggregatesOf] gives for its state type (the types whose state is of that class), or the one it names. It
         * refuses, naming the policy or the aggregate:
         *
         * - a policy whose state is no aggregate's of the node (when [strict], a node hosting every context of the
         *   service; otherwise such a policy is an aggregate's another node hosts, and is left out), or the state of
         *   several without naming one, or naming an aggregate whose state it is not;
         * - two policies of one aggregate;
         * - an aggregate that declares access attributes without a policy: nothing is granted by omission. When
         *   [missingAtRead] is given, it is refused where it is read instead ([requireReadable]), the refusal naming
         *   that way out, as the read side of a spec builds the engine over every module on its class path, most of
         *   whose aggregates a spec never reads: never a node's, which must refuse at its start an aggregate no caller
         *   may read.
         *
         * The attributes a policy compares are checked as it is evaluated ([declares]): its references are typed by its
         * state, so only a policy built against another version of the state names one its aggregate does not declare.
         */
        @JvmStatic
        fun of(
            manifest: Manifest,
            contexts: Set<String>,
            policies: List<AccessPolicy<*>>,
            aggregatesOf: (Class<*>) -> List<AggregateType>,
            strict: Boolean = true,
            missingAtRead: String? = null,
        ): AccessPolicies {
            val aggregates = manifest.contexts.filter { it.name in contexts }.flatMap { context ->
                context.aggregates.map { AggregateType(context.name, it.name) to it }
            }.toMap()
            val declaring = aggregates.mapValues { (_, aggregate) -> aggregate.access.map { it.name } }
            // A node of some of the service's contexts leaves out the policies of the others' aggregates (not
            // strict); those naming their aggregate still say it is read through one where it is hosted.
            val known = manifest.contexts.flatMapTo(HashSet()) { context ->
                context.aggregates.map { AggregateType(context.name, it.name) }
            }
            val elsewhere = policies.mapNotNullTo(HashSet()) { policy ->
                policy.aggregate?.takeIf { it in known && it !in aggregates }
            }
            if (missingAtRead == null) {
                val byType = resolveAccessPolicies(policies, aggregates.keys, aggregatesOf, declaring, strict)
                return AccessPolicies(byType, aggregates, elsewhere = elsewhere)
            }
            // The policies' own refusals stay at build; a missing policy is the read's.
            val byType = resolveAccessPolicies(policies, aggregates.keys, aggregatesOf, emptyMap(), strict)
            val refused = declaring.filter { (type, names) -> names.isNotEmpty() && type !in byType }
                .mapValues { (type, names) -> "${ungovernedAccess(type, names)}; $missingAtRead" }
            return AccessPolicies(byType, aggregates, refused, elsewhere)
        }

        private fun AccessAttributeManifest.matches(attribute: AccessAttribute<*, *>): Boolean =
            multiple == attribute.multiple && type == accessAttributeTypeOf(attribute.type)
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
 *
 * An attribute the aggregate does not have ([AccessPolicies.declares]) matches nothing, and is logged once: the policy
 * fails closed. Between a change of an aggregate's attributes and the stamp of its earlier streams, an events query
 * reads those streams by the attributes they were stamped with; its state reads are never behind.
 */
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

@InternalWowApi
class AccessQueryPolicy @JvmOverloads constructor(
    private val access: AccessPolicies,
    private val sourceResolver: DatasetAccessSourceResolver = DatasetAccessSourceResolver.FAIL_CLOSED,
) : QueryPolicy {
    private val undeclared = ConcurrentHashMap.newKeySet<Pair<AggregateType, String>>()

    /** The datasets whose storage reads no governed source, and those whose storage reads no aggregate's record. */
    private val sourcesUnread = ConcurrentHashMap.newKeySet<AggregateType>()
    private val unrestricted = ConcurrentHashMap.newKeySet<AggregateType>()

    /** Right after the scope, before the application's policies. */
    override val order: Int = ScopeQueryPolicy.ORDER + 1

    override suspend fun evaluate(caller: QueryCaller, context: QueryContext<*>): FilterExpression {
        val acting = caller.caller
        val profile = context.schema.profile
        if (acting == null || acting.service) {
            if (profile is DatasetQueryModelProfile && context.schema.storage.datasetSources != SupportMode.NONE) {
                return trustedDatasetSources(profile.dataset)
            }
            return MatchAllFilter
        }
        if (profile is DatasetQueryModelProfile) {
            val storage = context.schema.storage
            return both(
                datasetSources(profile.dataset, acting, context.queryType, storage),
                boundAggregate(profile.dataset, acting, storage),
            )
        }
        val type = context.aggregateType
        val policy = access.of(type) ?: return MatchAllFilter
        // Any model of an aggregate other than its events is its snapshots'.
        val fields = if (context.schema.model == QueryModel.EVENTS) STREAMS else SNAPSHOTS
        return compile(type, policy.read(acting, access.ownershipOf(type)), fields)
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

    /** The restriction of the aggregate [dataset]'s rows are bound to; none without one, or without a policy of it. */
    private fun boundAggregate(dataset: QueryDataset, caller: Caller, storage: StorageSupport): FilterExpression {
        val bound = dataset.scope.access?.aggregate ?: return MatchAllFilter
        val policy = access.of(bound) ?: return MatchAllFilter
        return dataset(dataset, bound, policy.read(caller, access.ownershipOf(bound)), storage)
    }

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
     * `RESTRICT` denial and on any [undecided][SourceAccessDecision.undecided] source, and masks to `MatchNoneFilter` on
     * `LEFT + MASK_COLUMNS` denial.
     */
    private suspend fun datasetSources(
        dataset: QueryDataset,
        caller: Caller,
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
            val decision = resolveSource(caller, source, operation)
            if (!decision.authorized) {
                val masks = source.role == DatasetAccessSourceRole.LEFT &&
                    source.mode == DatasetJoinAccessMode.MASK_COLUMNS
                if (masks && !decision.undecided) {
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
                        !access.has(source.aggregate) || declares(source.aggregate, attribute)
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

    private suspend fun resolveSource(
        caller: Caller,
        source: QueryDatasetAccessSource,
        operation: QueryType,
    ): SourceAccessDecision {
        access.readOf(source, caller)?.let { return SourceAccessDecision(true, it) }
        return sourceResolver.resolve(caller, source, operation)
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

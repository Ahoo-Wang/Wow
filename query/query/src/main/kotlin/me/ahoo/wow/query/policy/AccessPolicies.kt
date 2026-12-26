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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.accessAttributeTypeOf
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.tenant.TenantPolicy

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
    fun ownerRestrictions(datasetOf: (DatasetName) -> QueryDataset?): OwnerRestrictions {
        val access = this
        return object : OwnerRestrictions {
            override fun refusalOf(ref: QueryModelRef, target: TargetScope): String? {
                val source = primariesOf(ref).firstOrNull()
                    ?: return governedOf(ref)
                        ?.let { notRestrictedByOwner(target, ref, access.ownershipOf(it), it) }
                if (access.governs(source.aggregate) || source.accessRule != null) {
                    return notRestrictedByOwner(target, ref, source.ownership, source.aggregate)
                }
                return "The reserved target of tenant ${target.tenantId} and owner ${target.scope?.ownerId} opens no " +
                    "$ref to a caller of another tenant: the access policy of ${source.aggregate}, its primary source, " +
                    "is decided by the service that has it. Write that policy's read as a declarative rule, which the " +
                    "dataset carries, or do not reserve the target."
            }

            override fun restricts(ref: QueryModelRef, ownership: Ownership, acting: Caller, ownerId: String): Boolean {
                val primaries = primariesOf(ref)
                if (primaries.isNotEmpty()) {
                    return primaries.all { source ->
                        access.readOf(source, acting)
                            ?.let { TenantPolicy.restrictsTo(ownerId, source.ownership, it) } == true
                    }
                }
                val governed = governedOf(ref)
                if (governed == null) {
                    val bound = ref.dataset?.let(datasetOf)?.scope?.access?.aggregate
                    val effective = bound?.let { access.aggregates[it]?.ownership } ?: ownership
                    return TenantPolicy.restrictsTo(ownerId, effective, null)
                }
                val owned = access.ownershipOf(governed)
                return TenantPolicy.restrictsTo(ownerId, owned, access.policies.getValue(governed).read(acting, owned))
            }

            /** The governed sources that decide the owner of the rows of [ref], a dataset; none for any other. */
            private fun primariesOf(ref: QueryModelRef): List<QueryDatasetAccessSource> =
                ref.dataset?.let(datasetOf)?.let(access::primarySources).orEmpty()

            /** The aggregate whose policy governs [ref]: itself, or a dataset's rows' aggregate; null for none. */
            private fun governedOf(ref: QueryModelRef): AggregateType? =
                ref.aggregate?.takeIf { access.governs(it) }
                    ?: ref.dataset?.let(datasetOf)?.takeIf { access.governs(it) }?.scope?.access?.aggregate

            private fun notRestrictedByOwner(
                target: TargetScope,
                ref: QueryModelRef,
                ownership: Ownership,
                governed: AggregateType,
            ): String {
                ref.aggregate?.let { return TenantPolicy.notRestrictedByOwner(target, it, ownership, governed) }
                val refused = "The reserved target of tenant ${target.tenantId} and owner ${target.scope?.ownerId} " +
                    "opens no $ref to a caller of another tenant: "
                return if (ownership == Ownership.OWNER) {
                    refused + "the access policy of $governed does not hold the caller to that owner. Add " +
                        "ownerAndSpace(caller) to the policy, or do not reserve the target."
                } else {
                    refused + "a $governed belongs to its tenant and checks no owner, which no policy changes. Do not " +
                        "reserve the target for it."
                }
            }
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
     * The default rule ([ScopeAccess]) every read of [dataset] (whose rows are not governed by a primary source) holds
     * [caller] to, shared by [ScopeQueryPolicy] and [me.ahoo.wow.query.dataset.DatasetVisibility]: a dataset bound to
     * an aggregate follows that aggregate's default rule (its policy if governed, else its ownership); a dataset bound
     * to no aggregate is read by owner scope ([Ownership.OWNER]).
     */
    internal fun datasetDefaultRuleOf(
        dataset: QueryDataset,
        ownerships: QueryOwnership,
        caller: Caller?,
    ): AccessPredicate {
        val bound = dataset.scope.access?.aggregate
        if (bound != null) {
            val ownership = ownershipOrNull(bound) ?: ownerships.ownershipOf(bound)
            return defaultRuleOf(bound, ownership, caller)
        }
        return if (caller == null) {
            AccessPredicate.Allowed
        } else {
            ScopeAccess.of(caller, UNBOUND_DATASET_OWNERSHIP)
        }
    }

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
        /** The ownership rule of a dataset bound to no aggregate, shared across scope and reserved-target admission. */
        internal val UNBOUND_DATASET_OWNERSHIP: Ownership = Ownership.OWNER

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

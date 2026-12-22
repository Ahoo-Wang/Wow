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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.RewritableFilter
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.spi.auth.Authorization
import tools.jackson.databind.node.ObjectNode
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Runtime enforcement of Layer 3 [DatasetPolicyResolver] decisions on a dataset gateway, backed by a single
 * caller-scoped [EffectiveDataset] projection per operation:
 *
 * - Intersects `rowFilter` strictly via `AND` inside query admission (never loosening source policies).
 * - Enforces the static `CONFIDENTIAL` lineage floor so Layer 3 never downgrades confidential columns to plaintext.
 * - Enforces per-column [ColumnAction] (`DENY`, `REDACT`, `MASK`, `ALLOW`) on query validation, row masking, and
 *   `DESCRIBE` responses, mixing a deterministic column-policy fingerprint into [QueryModelDescriptor.version] so
 *   HTTP `ETag` / `If-None-Match` never bleeds across roles.
 * - Enforces k-anonymity [DatasetPolicyDecision.minGroupCount] fail-closed on row-level reads (`SINGLE`, `LIST`,
 *   `PAGED`, `CURSOR`, `STREAM`), drops small groups on `AGGREGATION` and `COUNT`, and refuses window metrics whose
 *   values would hold those of hidden groups.
 */
@InternalWowApi
@OptIn(WowSpi::class)
internal object DatasetPolicyEnforcement {
    /**
     * One operation on [dataset] as Layer 3 restricts it: what [resolver] decides of its caller, asked once the caller
     * may read the model at all ([after]), materialized into one [effective] projection that all downstream steps read.
     */
    internal class Operation(
        private val resolver: DatasetPolicyResolver,
        private val dataset: QueryDataset,
        private val query: Any? = null,
        private val positions: Boolean = false,
    ) : AbstractCoroutineContextElement(Key) {
        /** The caller-scoped [EffectiveDataset]; unrestricted before [decide] runs or when no caller is present. */
        @Volatile
        var effective: EffectiveDataset = EffectiveDataset.unrestricted(dataset)
            private set

        /** What the policy resolver decided for this operation. */
        val decision: DatasetPolicyDecision
            get() = effective.decision

        val rowFilter: FilterExpression
            get() = effective.rowFilter

        /** How the aggregation was rewritten for [DatasetPolicyDecision.minGroupCount]. */
        @Volatile
        var kAnonymity: KAnonymityPlan? = null

        suspend fun decide(caller: Caller, action: ReadAction) {
            val decided = evaluate(resolver, dataset, caller, action)
            val resolved = EffectiveDataset.of(dataset, decided)
            if (query != null) {
                resolved.admitQuery(query, positions)
            } else if (positions) {
                resolved.requirePositionAllowed()
            }
            effective = resolved
        }

        fun applied(record: ObjectNode): ObjectNode = effective.applyRecord(record)

        fun applied(records: List<ObjectNode>): List<ObjectNode> = effective.applyRecords(records)

        companion object Key : CoroutineContext.Key<Operation>
    }

    /**
     * [authorizer], then the Layer 3 policy of the [Operation] under way: a caller [authorizer] refuses is told that
     * refusal and nothing of the policy, whose decision point is not asked.
     */
    internal fun after(authorizer: ReadAuthorizer): ReadAuthorizer = ReadAuthorizer { caller, read ->
        val verdict = authorizer.authorize(caller, read)
        if (verdict !is Authorization.Denied) {
            // Every read of the gateway sets its own: one that does not must not run without its policy.
            checkNotNull(coroutineContext[Operation]) { "A read of [${read.type}] runs outside its dataset policy." }
                .decide(caller, read)
        }
        verdict
    }

    /** Filter registered on a dataset gateway to rewrite an aggregation for the [Operation]'s `minGroupCount`. */
    internal val K_ANONYMITY_FILTER: QueryFilter = object : QueryFilter {
        override val order: Int = Int.MIN_VALUE

        @Suppress("UNCHECKED_CAST")
        override suspend fun <Q : RewritableFilter<Q>> prepare(context: QueryContext<Q>): Q {
            val query = context.query as? AggregationQuery ?: return context.query
            val operation = coroutineContext[Operation] ?: return context.query
            val plan = enforceKAnonymity(query, operation.decision.minGroupCount, context.schema::mayBeEmpty)
            operation.kAnonymity = plan
            return plan.query as Q
        }
    }

    /** Policy registered on a dataset gateway to inject the active Layer 3 row filter as a trusted AND conjunct. */
    internal val ROW_FILTER_POLICY: QueryPolicy = object : QueryPolicy {
        override val order: Int = ScopeQueryPolicy.ORDER + 2

        override suspend fun evaluate(caller: QueryCaller, context: QueryContext<*>): FilterExpression =
            coroutineContext[Operation]?.rowFilter ?: MatchAllFilter
    }

    /** The masked fields of a response of the [Operation] under way, for its audit ([EffectiveDataset.maskedPaths]). */
    internal suspend fun maskedPaths(schema: QueryModelSchema): MaskedPaths =
        coroutineContext[Operation]?.effective?.maskedPaths(schema) ?: MaskedPaths.of(schema)

    /** Evaluates [resolver] for [caller] on [dataset], enforces the static confidential floor, and fails on denial. */
    suspend fun evaluate(
        resolver: DatasetPolicyResolver,
        dataset: QueryDataset,
        operation: QueryType,
        caller: QueryCaller,
    ): DatasetPolicyDecision {
        if (resolver === DatasetPolicyResolver.ALLOW_ALL) return DatasetPolicyDecision.ALLOW
        val acting = caller.caller ?: return DatasetPolicyDecision.ALLOW
        val action = ReadAction(dataset.name, QueryModel.DATASET, operation, caller.entry, caller.vouched)
        return evaluate(resolver, dataset, acting, action)
    }

    private suspend fun evaluate(
        resolver: DatasetPolicyResolver,
        dataset: QueryDataset,
        caller: Caller,
        action: ReadAction,
    ): DatasetPolicyDecision {
        if (caller.service) return DatasetPolicyDecision.ALLOW
        val enforced = DatasetPolicyDecisions.enforceConfidentialFloor(
            canonical(resolver.resolve(caller, dataset, action), dataset),
            dataset,
        )
        if (!enforced.authorized) {
            throw ReadDeniedException(
                enforced.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN,
                "Dataset policy denied ${action.operation} on [${dataset.name}].",
            )
        }
        return enforced
    }

    /** [decision] with each column under its own name, the strictest action of those it was given under its aliases. */
    private fun canonical(decision: DatasetPolicyDecision, dataset: QueryDataset): DatasetPolicyDecision {
        val aliases = aliasMapOf(dataset)
        if (aliases.isEmpty() || decision.columnActions.keys.all { canonicalize(it, aliases) == it }) return decision
        val actions = LinkedHashMap<String, ColumnAction>()
        decision.columnActions.forEach { (column, action) ->
            actions.merge(canonicalize(column, aliases), action, ColumnAction::stricterOf)
        }
        return DatasetPolicyDecision(
            authorized = decision.authorized,
            denyCode = decision.denyCode,
            rowFilter = decision.rowFilter,
            columnActions = actions,
            minGroupCount = decision.minGroupCount,
        )
    }

    fun protectsPosition(decision: DatasetPolicyDecision, dataset: QueryDataset): Boolean =
        EffectiveDataset.of(dataset, decision).protectsPosition

    fun deniedColumns(decision: DatasetPolicyDecision, dataset: QueryDataset): DeniedColumns =
        EffectiveDataset.of(dataset, decision).denied

    fun compileRowFilter(decision: DatasetPolicyDecision, dataset: QueryDataset): FilterExpression =
        EffectiveDataset.of(dataset, decision).rowFilter

    fun validateQuery(query: Any, decision: DatasetPolicyDecision, dataset: QueryDataset) =
        EffectiveDataset.of(dataset, decision).validateQuery(query)

    fun applyColumnActions(record: ObjectNode, decision: DatasetPolicyDecision, dataset: QueryDataset): ObjectNode =
        EffectiveDataset.of(dataset, decision).applyRecord(record)

    fun applyDescriptor(
        descriptor: QueryModelDescriptor,
        decision: DatasetPolicyDecision,
        dataset: QueryDataset,
    ): QueryModelDescriptor = EffectiveDataset.of(dataset, decision).applyDescriptor(descriptor)
}

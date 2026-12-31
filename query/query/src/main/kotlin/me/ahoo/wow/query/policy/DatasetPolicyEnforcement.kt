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
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.RewritableFilter
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModelRef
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
 * - Resolves per-column [ColumnAction] (`DENY`, `REDACT`, `MASK`, `ALLOW`) against the merged [LogicalQuerySchema],
 *   failing closed on unresolved restrictions and enforcing one [ColumnVerdict] across query validation, row masking,
 *   audit reporting, and `DESCRIBE` responses, mixing a deterministic column-policy fingerprint into
 *   [me.ahoo.wow.query.descriptor.QueryModelDescriptor.version] so HTTP `ETag` / `If-None-Match` stays scoped per
 *   caller policy.
 * - Enforces k-anonymity [DatasetPolicyDecision.minGroupCount] fail-closed on row-level reads (`SINGLE`, `LIST`,
 *   `PAGED`, `CURSOR`, `STREAM`), normalizes counts below the minimum (`0..minGroupCount-1`) to `0` (`exact = false`),
 *   refuses counts whose entry budget `countLimit` is below `minGroupCount`, drops groups where the group or any
 *   metric is computed from fewer than `minGroupCount` records, and refuses window metrics whose values would hold
 *   those of hidden groups.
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
        private val definition: suspend () -> LogicalQuerySchema?,
        private val query: Any? = null,
        private val positions: Boolean = false,
        private val entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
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

        /** The limit of a count as the query filters left it, before it was raised to the minimum; `null` for none. */
        @Volatile
        var countLimit: Int? = null

        suspend fun decide(caller: Caller, action: ReadAction) {
            val decided = evaluate(resolver, dataset, caller, action)
            val resolved = viewOf(dataset, decided, definition)
            if (query != null) {
                resolved.admitQuery(query, positions, entryPolicy.budget(action.entry))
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
     * Builds the [EffectiveDataset] for [decision], loading [definition] only when [decision] restricts at least one
     * column beyond [ColumnAction.ALLOW].
     */
    internal suspend fun viewOf(
        dataset: QueryDataset,
        decision: DatasetPolicyDecision,
        definition: suspend () -> LogicalQuerySchema?,
    ): EffectiveDataset = EffectiveDataset.of(
        dataset = dataset,
        decision = decision,
        definition = if (decision.restrictsColumns) definition() else null,
    )

    /**
     * [authorizer], then the Layer 3 policy of the [Operation] under way: a caller [authorizer] refuses is told that
     * refusal and nothing of the policy, whose decision point is not asked.
     */
    internal fun after(authorizer: ReadAuthorizer): ReadAuthorizer = ReadAuthorizer { caller, read ->
        val verdict = authorizer.authorize(caller, read)
        if (verdict !is Authorization.Denied) {
            // Every read of the gateway sets its own: one that does not must not run without its policy.
            checkNotNull(coroutineContext[Operation]) { "A read of [${read.ref}] runs outside its dataset policy." }
                .decide(caller, read)
        }
        verdict
    }

    /**
     * Filter registered on a dataset gateway to rewrite an aggregation for the [Operation]'s `minGroupCount`: it counts
     * what each of its groups holds.
     */
    internal val K_ANONYMITY_FILTER: QueryFilter = object : QueryFilter {
        override val order: Int = Int.MIN_VALUE

        @Suppress("UNCHECKED_CAST")
        override suspend fun <Q : RewritableFilter<Q>> prepare(context: QueryContext<Q>): Q {
            val operation = coroutineContext[Operation] ?: return context.query
            val query: Any = context.query
            if (query !is AggregationQuery) return context.query
            val plan = enforceKAnonymity(query, operation.decision.minGroupCount, context.schema::mayBeEmpty)
            operation.kAnonymity = plan
            return plan.query as Q
        }
    }

    /**
     * Filter registered on a dataset gateway after every other one, whose limit would else hide a count the
     * [Operation]'s `minGroupCount` lets through: a count limited below the minimum counts up to it, and its gateway
     * then cuts it to the limit it came with ([Operation.countLimit]). One count is so judged by one decision and
     * audited once.
     */
    internal val COUNT_MINIMUM_FILTER: QueryFilter = object : QueryFilter {
        override val order: Int = Int.MAX_VALUE

        @Suppress("UNCHECKED_CAST")
        override suspend fun <Q : RewritableFilter<Q>> prepare(context: QueryContext<Q>): Q {
            val operation = coroutineContext[Operation] ?: return context.query
            val query: Any = context.query
            if (query !is CountQuery) return context.query
            operation.countLimit = query.limit
            return query.upTo(operation.decision.minimumCount) as Q
        }
    }

    /** This count, its limit raised to [minimum] when it is below it; as it is without a limit or a minimum. */
    private fun CountQuery.upTo(minimum: Int?): CountQuery {
        val asked = limit
        return if (minimum == null || asked == null || asked >= minimum) this else CountQuery(filter, minimum)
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

    /** Evaluates [resolver] for [caller] on [dataset] and fails on denial. */
    suspend fun evaluate(
        resolver: DatasetPolicyResolver,
        dataset: QueryDataset,
        operation: QueryType,
        caller: QueryCaller,
    ): DatasetPolicyDecision {
        if (resolver === DatasetPolicyResolver.ALLOW_ALL) return DatasetPolicyDecision.ALLOW
        val acting = caller.caller ?: return DatasetPolicyDecision.ALLOW
        val action = ReadAction(QueryModelRef.Dataset(dataset.name), operation, caller.entry, caller.vouched)
        return evaluate(resolver, dataset, acting, action)
    }

    private suspend fun evaluate(
        resolver: DatasetPolicyResolver,
        dataset: QueryDataset,
        caller: Caller,
        action: ReadAction,
    ): DatasetPolicyDecision {
        if (caller.service) return DatasetPolicyDecision.ALLOW
        val decided = resolver.resolve(caller, dataset, action)
        if (!decided.authorized) {
            throw ReadDeniedException(
                decided.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN,
                "Dataset policy denied ${action.operation} on [${dataset.name}].",
            )
        }
        return decided
    }
}

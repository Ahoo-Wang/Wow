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

import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.DeclarationValue

/**
 * Dynamic column-level access action returned by a Layer 3 [DatasetPolicyResolver].
 *
 * Strictness order is `DENY > REDACT > MASK > ALLOW`: composing two decisions always takes the stricter action
 * ([stricterOf]), and a column whose static lineage is [SensitivityLevel.CONFIDENTIAL] can never be downgraded to
 * [ALLOW].
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class ColumnAction(val severity: Int) {
    /** Column stays readable according to its static schema sensitivity. */
    ALLOW(0),

    /** Column value is masked before returning to the caller (text columns are masked; non-text columns yield `null`). */
    MASK(1),

    /** Column value is redacted (`null` or omitted from the response). */
    REDACT(2),

    /** Column is denied: it cannot be projected, filtered, sorted, or aggregated. */
    DENY(3),
    ;

    /** The stricter of this action and [other] under `DENY > REDACT > MASK > ALLOW`. */
    fun stricterOf(other: ColumnAction): ColumnAction = if (this.severity >= other.severity) this else other
}

/**
 * Enterprise policy overlay decision returned by [DatasetPolicyResolver.resolve] (Layer 3):
 *
 * - [authorized]: whether the caller may run the action at all; when false, [denyCode] names the problem code
 *   (defaulting to [FrameworkCodes.AUTH_FORBIDDEN]) and [rowFilter] is [AccessPredicate.Denied].
 * - [rowFilter]: additional row-level predicate always intersected via `AND` with source aggregate policies
 *   (tighten-only, never loosening source restrictions).
 * - [columnActions]: dynamic per-column actions (`ALLOW`/`MASK`/`REDACT`/`DENY`); never weakens static
 *   [SensitivityLevel.CONFIDENTIAL] lineage to plaintext.
 * - [minGroupCount]: optional k-anonymity minimum group bucket threshold (`>= 1`). Above 1 it fails closed on
 *   row-level reads (`SINGLE`, `LIST`, `PAGED`, `CURSOR`, `STREAM`), suppresses `COUNT` values in `1..minGroupCount-1`
 *   to `0`, refuses the window metrics (`TOTAL`, `RUNNING`, `PREVIOUS`, `RANK`), which are computed from every group,
 *   the hidden ones among them, and hides an `AGGREGATION` group where a metric is computed from 1 to the minimum less
 *   1 of its records: those its own filter holds whose fields it reads hold a value. What it leaves: it counts the
 *   rows aggregated, so with `elements` it counts elements and one record of as many elements passes it, and an
 *   element that leaves a field empty is not counted out, nor is a record of an empty array, nor a record that leaves
 *   empty a field its storage cannot test for presence (there, a column that always holds a value) or a field that may
 *   hold an array (one no metric filter may name), whether or not its storage could test it; `MIN`, `MAX`, `ANY`,
 *   `FIRST`, `LAST` and a `PERCENTILE` near 0 or 100 answer one record's value out of a group however large; a
 *   division by zero counts the record it leaves empty; and two metrics, or two queries, whose filters differ by one
 *   record answer that record by their difference. A policy that must stop these denies the columns or the metrics.
 *
 * Fields may be added: construct one with [of], [ALLOW], or [deny].
 */
@WowSpi
class DatasetPolicyDecision @InternalWowApi constructor(
    val authorized: Boolean = true,
    val denyCode: String? = null,
    val rowFilter: AccessPredicate = if (authorized) AccessPredicate.Allowed else AccessPredicate.Denied,
    columnActions: Map<String, ColumnAction> = emptyMap(),
    val minGroupCount: Int? = null,
) {
    /** Dynamic column-level actions keyed by logical column path. */
    val columnActions: Map<String, ColumnAction> = columnActions.toMap()

    init {
        require(!authorized || denyCode == null) {
            "An authorized DatasetPolicyDecision cannot carry a denyCode ($denyCode)."
        }
        require(denyCode == null || denyCode.isNotBlank()) { "A denyCode, when present, must not be blank." }
        require(minGroupCount == null || minGroupCount >= 1) {
            "minGroupCount must be at least 1, got $minGroupCount."
        }
        require(this.columnActions.keys.all { it.isNotBlank() }) {
            "Column names in columnActions must not be blank."
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetPolicyDecision && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetPolicyDecision(authorized=$authorized, denyCode=$denyCode, rowFilter=$rowFilter, " +
            "columnActions=$columnActions, minGroupCount=$minGroupCount)"

    private fun valueFields(): List<Any?> = listOf(authorized, denyCode, rowFilter, columnActions, minGroupCount)

    companion object {
        /** Allows the read with no extra row, column, or k-anonymity restrictions. */
        @JvmField
        val ALLOW: DatasetPolicyDecision = DatasetPolicyDecision()

        /** Denies the read with [code] (defaulting to [FrameworkCodes.AUTH_FORBIDDEN]). */
        @JvmStatic
        @JvmOverloads
        fun deny(code: String = FrameworkCodes.AUTH_FORBIDDEN): DatasetPolicyDecision =
            DatasetPolicyDecision(authorized = false, denyCode = code, rowFilter = AccessPredicate.Denied)

        /** A [DatasetPolicyDecision] of the given fields; parameters added later come last, with defaults. */
        @JvmStatic
        @JvmOverloads
        fun of(
            authorized: Boolean = true,
            denyCode: String? = null,
            rowFilter: AccessPredicate = if (authorized) AccessPredicate.Allowed else AccessPredicate.Denied,
            columnActions: Map<String, ColumnAction> = emptyMap(),
            minGroupCount: Int? = null,
        ): DatasetPolicyDecision = DatasetPolicyDecision(
            authorized = authorized,
            denyCode = denyCode,
            rowFilter = rowFilter,
            columnActions = columnActions,
            minGroupCount = minGroupCount,
        )
    }
}

/**
 * Layer 3 of a dataset's policy, the enterprise's own: integrates external PDPs (such as CoSec 8 data policies) to add
 * row filters, dynamic per-column actions, and k-anonymity thresholds on top of the source aggregates' access policies.
 * Those come first: Layer 1 is a policy's declarative rule, published with the dataset and judged on any node; Layer 2
 * asks the service that owns a source whose policy is code.
 *
 * Implementations are strictly tighten-only: every [DatasetPolicyDecision] is intersected via `AND` with source
 * aggregate policies ([DatasetPolicyDecisions.intersectRowFilter]) and cannot downgrade static
 * [SensitivityLevel.CONFIDENTIAL] lineage back to plaintext ([DatasetPolicyDecisions.enforceConfidentialFloor]).
 */
@WowSpi
fun interface DatasetPolicyResolver {
    /** Resolves enterprise policy restrictions for [caller] reading [dataset] via [action]. */
    suspend fun resolve(caller: Caller, dataset: QueryDataset, action: ReadAction): DatasetPolicyDecision

    companion object {
        /** Imposes no extra restrictions beyond the source aggregates' own access policies. */
        @JvmField
        val ALLOW_ALL: DatasetPolicyResolver = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.ALLOW }

        /**
         * Composes [resolvers] monotonically: every resolver's restrictions are intersected via
         * [DatasetPolicyDecisions.intersect], short-circuiting immediately on denial.
         */
        @JvmStatic
        fun allOf(resolvers: List<DatasetPolicyResolver>): DatasetPolicyResolver = when (resolvers.size) {
            0 -> ALLOW_ALL
            1 -> resolvers.single()
            else -> AllOf(resolvers.toList())
        }
    }

    private class AllOf(private val resolvers: List<DatasetPolicyResolver>) : DatasetPolicyResolver {
        override suspend fun resolve(
            caller: Caller,
            dataset: QueryDataset,
            action: ReadAction,
        ): DatasetPolicyDecision {
            var current = DatasetPolicyDecision.ALLOW
            for (resolver in resolvers) {
                current = DatasetPolicyDecisions.intersect(current, resolver.resolve(caller, dataset, action))
                if (!current.authorized) return current
            }
            return current
        }

        override fun toString(): String = "DatasetPolicyResolver.allOf($resolvers)"
    }
}

/**
 * Pure monotonic composition helpers for [DatasetPolicyDecision]: guarantees tighten-only intersection (`AND` on
 * `rowFilter`, `DENY > REDACT > MASK > ALLOW` on `columnActions`, `max` on `minGroupCount`, and non-weakening static
 * `CONFIDENTIAL` lineage enforcement).
 */
@WowSpi
object DatasetPolicyDecisions {
    /** Monotonically intersects [left] and [right] (tighten-only). */
    @JvmStatic
    fun intersect(left: DatasetPolicyDecision, right: DatasetPolicyDecision): DatasetPolicyDecision {
        val authorized = left.authorized && right.authorized
        val denyCode = when {
            authorized -> null
            !left.authorized -> left.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN
            else -> right.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN
        }
        val rowFilter = if (!authorized) {
            AccessPredicate.Denied
        } else {
            andPredicates(left.rowFilter, right.rowFilter)
        }
        val mergedColumns = LinkedHashMap<String, ColumnAction>(left.columnActions)
        right.columnActions.forEach { (column, action) ->
            val existing = mergedColumns[column]
            mergedColumns[column] = existing?.stricterOf(action) ?: action
        }
        val minGroupCount = when {
            left.minGroupCount == null -> right.minGroupCount
            right.minGroupCount == null -> left.minGroupCount
            else -> maxOf(left.minGroupCount, right.minGroupCount)
        }
        return DatasetPolicyDecision(
            authorized = authorized,
            denyCode = denyCode,
            rowFilter = rowFilter,
            columnActions = mergedColumns,
            minGroupCount = minGroupCount,
        )
    }

    /** Folds [decisions] monotonically from [DatasetPolicyDecision.ALLOW]. */
    @JvmStatic
    fun compose(decisions: Iterable<DatasetPolicyDecision>): DatasetPolicyDecision =
        decisions.fold(DatasetPolicyDecision.ALLOW, ::intersect)

    /**
     * Intersects [sourcePolicy] with [decision]'s row restriction via monotonic `AND` (never loosens [sourcePolicy]).
     */
    @JvmStatic
    fun intersectRowFilter(sourcePolicy: AccessPredicate, decision: DatasetPolicyDecision): AccessPredicate =
        if (!decision.authorized) AccessPredicate.Denied else andPredicates(sourcePolicy, decision.rowFilter)

    /**
     * Enforces that no column in [confidentialColumns] is weakened below [floor] (default [ColumnAction.REDACT];
     * [ColumnAction.ALLOW] is forbidden). Stronger existing actions (such as [ColumnAction.DENY]) are preserved.
     */
    @JvmStatic
    @JvmOverloads
    fun enforceConfidentialFloor(
        decision: DatasetPolicyDecision,
        confidentialColumns: Set<String>,
        floor: ColumnAction = ColumnAction.REDACT,
    ): DatasetPolicyDecision {
        require(floor != ColumnAction.ALLOW) {
            "A static CONFIDENTIAL column floor cannot be ALLOW (plaintext)."
        }
        if (confidentialColumns.isEmpty()) return decision
        val enforced = LinkedHashMap<String, ColumnAction>(decision.columnActions)
        confidentialColumns.forEach { column ->
            val existing = enforced[column]
            enforced[column] = existing?.stricterOf(floor) ?: floor
        }
        return DatasetPolicyDecision(
            authorized = decision.authorized,
            denyCode = decision.denyCode,
            rowFilter = decision.rowFilter,
            columnActions = enforced,
            minGroupCount = decision.minGroupCount,
        )
    }

    /**
     * Enforces [floor] across every column of [dataset] whose static declaration carries
     * [SensitivityLevel.CONFIDENTIAL].
     */
    @JvmStatic
    @JvmOverloads
    fun enforceConfidentialFloor(
        decision: DatasetPolicyDecision,
        dataset: QueryDataset,
        floor: ColumnAction = ColumnAction.REDACT,
    ): DatasetPolicyDecision {
        val confidential = dataset.declaration.fields.entries.mapNotNullTo(LinkedHashSet()) { (field, decl) ->
            val mask = (decl.maskRule as? DeclarationValue.Set)?.value
            field.path.takeIf { mask?.level == SensitivityLevel.CONFIDENTIAL }
        }
        return enforceConfidentialFloor(decision, confidential, floor)
    }

    private fun andPredicates(left: AccessPredicate, right: AccessPredicate): AccessPredicate = when {
        left === AccessPredicate.Denied || right === AccessPredicate.Denied -> AccessPredicate.Denied
        left === AccessPredicate.Allowed -> right
        right === AccessPredicate.Allowed -> left
        else -> {
            val parts = buildList {
                if (left is AccessPredicate.AllOf) addAll(left.predicates) else add(left)
                if (right is AccessPredicate.AllOf) addAll(right.predicates) else add(right)
            }
            AccessPredicate.AllOf(parts)
        }
    }
}

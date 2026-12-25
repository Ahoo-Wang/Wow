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
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryFieldSchema
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.lookup
import me.ahoo.wow.query.schema.requireValid
import me.ahoo.wow.query.schema.toPathTemplate

/**
 * Unified protection verdict for one column across query validation, response shaping, audit reporting, and descriptor
 * generation: one verdict covers every position a column can be named in.
 *
 * Forms a bounded join-semilattice under [join]:
 * - Identity: [PLAIN] (`comparable = true`, [Shown.PLAIN])
 * - Absorbing top: [ABSENT] (`comparable = false`, [Shown.ABSENT])
 * - Order on [shown]: `PLAIN < MASKED < NULLED < ABSENT`
 * - Commutative, associative, idempotent, and monotone (never looser than either operand).
 */
@InternalWowApi
@OptIn(WowSpi::class)
data class ColumnVerdict(
    val comparable: Boolean,
    val shown: Shown,
) {
    /** How a column's value appears in a response row, ordered from loosest to strictest. */
    @InternalWowApi
    enum class Shown(val rank: Int) {
        PLAIN(0),
        MASKED(1),
        NULLED(2),
        ABSENT(3),
        ;

        /** The stricter of this visibility and [other]. */
        fun stricterOf(other: Shown): Shown = if (rank >= other.rank) this else other
    }

    /** Whether the column may be projected into a response row (`shown != Shown.ABSENT`). */
    val projectable: Boolean
        get() = shown != Shown.ABSENT

    /** Whether raw values are withheld from responses (`shown != Shown.PLAIN`). */
    val withheld: Boolean
        get() = shown != Shown.PLAIN

    /**
     * Monotonic lattice join of two verdicts: commutative, associative, idempotent, and never looser than either side.
     */
    infix fun join(other: ColumnVerdict): ColumnVerdict = ColumnVerdict(
        comparable = comparable && other.comparable,
        shown = shown.stricterOf(other.shown),
    )

    @InternalWowApi
    companion object {
        val PLAIN: ColumnVerdict = ColumnVerdict(comparable = true, shown = Shown.PLAIN)
        val MASKED_COMPARABLE: ColumnVerdict = ColumnVerdict(comparable = true, shown = Shown.MASKED)
        val MASKED: ColumnVerdict = ColumnVerdict(comparable = false, shown = Shown.MASKED)
        val NULLED: ColumnVerdict = ColumnVerdict(comparable = false, shown = Shown.NULLED)
        val ABSENT: ColumnVerdict = ColumnVerdict(comparable = false, shown = Shown.ABSENT)

        /**
         * Static protection verdict of a column's [SensitivityLevel].
         *
         * [SensitivityLevel.CONFIDENTIAL] is a hard floor: never comparable and never [Shown.PLAIN], even when
         * [revealsDisplay] is enabled.
         */
        fun fromStatic(
            level: SensitivityLevel?,
            displayComparable: Boolean = false,
            revealsDisplay: Boolean = false,
            redacted: Boolean = false,
        ): ColumnVerdict = when (level) {
            null -> PLAIN
            SensitivityLevel.DISPLAY -> when {
                revealsDisplay -> PLAIN
                redacted -> ColumnVerdict(comparable = displayComparable, shown = Shown.NULLED)
                displayComparable -> MASKED_COMPARABLE
                else -> MASKED
            }
            SensitivityLevel.CONFIDENTIAL -> if (redacted) NULLED else MASKED
        }

        /**
         * Dynamic protection verdict of a Layer 3 [ColumnAction].
         *
         * [ColumnAction.MASK] is unconditionally non-comparable and yields [Shown.MASKED] only for proven scalar text
         * columns ([textValued]); non-text columns (numbers, booleans, arrays, objects, or untyped fields) resolve to
         * [Shown.NULLED] so responses keep their declared wire types instead of injecting string literals.
         */
        fun fromDynamic(
            action: ColumnAction,
            textValued: Boolean,
        ): ColumnVerdict = when (action) {
            ColumnAction.ALLOW -> PLAIN
            ColumnAction.MASK -> if (textValued) MASKED else NULLED
            ColumnAction.REDACT -> NULLED
            ColumnAction.DENY -> ABSENT
        }
    }
}

/** Static [ColumnVerdict] of this resolved field for filtering/sorting or aggregation. */
internal fun QueryFieldSchema.staticVerdict(aggregation: Boolean): ColumnVerdict =
    ColumnVerdict.fromStatic(
        level = protection,
        displayComparable = if (aggregation) aggregationFilterable else comparable,
    )

/** Rejects raw comparison of a non-comparable field unless admission itself appended the filter ([trusted]). */
internal fun QueryFieldSchema.requireComparable(trusted: Boolean, aggregation: Boolean, logical: QueryField<*>) {
    requireValid(trusted || staticVerdict(aggregation).comparable) { QueryViolation.ProtectedComparison(logical) }
}

/** Rejects aggregation over any field whose [ColumnVerdict] withholds raw values. */
internal fun QueryFieldSchema.requireAggregatable(logical: QueryField<*>) {
    requireValid(!staticVerdict(aggregation = true).withheld) { QueryViolation.ProtectedAggregation(logical) }
}

/** [path] with every alias it equals or starts with resolved to its canonical column path. */
internal fun LogicalQuerySchema.canonicalPath(path: String): String {
    if (!QueryField.isPath(path) || aliases.isEmpty()) return path
    var current: QueryField<*> = QueryField(path)
    repeat(aliases.size) {
        val next = canonical(current)
        if (next == current) return current.path
        current = next
    }
    return current.path
}

/**
 * The canonical path of [column] when it is a syntactically valid path and the model describes a declared field, map
 * entry, array-element property, opaque field, or child of a free object there; `null` otherwise.
 */
internal fun LogicalQuerySchema.columnOf(column: String): String? {
    if (!QueryField.isPath(column)) return null
    val path = canonicalPath(column)
    val field = QueryField(path)
    if (canonical(field) != field) return null
    return path.takeIf { root.lookup(field.toPathTemplate(), ignoreFreeRoot = true).isNotEmpty() }
}

/** The logical value at the canonical [path], or `null` where the model describes none. */
internal fun LogicalQuerySchema.valueAt(path: String): QueryValueSchema? =
    if (QueryField.isPath(path)) value(QueryField(path).toPathTemplate()) else null

/** Whether this value, or any alternative of a union, carries a static schema [QueryValueSchema.maskRule]. */
internal fun QueryValueSchema.hasStaticMask(): Boolean =
    maskRule != null || (kind == QueryValueKind.UNION && alternatives.any { it.hasStaticMask() })

/** The static protection verdict at the canonical [path] (strictest across union alternatives). */
internal fun LogicalQuerySchema.staticVerdict(path: String): ColumnVerdict {
    val node = valueAt(path) ?: return ColumnVerdict.PLAIN
    return node.staticVerdict(sensitivity)
}

private fun QueryValueSchema.staticVerdict(policy: QuerySensitivityPolicy): ColumnVerdict {
    if (kind == QueryValueKind.UNION) {
        return alternatives.map { it.staticVerdict(policy) }.fold(ColumnVerdict.PLAIN, ColumnVerdict::join)
    }
    val rule = maskRule ?: return ColumnVerdict.PLAIN
    return ColumnVerdict.fromStatic(
        level = rule.level,
        displayComparable = policy.comparable(rule.level),
        redacted = rule.mask == QueryMask.REDACT,
    )
}

/** Whether this value proves it holds only scalar text (`QueryValueType.STRING`). */
internal val QueryValueSchema.textValued: Boolean
    get() = when (kind) {
        QueryValueKind.SCALAR -> valueTypes == setOf(QueryValueType.STRING)
        QueryValueKind.UNION -> alternatives.all { it.textValued }
        else -> false
    }

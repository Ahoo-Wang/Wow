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
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryFieldSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.requireValid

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
         * [ColumnAction.MASK] produces [Shown.MASKED] only for proven scalar text columns ([textValued]); non-text
         * columns (numbers, booleans, arrays, objects, or untyped fields) resolve to [Shown.NULLED] so responses keep
         * their declared wire types instead of injecting string literals. When a column already carries a static mask
         * ([staticallyMasked]), dynamic [ColumnAction.MASK] yields [MASKED_COMPARABLE] so joining with its static
         * verdict preserves static comparability and mask shape.
         */
        fun fromDynamic(
            action: ColumnAction,
            textValued: Boolean,
            staticallyMasked: Boolean = false,
        ): ColumnVerdict = when (action) {
            ColumnAction.ALLOW -> PLAIN
            ColumnAction.MASK -> when {
                staticallyMasked -> MASKED_COMPARABLE
                textValued -> MASKED
                else -> NULLED
            }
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

/**
 * Resolves the [QueryFieldDeclaration] at [canonicalPath] within [dataset], descending through object properties,
 * array items, and union alternatives.
 */
internal fun fieldDeclarationOf(dataset: QueryDataset, canonicalPath: String): QueryFieldDeclaration? {
    if (!QueryField.isPath(canonicalPath)) return null
    dataset.declaration.fields[QueryField(canonicalPath)]?.let { return it }
    val segments = canonicalPath.split('.')
    if (segments.size < 2) return null
    val root = dataset.declaration.fields[QueryField(segments.first())] ?: return null
    return descendDeclaration(root, segments.drop(1))
}

private fun descendDeclaration(declaration: QueryFieldDeclaration, segments: List<String>): QueryFieldDeclaration? {
    if (segments.isEmpty()) return declaration
    val head = segments.first()
    val tail = segments.drop(1)
    (declaration.properties as? DeclarationValue.Set)?.value?.get(head)?.let { child ->
        return descendDeclaration(child, tail)
    }
    (declaration.items as? DeclarationValue.Set)?.value?.let { item ->
        descendDeclaration(item, segments)?.let { return it }
    }
    (declaration.alternatives as? DeclarationValue.Set)?.value?.forEach { alt ->
        descendDeclaration(alt, segments)?.let { return it }
    }
    return null
}

/**
 * Whether [declaration] proves this column holds only scalar text (`QueryValueType.STRING`). Only a proven text column
 * accepts a masked string literal under dynamic `MASK`; any other column resolves to [ColumnVerdict.Shown.NULLED].
 */
internal fun isTextValued(declaration: QueryFieldDeclaration?): Boolean {
    if (declaration == null) return false
    val kind = (declaration.kind as? DeclarationValue.Set)?.value
    if (kind != null && kind != QueryValueKind.SCALAR) return false
    if ((declaration.properties as? DeclarationValue.Set)?.value?.isNotEmpty() == true) return false
    if ((declaration.items as? DeclarationValue.Set)?.value != null) return false
    if ((declaration.additionalProperties as? DeclarationValue.Set)?.value != null) return false
    val alternatives = (declaration.alternatives as? DeclarationValue.Set)?.value
    if (!alternatives.isNullOrEmpty()) return alternatives.all(::isTextValued)
    val types = (declaration.valueTypes as? DeclarationValue.Set)?.value ?: return false
    return types == setOf(QueryValueType.STRING)
}

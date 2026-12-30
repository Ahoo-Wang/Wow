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

package me.ahoo.wow.analytics.catalog.domain.source

import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.keyOf
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/**
 * The rules of a source's sensitivity: it only goes up on its own; going down takes a privileged
 * reviewer's approval.
 *
 * - [claimed] is what a `wow_catalog` row says, with each raw JSON column (`state`, `payload`, `events`) at the
 *   highest level of the values below it.
 * - [adopt] merges a row's claim into what the source gives now: a value the row raises is raised, one it keeps
 *   keeps the source's (an analyst may have tightened it), and one it lowers or no longer names keeps the source's
 *   level and is pending review.
 * - [approve] gives the pending values what the row now claims.
 */
internal object SourceSensitivity {
    /** The order of the levels: not sensitive, then [SensitivityLevel.DISPLAY], then [SensitivityLevel.CONFIDENTIAL]. */
    fun rank(level: SensitivityLevel?): Int =
        level?.let { l -> SensitivityLevel.entries.count { it.isLooserThan(l) } + 1 } ?: 0

    /**
     * Whether replacing [was] with [now] weakens protection: lowering or removing the sensitivity level, masking what was
     * redacted, clearing or changing a custom strategy, or keeping more prefix or suffix characters. A redacted value
     * shows nothing, so redacting one never weakens the mask it had.
     */
    fun loosens(was: FieldSensitivity, now: FieldSensitivity?): Boolean {
        if (was.level == null) return false
        if (now == null || SensitivityLevel.compare(now.level, was.level) < 0) return true
        if (was.redact || now.redact) return !now.redact
        if (was.strategy != null && now.strategy != was.strategy) return true
        return now.keepPrefix > was.keepPrefix || now.keepSuffix > was.keepSuffix
    }

    /**
     * [sensitive] with each raw JSON column of [columns] above a value of it, at the highest level of the values below
     * it, and redacted when any of them is: a mask of the whole column would show how long that value is.
     */
    fun claimed(sensitive: List<FieldSensitivity>, columns: List<SourceColumn>): List<FieldSensitivity> {
        val merged = mergeStrictest(sensitive).values.toList()
        val names = columns.mapTo(HashSet()) { it.name }
        val listed = merged.mapTo(HashSet()) { it.keyOf() }
        val raw = merged.filter { '.' in it.path }
            .groupBy { it.path.substringBefore('.') }
            .filterKeys { it in names && it !in listed }
            .map { (column, values) ->
                FieldSensitivity(
                    column,
                    values.mapNotNull { it.level }.reduceOrNull(SensitivityLevel::stricterOf),
                    redact = values.any { it.redact },
                )
            }
        return merged + raw
    }

    /**
     * Whether [held], the claim a source took from a row, redacts all that [claimed], the same row as it is read now,
     * redacts. A claim taken while a redact was read as a full mask does not, and its row is adopted again.
     */
    fun holdsRedacts(held: List<FieldSensitivity>, claimed: List<FieldSensitivity>): Boolean {
        val redacted = held.filter { it.redact }.mapTo(HashSet()) { it.keyOf() }
        return claimed.all { !it.redact || it.keyOf() in redacted }
    }

    /** What the source gives once it adopts [claimed], from [current] and the [previous] claim, and the keys pending. */
    fun adopt(
        current: List<FieldSensitivity>,
        previous: List<FieldSensitivity>,
        claimed: List<FieldSensitivity>,
        pending: List<String>,
    ): Pair<List<FieldSensitivity>, List<String>> {
        val now = current.associateBy { it.keyOf() }
        val before = previous.associateBy { it.keyOf() }
        val next = mergeStrictest(claimed)
        val pendingNow = linkedSetOf<String>()
        val result = (now.keys + next.keys).map { key ->
            val held = now[key]
            val claim = next[key]
            val lowered = before[key]?.let { old -> loosens(old, claim) } ?: false
            val kept = when {
                claim == null -> now.getValue(key)
                held == null -> claim
                else -> tighten(held, claim)
            }
            if (lowered || (key in pending && loosens(kept, claim))) {
                pendingNow += key
            }
            kept
        }
        return result to pendingNow.toList()
    }

    /**
     * Merges duplicate claims sharing the same [keyOf] commutatively by taking the strictest sensitivity level and
     * strictest mask across all entries, so row order never weakens sensitivity tightening.
     */
    private fun mergeStrictest(marks: List<FieldSensitivity>): Map<String, FieldSensitivity> {
        val merged = linkedMapOf<String, FieldSensitivity>()
        for (mark in marks) {
            val key = mark.keyOf()
            val existing = merged[key]
            merged[key] = if (existing == null) mark else combineStrictest(existing, mark)
        }
        return merged
    }

    private fun combineStrictest(left: FieldSensitivity, right: FieldSensitivity): FieldSensitivity {
        val leftLevel = left.level ?: return right
        val rightLevel = right.level ?: return left
        val level = checkNotNull(SensitivityLevel.stricterOf(leftLevel, rightLevel))
        if (left.redact || right.redact) return left.redactedAt(level)
        val leftStrategy = left.strategy
        val rightStrategy = right.strategy
        val strategy = when {
            leftStrategy == null -> rightStrategy
            rightStrategy == null -> leftStrategy
            else -> minOf(leftStrategy, rightStrategy)
        }
        return left.copy(
            level = level,
            keepPrefix = if (strategy != null) 0 else minOf(left.keepPrefix, right.keepPrefix),
            keepSuffix = if (strategy != null) 0 else minOf(left.keepSuffix, right.keepSuffix),
            strategy = strategy,
        )
    }

    /**
     * Merges [claim] into [held] without loosening protection: takes the higher level and the stricter mask of both,
     * preserving an existing custom strategy until an approver approves changing or removing it. What either redacts is
     * redacted.
     */
    private fun tighten(held: FieldSensitivity, claim: FieldSensitivity): FieldSensitivity {
        val heldLevel = held.level ?: return claim
        val claimLevel = claim.level ?: return held
        val level = checkNotNull(SensitivityLevel.stricterOf(heldLevel, claimLevel))
        if (held.redact || claim.redact) return held.redactedAt(level)
        val strategy = held.strategy ?: claim.strategy
        return held.copy(
            level = level,
            keepPrefix = if (strategy != null) 0 else minOf(held.keepPrefix, claim.keepPrefix),
            keepSuffix = if (strategy != null) 0 else minOf(held.keepSuffix, claim.keepSuffix),
            strategy = strategy,
        )
    }

    /** This value redacted at [level], which leaves it no other mask. */
    private fun FieldSensitivity.redactedAt(level: SensitivityLevel): FieldSensitivity =
        copy(level = level, keepPrefix = 0, keepSuffix = 0, strategy = null, redact = true)

    /** What the source gives once the [keys] pending take what [claimed] says of them; a value it names no more goes. */
    fun approve(
        current: List<FieldSensitivity>,
        claimed: List<FieldSensitivity>,
        keys: Set<String>
    ): List<FieldSensitivity> {
        val next = mergeStrictest(claimed)
        val kept = current.filter { it.keyOf() !in keys }
        val approved = keys.mapNotNull { next[it] }
        return kept + approved
    }
}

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
     * Whether replacing [was] with [now] weakens protection: lowering or removing the sensitivity level, clearing or
     * changing a custom strategy, or keeping more prefix or suffix characters.
     */
    fun loosens(was: FieldSensitivity, now: FieldSensitivity?): Boolean {
        if (was.level == null) return false
        if (now == null || SensitivityLevel.compare(now.level, was.level) < 0) return true
        if (was.strategy != null && now.strategy != was.strategy) return true
        return now.keepPrefix > was.keepPrefix || now.keepSuffix > was.keepSuffix
    }

    /** [sensitive] with each raw JSON column of [columns] above a value of it, at that value's highest level. */
    fun claimed(sensitive: List<FieldSensitivity>, columns: List<SourceColumn>): List<FieldSensitivity> {
        val names = columns.mapTo(HashSet()) { it.name }
        val listed = sensitive.mapTo(HashSet()) { it.keyOf() }
        val raw = sensitive.filter { '.' in it.path }
            .groupBy { it.path.substringBefore('.') }
            .filterKeys { it in names && it !in listed }
            .map { (column, values) ->
                FieldSensitivity(column, values.mapNotNull { it.level }.reduceOrNull(SensitivityLevel::stricterOf))
            }
        return sensitive + raw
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
        val next = claimed.associateBy { it.keyOf() }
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
     * Merges [claim] into [held] without loosening protection: takes the higher level and the stricter mask of both,
     * preserving an existing custom strategy until an approver approves changing or removing it.
     */
    private fun tighten(held: FieldSensitivity, claim: FieldSensitivity): FieldSensitivity {
        if (held.level == null) return claim
        if (SensitivityLevel.compare(claim.level, held.level) < 0) return held
        val strategy = held.strategy ?: claim.strategy
        return held.copy(
            level = claim.level,
            keepPrefix = if (strategy != null) 0 else minOf(held.keepPrefix, claim.keepPrefix),
            keepSuffix = if (strategy != null) 0 else minOf(held.keepSuffix, claim.keepSuffix),
            strategy = strategy,
        )
    }

    /** What the source gives once the [keys] pending take what [claimed] says of them; a value it names no more goes. */
    fun approve(
        current: List<FieldSensitivity>,
        claimed: List<FieldSensitivity>,
        keys: Set<String>
    ): List<FieldSensitivity> {
        val next = claimed.associateBy { it.keyOf() }
        val kept = current.filter { it.keyOf() !in keys }
        val approved = keys.mapNotNull { next[it] }
        return kept + approved
    }
}

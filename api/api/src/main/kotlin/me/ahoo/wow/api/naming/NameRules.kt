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

package me.ahoo.wow.api.naming

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.schedule.ScheduleJobs
import java.util.Locale

/**
 * The naming rules of a model, one definition the compiler, the kernel's model DSL and the Kotlin contract
 * generator all ask, so that none accepts a name another cannot use; the TypeScript generator's copy
 * (`typescript/wow-generator/src/manifest/nameRules.ts`) is held equal to it by the cases of
 * `typescript/wow-generator/test/fixtures/name-rules.json`, which a test of each reads.
 *
 * - A **name** ([NAME_PATTERN]) is an aggregate's, a command's, an event's, a processor's or a handler's, written
 *   with `@Name` or taken from the class or the function: a letter, then letters, digits, `_` and `-`. A dot is never
 *   part of one, since it joins the names (`context.aggregate.Command`, `processor.handler`).
 * - A **code** ([CODE_PATTERN]) is a rejection code (`@ErrorCode`): segments joined by dots, each a letter or a
 *   digit, then letters, digits, `_` and `-`; a local code is one segment.
 * - A **framework name** ([FRAMEWORK_NAME_PATTERN]) is one of Wow's own, which no domain declares: `wow`, then names
 *   after dots (`wow.lifecycle.DeleteAggregate`, `wow.snapshot`).
 * - An **aggregate's name** ([AGGREGATE_NAME_PATTERN]) is a name with no two separators (`_`, `-`) in a row: it is a
 *   part of the names of its storage ([storagePart]), where `__` joins the context and the aggregate
 *   (`wow_snapshot__<context>__<aggregate>`), so a `__` of its own would make two declarations one table.
 *
 * The rules are ASCII, and narrower than "an identifier can be taken from it": a name is also a segment of a topic
 * (`wow.<context>.<aggregate>.state`), of a URL path and of a `Wow-Wait` hop, which take nothing else, so widening a
 * rule to what Kotlin or TypeScript reads as an identifier would admit names those cannot carry.
 */
@InternalWowApi
object NameRules {
    /** What a name matches. */
    const val NAME_PATTERN: String = "[A-Za-z][A-Za-z0-9_-]*"

    /** What a segment of a code matches. */
    const val CODE_SEGMENT_PATTERN: String = "[A-Za-z0-9][A-Za-z0-9_-]*"

    /** What a code matches: its segments, joined by dots. */
    const val CODE_PATTERN: String = "$CODE_SEGMENT_PATTERN(?:\\.$CODE_SEGMENT_PATTERN)*"

    /** What a name of the framework's own matches. */
    const val FRAMEWORK_NAME_PATTERN: String = "wow(?:\\.$NAME_PATTERN)+"

    /** What an aggregate's name matches: a name ([NAME_PATTERN]) without two separators in a row. */
    const val AGGREGATE_NAME_PATTERN: String = "[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?"

    private const val SNAPSHOT_AGGREGATE: String = "snapshot"

    private val RESERVED_AGGREGATE_REASONS: Map<String, String> = linkedMapOf(
        ScheduleJobs.AGGREGATE to "used by the context's built-in job aggregate",
        SNAPSHOT_AGGREGATE to "used by the context's built-in snapshot rebuild aggregate",
    )

    /**
     * The aggregate names reserved for each context's built-in aggregates (`<context>.schedule` and
     * `<context>.snapshot`), compared without regard to ASCII letter case since stores fold names to lower case.
     */
    val RESERVED_AGGREGATE_NAMES: Set<String> = RESERVED_AGGREGATE_REASONS.keys

    private val NAME = Regex(NAME_PATTERN)
    private val CODE_SEGMENT = Regex(CODE_SEGMENT_PATTERN)
    private val FRAMEWORK_NAME = Regex(FRAMEWORK_NAME_PATTERN)
    private val AGGREGATE_NAME = Regex(AGGREGATE_NAME_PATTERN)
    private val OUTSIDE_STORAGE_PART = Regex("[^a-z0-9_]")
    private val SEPARATORS_IN_A_ROW = Regex("[_-]{2,}")

    /** Whether [name] is a name. */
    fun isName(name: String): Boolean = NAME.matches(name)

    /** Whether [code] is a code. */
    fun isCode(code: String): Boolean = code.split('.').all(CODE_SEGMENT::matches)

    /** Whether [name] is a name of the framework's own. */
    fun isFrameworkName(name: String): Boolean = FRAMEWORK_NAME.matches(name)

    /** Whether [name] is an aggregate's name: a name without two separators in a row. */
    fun isAggregateName(name: String): Boolean = AGGREGATE_NAME.matches(name)

    /**
     * [name] as a part of a storage name, the one fold every store applies to a context's and an aggregate's name (a
     * table, a collection, an index): lower-cased (ASCII), each character outside `[a-z0-9_]` replaced by `_`. Two
     * aggregates of a context whose names fold to one part would share their storage, which reading a Manifest
     * refuses. Neither an aggregate's name ([isAggregateName]) nor a context's (`ContextName`) folds to a part holding
     * `__`, and an aggregate's starts with a letter, so `<context>__<aggregate>` splits one way only.
     */
    fun storagePart(name: String): String = name.lowercase(Locale.ROOT).replace(OUTSIDE_STORAGE_PART, "_")

    /**
     * Why [name], a name, cannot be an aggregate's: two separators in a row, as what follows its subject in a sentence
     * (`<subject> has …`, without a full stop); null when it has none. A name that is not one is [nameProblem]'s.
     */
    fun aggregateNameProblem(name: String): String? {
        val run = SEPARATORS_IN_A_ROW.find(name)?.value ?: return null
        return "has two separators in a row (\"$run\"), which fold to the \"__\" that joins the context and the " +
            "aggregate in the names of its storage (wow_snapshot__<context>__<aggregate>), so two declarations could " +
            "name one table; an aggregate's name holds no two of '_' and '-' in a row ($AGGREGATE_NAME_PATTERN)"
    }

    /**
     * The pairs of [names], aggregates of one context, whose storage parts ([storagePart]) are equal while the names
     * differ: each later name with the first name of its part, in [names]' order.
     */
    fun storageClashes(names: List<String>): List<Pair<String, String>> {
        val first = mutableMapOf<String, String>()
        return names.mapNotNull { name ->
            val held = first.putIfAbsent(storagePart(name), name)
            if (held != null && held != name) name to held else null
        }
    }

    /**
     * Why the aggregate [name] cannot stand beside the aggregate [other] of its context, whose storage part is the
     * same: as what follows its subject in a sentence (`<subject> …`), without a full stop.
     */
    fun storageClashProblem(name: String, other: String): String =
        "takes the storage name \"${storagePart(name)}\" of the aggregate $other: the names of storage are " +
            "lower-cased and read '-' as '_', so the two would share their tables, collections and indices; rename one"

    /** Whether [name] is an aggregate name the framework reserves (ignoring ASCII case). */
    fun isReservedAggregateName(name: String): Boolean = name.lowercase(Locale.ROOT) in RESERVED_AGGREGATE_REASONS

    /**
     * Why [name] is reserved as an aggregate name, as what follows its subject in a sentence
     * (`<subject> takes the reserved name …`, without a full stop); null when it is not reserved.
     */
    fun reservedAggregateProblem(name: String): String? {
        val canonical = name.lowercase(Locale.ROOT)
        val reason = RESERVED_AGGREGATE_REASONS[canonical] ?: return null
        return "takes the reserved name \"$canonical\" ($reason)"
    }

    /**
     * Why [name] is no name, as what follows its subject in a sentence (`<subject> is not a name: …`, without a full
     * stop); null when it is one.
     */
    fun nameProblem(name: String): String? = if (isName(name)) {
        null
    } else {
        "is not a name: a name starts with a letter and holds only letters, digits, '_' and '-' ($NAME_PATTERN), " +
            "such as order-item; a dot separates a context, an aggregate and a type, and the generated contracts " +
            "take an identifier from every name"
    }

    /**
     * Why [code] is no code, as what follows its subject in a sentence (`<subject> is not a code: …`, without a full
     * stop), naming the segment at fault; null when it is one.
     */
    fun codeProblem(code: String): String? {
        val segments = code.split('.')
        val at = segments.indexOfFirst { !CODE_SEGMENT.matches(it) }
        if (at < 0) {
            return null
        }
        val fault = when {
            segments[at].isNotEmpty() -> "its segment \"${segments[at]}\" is not one"
            segments.size == 1 -> "it is empty"
            at == segments.lastIndex -> "its last segment is empty (it ends in a dot)"
            at == 0 -> "its first segment is empty (it starts with a dot)"
            else -> "its segment ${at + 1} is empty (two dots in a row)"
        }
        return "is not a code: $fault; a code is segments joined by dots, each starting with a letter or a digit and " +
            "holding only letters, digits, '_' and '-' ($CODE_SEGMENT_PATTERN), such as shop.cart.out-of-stock"
    }
}

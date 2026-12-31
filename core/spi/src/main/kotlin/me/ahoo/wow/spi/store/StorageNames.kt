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

package me.ahoo.wow.spi.store

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The names of what a context's storage takes, a table, a collection or an index: one rule for every store, so one
 * context's storage has the same names on each. They are frozen: a name made otherwise would be other storage.
 *
 * A name past its room is cut and ends in `__0` and 8 hex digits. No whole name reads so: what follows a `__` there is
 * a context's name, an aggregate's or a suffix, and each starts with a letter. So a shortened name is never the whole
 * name of something else.
 */
@InternalWowApi
object StorageNames {
    /** The longest name: PostgreSQL's identifier limit, in bytes; the names made of [part]s are ASCII. */
    const val MAX_LENGTH: Int = 63

    /** The kinds of storage an aggregate has its own of, on whichever store: the prefixes of `<prefix>__<context>__<aggregate>`. */
    val AGGREGATE_KINDS: Set<String> =
        setOf("wow_log", "wow_claim", "wow_snapshot", "wow_events", "wow_timer", "wow_reservation")

    /** The kinds of storage a context has one of, on whichever store: the prefixes of `<prefix>__<context>`. */
    val CONTEXT_KINDS: Set<String> = setOf("wow_log_partition")

    /** What joins the kept part of a shortened name to its hash: `__` and a digit, which no part starts with. */
    private const val MARK = "__0"
    private const val HASH_LENGTH = 8
    private const val CUT_LENGTH = MARK.length + HASH_LENGTH

    /** How much of a name past [MAX_LENGTH] is kept before [MARK] and its hash. */
    private const val KEPT_LENGTH = MAX_LENGTH - CUT_LENGTH

    /** How a shortened name ends, or a name derived from one, which has its suffix after. */
    private val SHORTENED = Regex("$MARK[0-9a-f]{$HASH_LENGTH}(?:__.*)?$")
    private val SUFFIX = Regex("[a-z][a-z0-9]*(?:_[a-z0-9]+)*")

    /** [name] as a part of a storage name: the one fold of every store, [NameRules.storagePart]. */
    fun part(name: String): String = NameRules.storagePart(name)

    /** `<prefix>__<context>`, [context] as [part] makes it, within [MAX_LENGTH] as [limited] makes it. */
    fun of(prefix: String, context: String): String = limited(base(prefix, context))

    /** `<prefix>__<context>__<aggregate>`, each part as [part] makes it, within [MAX_LENGTH] as [limited] makes it. */
    fun of(prefix: String, context: String, aggregate: String): String =
        limited(base(prefix, context) + "__" + part(aggregate))

    /**
     * The shortest prefix shared by every name of [context] under [prefix] (`of(prefix, context, aggregate)`), whether
     * whole or shortened at [MAX_LENGTH]: what a store's catalog is scanned by before [matchesContext].
     */
    fun scanPrefix(prefix: String, context: String): String {
        val base = base(prefix, context)
        return if (keepsWholeBase(base)) base + "__" else kept(base, KEPT_LENGTH)
    }

    /**
     * Whether [name] has the shape of a per-aggregate name of [context] under [prefix] (`of(prefix, context, ...)`),
     * including a long one shortened at [MAX_LENGTH].
     */
    fun matchesContext(prefix: String, context: String, name: String): Boolean {
        val base = base(prefix, context)
        if (name.startsWith(base + "__")) {
            return if (name.startsWith(base + MARK)) {
                name.length == base.length + CUT_LENGTH && SHORTENED.matchesAt(name, base.length)
            } else {
                true
            }
        }
        if (keepsWholeBase(base)) return false
        val kept = kept(base, KEPT_LENGTH)
        return name.length == kept.length + CUT_LENGTH && name.startsWith(kept) &&
            SHORTENED.matchesAt(name, kept.length)
    }

    /**
     * [name] within [MAX_LENGTH]: a longer one is cut and gets `__0` and the first 8 hex digits of the SHA-256 of the
     * whole name (`manifest-tools` derives index names by it too), so two long names that share a prefix stay
     * distinct, where PostgreSQL would silently cut both to one identifier. One that fits and already reads as
     * shortened is refused, since it could be another's.
     */
    fun limited(name: String): String = limitedTo(name, MAX_LENGTH)

    /**
     * `<base>__<suffix>` within [MAX_LENGTH]: `__<suffix>` is kept whole and only [base] is cut and hashed when the
     * joined name would pass [MAX_LENGTH], so a derived index or constraint name keeps its suffix and never takes the
     * shape of a base table name.
     */
    fun limited(base: String, suffix: String): String {
        require(SUFFIX.matches(suffix)) {
            "A derived identifier suffix is lower-case words joined by single '_', starting with a letter: \"$suffix\"."
        }
        val tail = "__$suffix"
        return limitedTo(base, MAX_LENGTH - tail.length) + tail
    }

    private fun base(prefix: String, context: String): String = prefix + "__" + part(context)

    /**
     * Whether every name made of [base] starts with `<base>__`, a shortened one included. [kept] drops the `_` at the
     * cut, so a [base] that ends with one and reaches within 2 characters of the cut would lose its own.
     */
    private fun keepsWholeBase(base: String): Boolean =
        base.length <= KEPT_LENGTH && (base.length < KEPT_LENGTH - 2 || !base.endsWith('_'))

    /** The first [length] characters of [name] without the `_` they end in, so that [MARK] never makes `___`. */
    private fun kept(name: String, length: Int): String = name.take(length).trimEnd('_')

    private fun limitedTo(name: String, maxLength: Int): String {
        if (name.length <= maxLength) {
            require(!SHORTENED.containsMatchIn(name)) {
                "The storage name $name reads as a shortened one (\"$MARK\" and $HASH_LENGTH hex digits): contexts and " +
                    "aggregates start with a letter; rename it."
            }
            return name
        }
        require(maxLength > CUT_LENGTH) { "Identifier budget $maxLength is too small." }
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        return kept(name, maxLength - CUT_LENGTH) + MARK + HexFormat.of().formatHex(digest).take(HASH_LENGTH)
    }
}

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

package me.ahoo.wow.postgres

import me.ahoo.wow.api.naming.NameRules
import java.security.MessageDigest

/**
 * Names of the database objects this module creates: per-context tables (`wow_log_partition__<context>`), per-aggregate
 * tables (`wow_log__<context>__<aggregate>`, `wow_snapshot__<context>__<aggregate>`) and the names derived from them.
 */
internal object PostgresIdentifiers {
    /** PostgreSQL's identifier limit, in bytes; the names here are ASCII. */
    const val MAX_LENGTH = 63
    private const val HASH_LENGTH = 8
    private const val TRUNCATED_BASE_LENGTH = MAX_LENGTH - HASH_LENGTH - 1
    private val HEX_HASH = Regex("[0-9a-f]{$HASH_LENGTH}")

    /** [name] as a part of a storage name: the one fold of every store, [NameRules.storagePart]. */
    fun part(name: String): String = NameRules.storagePart(name)

    /** `<prefix>__<context>`, [context] as [part] makes it, within [MAX_LENGTH] as [limited] makes it. */
    fun of(prefix: String, context: String): String = limited(prefix + "__" + part(context))

    /** `<prefix>__<context>__<aggregate>`, each part as [part] makes it, within [MAX_LENGTH] as [limited] makes it. */
    fun of(prefix: String, context: String, aggregate: String): String =
        limited(prefix + "__" + part(context) + "__" + part(aggregate))

    /**
     * The shortest prefix shared by every table of [context] under [prefix] (`of(prefix, context, aggregate)`),
     * whether untruncated or cut and hashed at [MAX_LENGTH]: used to scan `pg_class` before [matchesContext].
     */
    fun scanPrefix(prefix: String, context: String): String {
        val raw = "${prefix}__${part(context)}__"
        return if (raw.length < TRUNCATED_BASE_LENGTH) {
            raw
        } else {
            "${prefix}__${part(context)}".take(TRUNCATED_BASE_LENGTH).trimEnd('_')
        }
    }

    /**
     * Whether [name] has the shape of a per-aggregate table of [context] under [prefix] (`of(prefix, context, ...)`),
     * including a long name cut and hashed at [MAX_LENGTH].
     */
    fun matchesContext(prefix: String, context: String, name: String): Boolean {
        val raw = "${prefix}__${part(context)}__"
        if (name.startsWith(raw)) return true
        if (raw.length < TRUNCATED_BASE_LENGTH) return false
        val truncated = truncatedPrefix(prefix, context)
        return name.startsWith(truncated) && HEX_HASH.matches(name.removePrefix(truncated))
    }

    private fun truncatedPrefix(prefix: String, context: String): String =
        "${prefix}__${part(context)}".take(TRUNCATED_BASE_LENGTH).trimEnd('_') + "_"

    /**
     * [name] within [MAX_LENGTH]: a longer one is cut and gets `_` and the first 8 hex digits of the SHA-256 of the
     * whole name (the rule `manifest-tools` derives index names by), so two long names that share a prefix stay
     * distinct, where PostgreSQL would silently truncate both to the same identifier.
     */
    fun limited(name: String): String = limitedTo(name, MAX_LENGTH)

    /**
     * `<base>__<suffix>` within [MAX_LENGTH]: `__<suffix>` is kept whole and only [base] is cut and hashed when the
     * joined name would pass [MAX_LENGTH], so a derived index or constraint name keeps its suffix and never takes the
     * shape of a base table name.
     */
    fun limited(base: String, suffix: String): String {
        require(suffix.isNotEmpty() && "__" !in suffix) {
            "A derived identifier suffix must be non-empty and contain no '__': $suffix."
        }
        val tail = "__$suffix"
        return limitedTo(base, MAX_LENGTH - tail.length) + tail
    }

    private fun limitedTo(name: String, maxLength: Int): String {
        require(maxLength > HASH_LENGTH + 1) { "Identifier budget $maxLength is too small." }
        if (name.length <= maxLength) return name
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        val hash = digest.joinToString("") { "%02x".format(it) }.take(HASH_LENGTH)
        return name.take(maxLength - HASH_LENGTH - 1).trimEnd('_') + "_" + hash
    }
}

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

package me.ahoo.wow.mongo

import me.ahoo.wow.api.naming.NameRules
import java.security.MessageDigest

/**
 * The names of the collections a context's storage takes: the rule PostgreSQL's tables follow,
 * so one context's storage has the same names on either backend.
 */
internal object MongoNames {
    /** The longest name, PostgreSQL's identifier limit. */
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
     * The shortest prefix shared by every collection of [context] under [prefix] (`of(prefix, context, aggregate)`),
     * whether untruncated or cut and hashed at [MAX_LENGTH]: used to filter `listCollections` server-side before
     * [matchesContext].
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
     * Whether [name] has the shape of a per-aggregate collection of [context] under [prefix] (`of(prefix, context, ...)`),
     * including a long name cut and hashed at [MAX_LENGTH].
     */
    fun matchesContext(prefix: String, context: String, name: String): Boolean {
        val raw = "${prefix}__${part(context)}__"
        if (name.startsWith(raw)) return true
        if (raw.length < TRUNCATED_BASE_LENGTH) return false
        val truncated = "${prefix}__${part(context)}".take(TRUNCATED_BASE_LENGTH).trimEnd('_') + "_"
        return name.startsWith(truncated) && HEX_HASH.matches(name.removePrefix(truncated))
    }

    /**
     * [name] within [MAX_LENGTH]: a longer one is cut and gets `_` and the first 8 hex digits of the SHA-256 of the
     * whole name, so two long names that share a prefix stay distinct.
     */
    fun limited(name: String): String {
        if (name.length <= MAX_LENGTH) return name
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        val hash = digest.joinToString("") { "%02x".format(it) }.take(HASH_LENGTH)
        return name.take(MAX_LENGTH - HASH_LENGTH - 1).trimEnd('_') + "_" + hash
    }
}

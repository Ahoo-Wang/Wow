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

package me.ahoo.wow.query.store

import me.ahoo.wow.api.annotation.WowSpi
import java.security.MessageDigest

/**
 * The names of the indexes a store manages for a [me.ahoo.wow.query.index.QueryIndexPlan]: a readable stem, then
 * [MARK] and the fingerprint of the index's definition ([FINGERPRINT_CHARS] lowercase hex digits). A changed
 * definition is another index under another name, built beside the one it replaces; a valid index under a planned
 * name is, by its name, the planned definition. The suffix is what makes an index managed: a store drops no index of a
 * table or collection that does not end with it ([isManaged]), so an operator's own index, and a store's own structure,
 * are never dropped.
 */
@WowSpi
object QueryIndexNames {
    /** What separates the stem from the fingerprint. */
    const val MARK: String = "__wq_"

    /** The hex digits of the fingerprint: the first 64 bits of a SHA-256. */
    const val FINGERPRINT_CHARS: Int = 16

    /** The longest stem: with [MARK] and the fingerprint, 63 characters, PostgreSQL's longest identifier. */
    const val MAX_STEM: Int = 42

    private val MANAGED = Regex(Regex.escape(MARK) + "[0-9a-f]{$FINGERPRINT_CHARS}$")

    /**
     * The name of the index whose readable [stem] (cut to [MAX_STEM], trailing `_` dropped) and whose [definition],
     * the store's canonical text of everything that decides what the index answers, name it, with the [declared]
     * name of the plan's index, so two declarations of one definition stay two indexes.
     */
    fun managed(stem: String, definition: String, declared: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$definition\n$declared".toByteArray(Charsets.UTF_8))
        val fingerprint = digest.joinToString("") { "%02x".format(it) }.take(FINGERPRINT_CHARS)
        return stem.take(MAX_STEM).trimEnd('_') + MARK + fingerprint
    }

    /** Whether [name] is the name of a managed index ([managed]). */
    fun isManaged(name: String): Boolean = MANAGED.containsMatchIn(name)
}

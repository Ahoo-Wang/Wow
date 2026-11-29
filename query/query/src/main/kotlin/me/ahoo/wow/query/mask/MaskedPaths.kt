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

package me.ahoo.wow.query.mask

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.schema.QueryModelSchema

/**
 * The masked fields of a response by their logical paths (`{key}` for a map key): [masked], every masked field, and
 * [display], those of them a read that reveals `DISPLAY` values returns raw. The audit names a read's fields from them
 * ([me.ahoo.wow.query.observe.QueryAudit.maskedFields]).
 */
@InternalWowApi
class MaskedPaths(val masked: List<String>, val display: List<String>) {
    /** These paths, each within a payload, as the paths of that payload where it sits at [root]. */
    fun under(root: String): MaskedPaths = MaskedPaths(masked.map { at(root, it) }, display.map { at(root, it) })

    /** These paths and [other]'s, each once. */
    operator fun plus(other: MaskedPaths): MaskedPaths =
        MaskedPaths((masked + other.masked).distinct(), (display + other.display).distinct())

    @InternalWowApi
    companion object {
        @JvmField
        val NONE: MaskedPaths = MaskedPaths(emptyList(), emptyList())

        /** The masked fields of [schema]. */
        internal fun of(schema: QueryModelSchema): MaskedPaths = MaskedPaths(schema.maskedFields, schema.displayFields)

        private fun at(root: String, path: String): String = if (path.isEmpty()) root else "$root.$path"
    }
}

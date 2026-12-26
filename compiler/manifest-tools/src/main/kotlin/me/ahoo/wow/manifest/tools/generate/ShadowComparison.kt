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

package me.ahoo.wow.manifest.tools.generate

/**
 * Compares the schemas the active generator (victools) wrote with the ones [ModelSchemaGenerator] writes of the same
 * classes, and fails the generation where they differ (#8862). While both run, the active one's are the Manifest's.
 *
 * Two schemas are the same when they hold the same keywords with the same values, in whatever order the keywords
 * stand: a Manifest is read by keyword, and its `$defs` are sorted when it is written. The order of a list counts.
 */
internal object ShadowComparison {
    /** How many definitions a failure names, each by its first difference. */
    private const val NAMED = 20

    /**
     * The differences the two generators are known to have and to keep, each `<definition><path>` as a failure names
     * it, with the reason beside it. There is none: every schema of the two is the same.
     */
    private val KNOWN: Set<String> = emptySet()

    /** Fails unless [model] holds the definitions of [victools], each the same schema; [known] ones may differ. */
    fun require(victools: Map<String, Any?>, model: Map<String, Any?>, known: Set<String> = KNOWN) {
        val found = differences(victools, model).filterNot { it.place in known }
        check(found.isEmpty()) {
            val rest = if (found.size > NAMED) "\n  and ${found.size - NAMED} more" else ""
            "The schemas written from the walked model differ from the active generator's in ${found.size} of " +
                "${(victools.keys + model.keys).size} definitions, a defect of Wow's to report " +
                "(https://github.com/Ahoo-Wang/Wow/issues/8862):" +
                found.take(NAMED).joinToString("") { "\n  $it" } + rest
        }
    }

    /** The first difference of each definition that is not the same in both, or is in one alone. */
    fun differences(victools: Map<String, Any?>, model: Map<String, Any?>): List<Difference> =
        (victools.keys + model.keys).sorted().mapNotNull { key ->
            when {
                key !in model -> Difference(key, "victools defines it, the model does not", victools[key], null)
                key !in victools -> Difference(key, "the model defines it, victools does not", null, model[key])
                else -> differenceOf(key, victools[key], model[key])
            }
        }

    /** The first place under [place] where the values differ, in the order of the keywords; null for the same value. */
    private fun differenceOf(
        place: String,
        victools: Any?,
        model: Any?,
        inPropertiesMap: Boolean = false,
    ): Difference? = when {
        victools is Map<*, *> && model is Map<*, *> ->
            (victools.keys + model.keys).map { it.toString() }.sorted().firstNotNullOfOrNull { keyword ->
                val path = "$place/$keyword"
                when {
                    keyword !in model -> Difference(path, "only victools writes it", victools[keyword], null)
                    keyword !in victools -> Difference(path, "only the model writes it", null, model[keyword])
                    else -> differenceOf(
                        path,
                        victools[keyword],
                        model[keyword],
                        inPropertiesMap = !inPropertiesMap && keyword == PROPERTIES,
                    )
                }
            } ?: if (inPropertiesMap) propertyOrderDiff(place, victools, model) else null
        victools is List<*> && model is List<*> && victools.size == model.size ->
            victools.indices.firstNotNullOfOrNull { differenceOf("$place/$it", victools[it], model[it]) }
        victools == model -> null
        else -> Difference(place, "they differ", victools, model)
    }

    /** Reports a `properties` insertion-order mismatch so Manifest JSON property ordering stays identical on cutover. */
    private fun propertyOrderDiff(place: String, victools: Map<*, *>, model: Map<*, *>): Difference? {
        val vKeys = victools.keys.map { it.toString() }
        val mKeys = model.keys.map { it.toString() }
        return if (vKeys == mKeys) null else Difference("$place#order", "property order differs", vKeys, mKeys)
    }

    private const val PROPERTIES = "properties"

    /** One difference: its [place], `<definition>/<path>`, [what] it is, and the two values there. */
    data class Difference(val place: String, val what: String, val victools: Any?, val model: Any?) {
        override fun toString(): String = "$place: $what; victools: $victools; model: $model"
    }
}

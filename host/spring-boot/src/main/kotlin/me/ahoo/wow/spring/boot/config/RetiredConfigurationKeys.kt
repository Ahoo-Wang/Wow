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

package me.ahoo.wow.spring.boot.config

import me.ahoo.wow.api.annotation.InternalWowApi
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.core.env.EnumerablePropertySource

/**
 * A `wow.*` configuration key removed in a 10.x minor release (tuning or experimental, #10497): [ConfigurationKeys]
 * logs a startup warning for it instead of refusing startup, so a configuration that started the previous minor still
 * starts while unknown typo keys continue to fail fast.
 *
 * @property key canonical key name (`wow.foo.bar`) or map pattern (`wow.stores.<name>.foo`,
 *   `wow.subscriptions.[<context>.<name>].foo`).
 * @property removedIn minor version that removed [key] (for example `10.1.0`).
 * @property replacement optional replacement key or short migration hint included in the startup warning.
 */
@InternalWowApi
data class RetiredConfigurationKey(
    val key: String,
    val removedIn: String,
    val replacement: String? = null,
) {
    init {
        require(key.startsWith("wow.") && key.length > 4) {
            "Retired configuration key must start with 'wow.': $key"
        }
        require(removedIn.isNotBlank()) {
            "Retired configuration key '$key' must name the version that removed it"
        }
    }
}

/**
 * Registry of retired 10.x `wow.*` configuration keys that [ConfigurationKeys] accepts with a startup warning instead
 * of refusing (#10497). Supports exact keys and single-placeholder map patterns (`<name>`, `[<context>.<name>]`,
 * `[<code>]`), matching both relaxed property spellings and environment variables through Spring's own property source
 * resolution.
 */
@InternalWowApi
class RetiredConfigurationKeys(
    val entries: List<RetiredConfigurationKey> = emptyList(),
) {
    /** A configured property or variable in an environment that matched a [RetiredConfigurationKey]. */
    @InternalWowApi
    data class Match(
        val configuredKey: String,
        val entry: RetiredConfigurationKey,
    ) {
        /** Formats this match for the startup warning without ever printing the configured value. */
        fun describe(): String {
            val detail = entry.replacement?.let { "retired in ${entry.removedIn}; $it" }
                ?: "retired in ${entry.removedIn}"
            return "$configuredKey ($detail)"
        }
    }

    private sealed class Compiled(val entry: RetiredConfigurationKey) {
        abstract val group: ConfigurationPropertyName
        abstract fun matches(source: EnumerablePropertySource<*>, key: String): Boolean

        class Exact(
            entry: RetiredConfigurationKey,
            private val target: ConfigurationPropertyName,
        ) : Compiled(entry) {
            override val group: ConfigurationPropertyName = target.chop(2)

            override fun matches(source: EnumerablePropertySource<*>, key: String): Boolean {
                val single = BoundKeys.single(source, key)
                if (single.getConfigurationProperty(target) != null) {
                    return true
                }
                val name = BoundKeys.nameOf(source, key) ?: return false
                return isIndexedChildOf(name, target)
            }
        }

        class MapLeaf(
            entry: RetiredConfigurationKey,
            private val prefix: ConfigurationPropertyName,
            private val suffix: List<String>,
        ) : Compiled(entry) {
            override val group: ConfigurationPropertyName = prefix.chop(2)

            override fun matches(source: EnumerablePropertySource<*>, key: String): Boolean {
                val name = BoundKeys.nameOf(source, key) ?: return false
                if (!prefix.isAncestorOf(name) || name.numberOfElements <= prefix.numberOfElements + 1) {
                    return false
                }
                val candidate = suffix.fold(name.chop(prefix.numberOfElements + 1)) { acc, element ->
                    acc.append(element)
                }
                val single = BoundKeys.single(source, key)
                return single.getConfigurationProperty(candidate) != null || isIndexedChildOf(name, candidate)
            }
        }
    }

    private val compiled: List<Compiled>

    init {
        val seen = HashSet<String>(entries.size)
        compiled = entries.map { entry ->
            require(seen.add(entry.key)) { "Duplicate retired configuration key: ${entry.key}" }
            compile(entry)
        }
    }

    /** The `wow.<group>` prefixes of all registered retired keys, so environment variables under them are recognised. */
    internal val groups: Set<ConfigurationPropertyName> = compiled.mapTo(LinkedHashSet()) { it.group }

    /** Returns the [Match] if [key] of [source] names a retired key, or `null` otherwise. */
    internal fun match(source: EnumerablePropertySource<*>, key: String): Match? {
        if (compiled.isEmpty()) {
            return null
        }
        val hit = compiled.firstOrNull { it.matches(source, key) } ?: return null
        return Match(key, hit.entry)
    }

    /** Splits [unread] keys of [source] into retired matches and truly unknown keys. */
    internal fun partition(
        source: EnumerablePropertySource<*>,
        unread: List<String>,
    ): Pair<List<Match>, List<String>> {
        if (compiled.isEmpty() || unread.isEmpty()) {
            return emptyList<Match>() to unread
        }
        val matched = mutableListOf<Match>()
        val unknown = mutableListOf<String>()
        for (key in unread) {
            val hit = match(source, key)
            if (hit != null) matched += hit else unknown += key
        }
        return matched to unknown
    }

    /** Formats a single startup warning for [matches], deduplicated by configured key, or `null` when empty. */
    internal fun formatWarning(matches: List<Match>): String? {
        val distinct = matches.distinctBy { it.configuredKey }
        if (distinct.isEmpty()) return null
        return "Ignoring retired Wow configuration keys: ${distinct.joinToString("; ") { it.describe() }}. " +
            "Remove them from your configuration when convenient."
    }

    @InternalWowApi
    companion object {
        private val PLACEHOLDER = Regex("""^\[?<[^>\s]+>(?:\.<[^>\s]+>)*]?$""")

        /** Retired 10.x tuning/experimental keys shipped with this version (empty in 10.0.0). */
        val DEFAULT: RetiredConfigurationKeys = RetiredConfigurationKeys()

        private fun compile(entry: RetiredConfigurationKey): Compiled {
            val segments = splitSegments(entry.key)
            val placeholderIndices = segments.indices.filter { PLACEHOLDER.matches(segments[it]) }
            if (placeholderIndices.isEmpty()) {
                val target = ConfigurationPropertyName.adapt(entry.key, '.')
                require(target.numberOfElements >= 2) {
                    "Retired configuration key must have at least two elements: ${entry.key}"
                }
                return Compiled.Exact(entry, target)
            }
            require(placeholderIndices.size == 1) {
                "Retired configuration key may contain at most one map placeholder: ${entry.key}"
            }
            val index = placeholderIndices.single()
            require(index >= 2 && index < segments.lastIndex) {
                "Retired map key placeholder must sit between a wow.<map> prefix and a leaf: ${entry.key}"
            }
            val prefix = ConfigurationPropertyName.adapt(segments.subList(0, index).joinToString("."), '.')
            val suffix = segments.subList(index + 1, segments.size)
            return Compiled.MapLeaf(entry, prefix, suffix)
        }

        /** Splits a canonical key on `.` outside `[...]` brackets (so `[<context>.<name>]` stays one segment). */
        private fun splitSegments(key: String): List<String> {
            val parts = mutableListOf<String>()
            var inBracket = false
            var start = 0
            key.forEachIndexed { index, ch ->
                when (ch) {
                    '[' -> inBracket = true
                    ']' -> inBracket = false
                    '.' -> if (!inBracket) {
                        parts += key.substring(start, index)
                        start = index + 1
                    }
                }
            }
            parts += key.substring(start)
            return parts
        }

        /** Whether [name] is a direct numeric list element (`target[0]`) under [target]. */
        private fun isIndexedChildOf(name: ConfigurationPropertyName, target: ConfigurationPropertyName): Boolean =
            name.numberOfElements == target.numberOfElements + 1 &&
                name.isLastElementIndexed &&
                name.chop(target.numberOfElements) == target
    }
}

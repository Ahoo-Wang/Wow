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
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form
import org.springframework.boot.context.properties.source.ConfigurationPropertyState
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.SystemEnvironmentPropertySource

/**
 * A `wow.*` configuration key removed in a 10.x minor release (tuning or experimental, #10497): [ConfigurationKeys]
 * logs a startup warning for it instead of refusing startup, so a configuration that started the previous minor still
 * starts while unknown typo keys continue to fail fast.
 *
 * @property key canonical key name (`wow.foo.bar`), trailing map key (`wow.foo.headers.<name>`), or map-entry leaf
 *   pattern (`wow.stores.<name>.foo`, `wow.subscriptions.[<context>.<name>].foo`).
 * @property removedIn minor version that removed [key] (for example `10.1.0`).
 * @property replacement optional replacement key or short migration hint included in the startup warning.
 * @property shape binding shape of the retired key ([Shape.VALUE], [Shape.LIST], or [Shape.MAP]); controls whether
 *   numeric list indices (`key[0]`, `WOW_..._0`) or map descendants (`key.entry`) are accepted as retired.
 */
@InternalWowApi
data class RetiredConfigurationKey(
    val key: String,
    val removedIn: String,
    val replacement: String? = null,
    val shape: Shape = Shape.VALUE,
) {
    /** Binding shape of a retired key, controlling which sub-keys count as belonging to it rather than as typos. */
    @InternalWowApi
    enum class Shape {
        /** Scalar value: only the key itself matches; sub-keys and indices stay refused. */
        VALUE,

        /** List or set: the key itself and numeric index elements (`key[0]`, `WOW_..._0`) match. */
        LIST,

        /** Map: the key itself and any descendant entry (`key.entry`, `WOW_..._ENTRY`) match. */
        MAP,
    }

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
 * of refusing (#10497). Supports exact keys (scalar, list, or map) and single-placeholder map patterns (`<name>`,
 * `[<context>.<name>]`, `[<code>]`), matching relaxed property spellings and environment variables — including legacy
 * underscore variables for dashed map entries defined in the environment — through Spring's own property source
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
        abstract fun matches(
            source: EnumerablePropertySource<*>,
            key: String,
            definedEntries: Map<ConfigurationPropertyName, Set<ConfigurationPropertyName>>,
        ): Boolean

        class Exact(
            entry: RetiredConfigurationKey,
            private val target: ConfigurationPropertyName,
            private val shape: RetiredConfigurationKey.Shape,
        ) : Compiled(entry) {
            override val group: ConfigurationPropertyName = target.chop(2)

            override fun matches(
                source: EnumerablePropertySource<*>,
                key: String,
                definedEntries: Map<ConfigurationPropertyName, Set<ConfigurationPropertyName>>,
            ): Boolean {
                val single = BoundKeys.single(source, key)
                val name = BoundKeys.nameOf(source, key)
                return matchesTarget(single, target, name, shape)
            }
        }

        class MapLeaf(
            entry: RetiredConfigurationKey,
            val prefix: ConfigurationPropertyName,
            private val suffix: List<String>,
        ) : Compiled(entry) {
            override val group: ConfigurationPropertyName = prefix.chop(2)

            override fun matches(
                source: EnumerablePropertySource<*>,
                key: String,
                definedEntries: Map<ConfigurationPropertyName, Set<ConfigurationPropertyName>>,
            ): Boolean {
                val name = BoundKeys.nameOf(source, key) ?: return false
                val single = BoundKeys.single(source, key)
                if (prefix.isAncestorOf(name) && name.numberOfElements > prefix.numberOfElements + 1) {
                    val direct = appendSuffix(name.chop(prefix.numberOfElements + 1), suffix)
                    if (matchesTarget(single, direct, name, entry.shape)) {
                        return true
                    }
                }
                if (source !is SystemEnvironmentPropertySource) {
                    return false
                }
                // For map entries defined in non-environment property sources (e.g. wow.stores.main-store or
                // wow.retired-map.my-entry, even if all keys under that entry are retired), try the documented legacy
                // variable form (WOW_<PREFIX>_<ENTRY>_<LEAF>) against only those defined entries.
                return definedEntries[prefix].orEmpty().any { definedEntry ->
                    matchesTarget(single, appendSuffix(definedEntry, suffix), name, entry.shape)
                }
            }
        }
    }

    private val compiled: List<Compiled>
    private val mapPrefixes: Set<ConfigurationPropertyName>

    init {
        val seen = HashSet<String>(entries.size)
        compiled = entries.map { entry ->
            require(seen.add(entry.key)) { "Duplicate retired configuration key: ${entry.key}" }
            compile(entry)
        }
        mapPrefixes = compiled.filterIsInstance<Compiled.MapLeaf>().mapTo(LinkedHashSet()) { it.prefix }
    }

    /** The `wow.<group>` prefixes of all registered retired keys, so environment variables under them are recognised. */
    internal val groups: Set<ConfigurationPropertyName> = compiled.mapTo(LinkedHashSet()) { it.group }

    /**
     * Collects the map entries written in non-environment property [sources] under every retired map prefix, chopped
     * to `prefix + 1` element so dashed entries are recognised even when all keys under them are retired.
     */
    internal fun definedEntries(
        sources: List<EnumerablePropertySource<*>>,
    ): Map<ConfigurationPropertyName, Set<ConfigurationPropertyName>> {
        if (mapPrefixes.isEmpty()) {
            return emptyMap()
        }
        val entries = LinkedHashMap<ConfigurationPropertyName, MutableSet<ConfigurationPropertyName>>()
        for (source in sources) {
            if (source is SystemEnvironmentPropertySource) continue
            for (property in source.propertyNames) {
                val name = BoundKeys.nameOf(source, property) ?: continue
                for (prefix in mapPrefixes) {
                    if (prefix.isAncestorOf(name) && name.numberOfElements > prefix.numberOfElements) {
                        entries.getOrPut(prefix) { LinkedHashSet() } += name.chop(prefix.numberOfElements + 1)
                    }
                }
            }
        }
        return entries
    }

    /** Returns the [Match] if [key] of [source] names a retired key, or `null` otherwise. */
    internal fun match(
        source: EnumerablePropertySource<*>,
        key: String,
        definedEntries: Map<ConfigurationPropertyName, Set<ConfigurationPropertyName>>,
    ): Match? {
        if (compiled.isEmpty()) {
            return null
        }
        val hit = compiled.firstOrNull { it.matches(source, key, definedEntries) } ?: return null
        return Match(key, hit.entry)
    }

    /** Splits [unread] keys of [source] into retired matches and truly unknown keys. */
    internal fun partition(
        source: EnumerablePropertySource<*>,
        unread: List<String>,
        definedEntries: Map<ConfigurationPropertyName, Set<ConfigurationPropertyName>>,
    ): Pair<List<Match>, List<String>> {
        if (compiled.isEmpty() || unread.isEmpty()) {
            return emptyList<Match>() to unread
        }
        val matched = mutableListOf<Match>()
        val unknown = mutableListOf<String>()
        for (key in unread) {
            val hit = match(source, key, definedEntries)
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
        private val CAMEL_BOUNDARY = Regex("""([a-z0-9])([A-Z])""")

        /** Retired 10.x tuning/experimental keys shipped with this version (empty in 10.0.0). */
        val DEFAULT: RetiredConfigurationKeys = RetiredConfigurationKeys()

        private fun normalizeSegment(segment: String): String =
            segment.replace(CAMEL_BOUNDARY, "$1-$2").lowercase()

        private fun compile(entry: RetiredConfigurationKey): Compiled {
            val segments = splitSegments(entry.key)
            val placeholderIndices = segments.indices.filter { PLACEHOLDER.matches(segments[it]) }
            if (placeholderIndices.isEmpty()) {
                val target = ConfigurationPropertyName.adapt(
                    segments.joinToString(".", transform = ::normalizeSegment),
                    '.',
                )
                require(target.numberOfElements >= 2) {
                    "Retired configuration key must have at least two elements: ${entry.key}"
                }
                return Compiled.Exact(entry, target, entry.shape)
            }
            require(placeholderIndices.size == 1) {
                "Retired configuration key may contain at most one map placeholder: ${entry.key}"
            }
            val index = placeholderIndices.single()
            require(index >= 2) {
                "Retired map key placeholder must sit after a wow.<map> prefix: ${entry.key}"
            }
            val prefix = ConfigurationPropertyName.adapt(
                segments.subList(0, index).joinToString(".", transform = ::normalizeSegment),
                '.',
            )
            // A trailing placeholder (e.g. `wow.foo.headers.<name>`) retires the whole map.
            if (index == segments.lastIndex) {
                return Compiled.Exact(entry, prefix, RetiredConfigurationKey.Shape.MAP)
            }
            val suffixRaw = segments.subList(index + 1, segments.size)
                .joinToString(".", transform = ::normalizeSegment)
            val suffixName = ConfigurationPropertyName.adapt(suffixRaw, '.')
            val suffix = (0 until suffixName.numberOfElements).map { i -> suffixName.getElement(i, Form.DASHED) }
            require(suffix.isNotEmpty()) {
                "Retired map key has empty suffix after placeholder: ${entry.key}"
            }
            return Compiled.MapLeaf(entry, prefix, suffix)
        }

        private fun matchesTarget(
            single: IterableConfigurationPropertySource,
            target: ConfigurationPropertyName,
            name: ConfigurationPropertyName?,
            shape: RetiredConfigurationKey.Shape,
        ): Boolean {
            if (single.getConfigurationProperty(target) != null) {
                return true
            }
            return when (shape) {
                RetiredConfigurationKey.Shape.VALUE -> false
                RetiredConfigurationKey.Shape.LIST -> matchesNumericIndex(single, target, name)
                RetiredConfigurationKey.Shape.MAP ->
                    single.containsDescendantOf(target) == ConfigurationPropertyState.PRESENT
            }
        }

        /** Matches `target[n]` via Spring's own lookup so both `WOW_X_Y_0` and legacy `WOW_X_Y_Z_0` variable forms hit. */
        private fun matchesNumericIndex(
            single: IterableConfigurationPropertySource,
            target: ConfigurationPropertyName,
            name: ConfigurationPropertyName?,
        ): Boolean {
            if (name == null) return false
            val last = name.numberOfElements - 1
            if (!name.isNumericIndex(last)) return false
            val index = name.getElement(last, Form.ORIGINAL)
            val indexed = ConfigurationPropertyName.of("$target[$index]")
            return single.getConfigurationProperty(indexed) != null
        }

        private fun appendSuffix(
            base: ConfigurationPropertyName,
            suffix: List<String>,
        ): ConfigurationPropertyName = suffix.fold(base) { acc, element -> acc.append(element) }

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
    }
}

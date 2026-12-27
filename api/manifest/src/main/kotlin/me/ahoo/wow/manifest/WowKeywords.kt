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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/** Sensitivity classification declared by `x-wow-sensitive`. */
@InternalWowApi
data class WowSensitive(val level: String)

/** Masking strategy declared by `x-wow-mask`. */
@InternalWowApi
sealed interface WowMask {
    /** Keeps [keepPrefix] leading and [keepSuffix] trailing characters visible. */
    @InternalWowApi
    data class Keep(val keepPrefix: Int, val keepSuffix: Int) : WowMask

    /** Replaces the entire value (`{"redact": true}`). */
    @InternalWowApi
    data object Redact : WowMask

    /** Delegates masking to the named strategy (`{"strategy": "..."}`). */
    @InternalWowApi
    data class Strategy(val name: String) : WowMask
}

/** Temporal wire encoding declared by `x-wow-temporal`. */
@InternalWowApi
sealed interface WowTemporal {
    /** Numeric epoch timestamp in [unit]. */
    @InternalWowApi
    data class Epoch(val unit: String) : WowTemporal

    /** Formatted date/time string matching [pattern]. */
    @InternalWowApi
    data class Formatted(val pattern: String) : WowTemporal
}

/** Fixed-scale decimal metadata declared by `x-wow-decimal`. */
@InternalWowApi
data class WowDecimal(val scale: Int)

/** Monetary amount metadata declared by `x-wow-money`. */
@InternalWowApi
data class WowMoney(val currency: String?, val currencyField: String?, val scale: Int?)

/** Duration unit metadata declared by `x-wow-duration`. */
@InternalWowApi
data class WowDuration(val unit: String)

/** Aggregate reference metadata declared by `x-wow-reference`. */
@InternalWowApi
data class WowReference(val aggregate: String, val context: String?, val tenantField: String?)

/** State query index declared by an entry of `x-wow-index`. */
@InternalWowApi
data class WowIndex(val name: String, val keys: List<String>, val descending: Set<String> = emptySet())

/** Where a polymorphic union carries its type id (`x-wow-type-id`). */
@InternalWowApi
sealed interface WowTypeId {
    /** The default subtype's type id when the union declares a `defaultImpl`, or `null`. */
    val defaultId: String?

    /** Type id carried in a property named [name] (`{"property": "<name>"}`). */
    @InternalWowApi
    data class Property(val name: String, override val defaultId: String? = null) : WowTypeId

    /** Type id wrapped around the value (`{"wrapper": "object" | "array"}`). */
    @InternalWowApi
    data class Wrapper(val kind: String, override val defaultId: String? = null) : WowTypeId
}

/**
 * Typed view of every `x-wow-*` keyword on a [Schema] (except `x-wow-enum-descriptions`, which is an annotation on
 * [SchemaWords]). Malformed raw values resolve to `null` / empty here so raw validators keep exact error messages.
 */
@InternalWowApi
class WowKeywords internal constructor(private val tree: Map<String, Any?>) {
    /** The JVM binary class name (`x-wow-class`). */
    val className: String? get() = (tree[SchemaDialect.CLASS] as? String)?.takeIf(String::isNotEmpty)

    /** Property names a class gives up via `@JsonIgnoreProperties` (`x-wow-given-up`). */
    val givenUp: Set<String>
        get() = (tree[SchemaDialect.GIVEN_UP] as? List<*>)?.mapNotNullTo(LinkedHashSet()) { it as? String }.orEmpty()

    /** Former property names read via `@JsonAlias` (`x-wow-json-alias`). */
    val jsonAliases: Map<String, List<String>>
        get() = (tree[SchemaDialect.JSON_ALIAS] as? Map<*, *>)?.entries?.associate { (key, value) ->
            key.toString() to (value as? List<*>).orEmpty().filterIsInstance<String>()
        }.orEmpty()

    /** Non-plain Jackson reader shape (`x-wow-json-reader`: `own`, `partial` or `unwrapped`). */
    val jsonReader: String? get() = (tree[SchemaDialect.JSON_READER] as? String)?.takeIf(String::isNotEmpty)

    /** Field sensitivity classification (`x-wow-sensitive`). */
    val sensitive: WowSensitive?
        get() = (tree[SchemaDialect.SENSITIVE] as? Map<*, *>)?.get("level")
            ?.let { it as? String }?.takeIf(String::isNotEmpty)?.let(::WowSensitive)

    /** Masking rule (`x-wow-mask`). */
    val mask: WowMask? get() = parseMask(tree[SchemaDialect.MASK] as? Map<*, *>)

    /** Temporal representation metadata (`x-wow-temporal`). */
    val temporal: WowTemporal? get() = parseTemporal(tree[SchemaDialect.TEMPORAL] as? Map<*, *>)

    /** Exact decimal scale metadata (`x-wow-decimal`). */
    val decimal: WowDecimal?
        get() = (tree[SchemaDialect.DECIMAL] as? Map<*, *>)?.get("scale")
            ?.let { (it as? Number)?.toInt() }?.let(::WowDecimal)

    /** Monetary amount metadata (`x-wow-money`). */
    val money: WowMoney?
        get() = (tree[SchemaDialect.MONEY] as? Map<*, *>)?.let { raw ->
            val currency = raw["currency"] as? String
            val currencyField = raw["currencyField"] as? String
            if (currency == null && currencyField == null) return@let null
            WowMoney(currency, currencyField, (raw["scale"] as? Number)?.toInt())
        }

    /** Duration unit metadata (`x-wow-duration`). */
    val duration: WowDuration?
        get() = (tree[SchemaDialect.DURATION] as? Map<*, *>)?.get("unit")
            ?.let { it as? String }?.takeIf(String::isNotEmpty)?.let(::WowDuration)

    /** Aggregate reference metadata (`x-wow-reference`). */
    val reference: WowReference?
        get() = (tree[SchemaDialect.REFERENCE] as? Map<*, *>)?.let { raw ->
            val aggregate = (raw["aggregate"] as? String)?.takeIf(String::isNotEmpty) ?: return@let null
            WowReference(
                aggregate = aggregate,
                context = (raw["context"] as? String)?.takeIf(String::isNotEmpty),
                tenantField = (raw["tenantField"] as? String)?.takeIf(String::isNotEmpty),
            )
        }

    /** Query field aliases (`x-wow-alias`). */
    val aliases: List<String>
        get() = (tree[SchemaDialect.ALIAS] as? List<*>)?.filterIsInstance<String>().orEmpty()

    /** Whether the field is full-text searchable (`x-wow-text`). */
    val text: Boolean get() = tree[SchemaDialect.TEXT] is Map<*, *>

    /** Declared state query indexes (`x-wow-index`). */
    val indexes: List<WowIndex>
        get() = (tree[SchemaDialect.INDEX] as? List<*>)?.mapNotNull(::parseIndex).orEmpty()

    /** Polymorphic union type-id location (`x-wow-type-id`). */
    val typeId: WowTypeId? get() = parseTypeId(tree[SchemaDialect.TYPE_ID] as? Map<*, *>)

    private fun parseMask(raw: Map<*, *>?): WowMask? {
        if (raw == null || raw.isEmpty()) return null
        val hasRedact = "redact" in raw
        val hasStrategy = "strategy" in raw
        val hasKeep = "keepPrefix" in raw || "keepSuffix" in raw
        if (listOf(hasRedact, hasStrategy, hasKeep).count { it } != 1) return null
        return when {
            hasRedact -> if (raw["redact"] == true) WowMask.Redact else null
            hasStrategy -> (raw["strategy"] as? String)?.takeIf(String::isNotEmpty)?.let(WowMask::Strategy)
            else -> parseKeepMask(raw)
        }
    }

    private fun parseKeepMask(raw: Map<*, *>): WowMask.Keep? {
        val prefix = nonNegativeCount(raw, "keepPrefix") ?: return null
        val suffix = nonNegativeCount(raw, "keepSuffix") ?: return null
        return WowMask.Keep(prefix, suffix)
    }

    private fun nonNegativeCount(raw: Map<*, *>, key: String): Int? =
        if (key !in raw) 0 else (raw[key] as? Number)?.toInt()?.takeIf { it >= 0 }

    private fun parseTemporal(raw: Map<*, *>?): WowTemporal? {
        if (raw == null) return null
        val rawUnit = raw["unit"]
        val rawPattern = raw["pattern"]
        val hasUnit = rawUnit != null
        val hasPattern = rawPattern != null
        if (hasUnit == hasPattern) return null
        return if (hasUnit) {
            (rawUnit as? String)?.takeIf(String::isNotEmpty)?.let(WowTemporal::Epoch)
        } else {
            (rawPattern as? String)?.takeIf(String::isNotEmpty)?.let(WowTemporal::Formatted)
        }
    }

    private fun parseIndex(entry: Any?): WowIndex? {
        val raw = entry as? Map<*, *> ?: return null
        val name = (raw["name"] as? String)?.takeIf(String::isNotEmpty) ?: return null
        val keys = (raw["keys"] as? List<*>)?.takeIf { it.isNotEmpty() && it.all { k -> k is String } }
            ?.map { it as String } ?: return null
        val descending = when (val desc = raw["descending"]) {
            null -> emptySet()
            is List<*> -> {
                if (!desc.all { it is String }) return null
                val set = desc.mapTo(LinkedHashSet()) { it as String }
                if (set.size != desc.size) return null
                set
            }
            else -> return null
        }
        return WowIndex(name, keys, descending)
    }

    private fun parseTypeId(raw: Map<*, *>?): WowTypeId? {
        if (raw == null) return null
        val property = (raw["property"] as? String)?.takeIf(String::isNotEmpty)
        val wrapper = (raw["wrapper"] as? String)?.takeIf { it == "object" || it == "array" }
        if ((property != null) == (wrapper != null)) return null
        val defaultId = (raw["default"] as? String)?.takeIf(String::isNotEmpty)
        if ("default" in raw && defaultId == null) return null
        return if (property != null) {
            WowTypeId.Property(
                property,
                defaultId
            )
        } else {
            WowTypeId.Wrapper(wrapper!!, defaultId)
        }
    }
}

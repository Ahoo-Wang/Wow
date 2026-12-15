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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.annotation.KeepMaskStrategy
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/**
 * How query results mask a sensitive value, as the Manifest's `x-wow-mask` states it (`@Sensitive.mask`): the
 * built-in mask that keeps [Keep.prefix] leading and [Keep.suffix] trailing code points, [Redact] which replaces
 * the value with `null`, or a custom [Strategy] named by its binary class name.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface QueryMask {
    class Keep @InternalWowApi constructor(val prefix: Int = 0, val suffix: Int = 0) : QueryMask {
        init {
            require(prefix >= 0 && suffix >= 0) { "Mask keepPrefix and keepSuffix must not be negative." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Keep && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Keep(prefix=$prefix, suffix=$suffix)"

        private fun valueFields(): List<Any?> = listOf(prefix, suffix)

        companion object {
            /** A [Keep] of the given values. */
            @JvmStatic
            @JvmOverloads
            fun of(prefix: Int = 0, suffix: Int = 0): Keep = Keep(prefix, suffix)
        }
    }

    /** A custom strategy, by the binary name of its class; a [MaskStrategyResolver] supplies its instance. */
    class Strategy @InternalWowApi constructor(val name: String) : QueryMask {
        init {
            require(name.isNotBlank()) { "Mask strategy name must not be blank." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Strategy && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Strategy(name=$name)"

        private fun valueFields(): List<Any?> = listOf(name)

        companion object {
            /** A [Strategy] of the given values. */
            @JvmStatic
            fun of(name: String): Strategy = Strategy(name)
        }
    }

    /** Redacts the value to JSON `null` in query responses instead of keeping a masked string. */
    data object Redact : QueryMask

    companion object {
        /** The default mask: every code point masked. */
        @JvmField
        val FULL: QueryMask = Keep()

        /** Redacts the value to JSON `null` in query responses. */
        @JvmField
        val REDACT: QueryMask = Redact

        /**
         * The mask an `x-wow-mask` keyword states, as the Manifest writes it: `{keepPrefix, keepSuffix}` (each 0 when
         * left out), `{redact: true}`, or `{strategy}`, which keeps no prefix or suffix; [FULL] for none. A snapshot
         * read's schema and a dataset's source read it so ([me.ahoo.wow.query.dataset.QueryDatasetSource.Masked]).
         */
        @InternalWowApi
        @JvmStatic
        fun ofKeyword(keyword: Map<*, *>?): QueryMask {
            if (keyword == null) return FULL
            val redact = keyword[REDACT_KEY]
            if (redact != null) {
                require(redact == true) { "redact must be true when present" }
                require(STRATEGY !in keyword && KEEP_PREFIX !in keyword && KEEP_SUFFIX !in keyword) {
                    "a redacted mask keeps no strategy, prefix or suffix"
                }
                return REDACT
            }
            return when (val strategy = keyword[STRATEGY] as? String) {
                null -> Keep(keyword.count(KEEP_PREFIX), keyword.count(KEEP_SUFFIX))
                else -> {
                    require(KEEP_PREFIX !in keyword && KEEP_SUFFIX !in keyword) {
                        "a custom strategy keeps no prefix or suffix"
                    }
                    Strategy(strategy)
                }
            }
        }
    }
}

// The members of an `x-wow-mask` keyword ([QueryMask.ofKeyword]): an interface's companion holds only its fields.
private const val STRATEGY = "strategy"
private const val KEEP_PREFIX = "keepPrefix"
private const val KEEP_SUFFIX = "keepSuffix"
private const val REDACT_KEY = "redact"

private fun Map<*, *>.count(key: String): Int = (this[key] as? Number)?.toInt() ?: 0

/**
 * Supplies the instance of each custom mask strategy a Manifest names. The runtime does not load classes by name,
 * so a host registers the strategies its domain declares; a strategy no resolver supplies fails the
 * schema build instead of leaving the value unmasked.
 */
fun interface MaskStrategyResolver {
    /** The strategy registered under [name], or `null` when none is. */
    fun resolve(name: String): MaskStrategy?

    companion object {
        /** Resolves no custom strategy: only the built-in mask is available. */
        @JvmField
        val NONE: MaskStrategyResolver = MaskStrategyResolver { null }

        /** Resolves the [strategies] by name. */
        @JvmStatic
        fun of(strategies: Map<String, MaskStrategy>): MaskStrategyResolver {
            val registered = strategies.toMap()
            return MaskStrategyResolver { registered[it] }
        }
    }
}

/**
 * This resolver, a failure of its own (not a refusal of a schema) said with its class and the strategy asked, so that
 * the node's start that meets it says whose it is (#7725).
 */
internal fun MaskStrategyResolver.named(): MaskStrategyResolver = MaskStrategyResolver { name ->
    @Suppress("TooGenericExceptionCaught") // Whatever the application's resolver throws, it is its failure.
    try {
        resolve(name)
    } catch (failure: RuntimeException) {
        throw IllegalStateException("The mask strategy resolver ${javaClass.name} failed on [$name]: $failure", failure)
    }
}

/**
 * The sensitivity of one value: its [level] and how responses [mask] it, with the [compiled] strategy. Two rules are
 * equal when their level and mask are; the compiled instance is not part of the identity.
 */
@WowSpi
class MaskRule private constructor(
    val level: SensitivityLevel,
    val mask: QueryMask,
    val compiled: MaskStrategy,
) {
    /**
     * A rule masked by the built-in mask, or by a custom strategy [resolver] supplies: it compiles [mask], where the
     * private constructor takes the strategy already compiled.
     */
    constructor(
        level: SensitivityLevel,
        mask: QueryMask = QueryMask.FULL,
        resolver: MaskStrategyResolver = MaskStrategyResolver.NONE,
    ) : this(level, mask, compile(mask, resolver))

    override fun equals(other: Any?): Boolean = other is MaskRule && level == other.level && mask == other.mask

    override fun hashCode(): Int = 31 * level.hashCode() + mask.hashCode()

    override fun toString(): String = "MaskRule(level=$level, mask=$mask)"

    private companion object {
        val REDACT_STRATEGY: MaskStrategy = MaskStrategy { "" }

        fun compile(mask: QueryMask, resolver: MaskStrategyResolver): MaskStrategy = when (mask) {
            is QueryMask.Keep -> KeepMaskStrategy(mask.prefix, mask.suffix)
            QueryMask.Redact -> REDACT_STRATEGY
            is QueryMask.Strategy -> resolver.resolve(mask.name)
                ?: throw QuerySchemaConflictException("Mask strategy [${mask.name}] is not registered.")
        }
    }
}

/**
 * Whether a filter or sort may compare a protected value. [displayComparable] lets normal filters and sorts compare
 * [SensitivityLevel.DISPLAY] values (off by default); [displayAggregationFilterable] additionally lets aggregation
 * filters (root, element, and metric filters) compare [SensitivityLevel.DISPLAY] values (off by default, and still
 * requires [displayComparable]). [SensitivityLevel.CONFIDENTIAL] values never compare.
 */
@WowSpi
class QuerySensitivityPolicy @InternalWowApi constructor(
    val displayComparable: Boolean = false,
    val displayAggregationFilterable: Boolean = false,
) {
    /** Whether a filter or sort may compare a value protected at [level]; unprotected values always compare. */
    fun comparable(level: SensitivityLevel?): Boolean = when (level) {
        null -> true
        SensitivityLevel.DISPLAY -> displayComparable
        SensitivityLevel.CONFIDENTIAL -> false
    }

    /**
     * Whether an aggregation's filter (root, element, or metric filter) may compare a value protected at [level];
     * unprotected values always compare. [SensitivityLevel.DISPLAY] requires both [displayComparable] and
     * [displayAggregationFilterable]; [SensitivityLevel.CONFIDENTIAL] never compares.
     */
    fun aggregationFilterable(level: SensitivityLevel?): Boolean = when (level) {
        null -> true
        SensitivityLevel.DISPLAY -> displayComparable && displayAggregationFilterable
        SensitivityLevel.CONFIDENTIAL -> false
    }

    override fun equals(other: Any?): Boolean = this === other || other is QuerySensitivityPolicy &&
        displayComparable == other.displayComparable &&
        displayAggregationFilterable == other.displayAggregationFilterable

    override fun hashCode(): Int = 31 * displayComparable.hashCode() + displayAggregationFilterable.hashCode()

    override fun toString(): String =
        "QuerySensitivityPolicy(displayComparable=$displayComparable, " +
            "displayAggregationFilterable=$displayAggregationFilterable)"

    companion object {
        @JvmField
        val DEFAULT = QuerySensitivityPolicy()

        /**
         * The policy that lets queries compare display-level values when [displayComparable], and lets aggregation
         * filters compare them when [displayAggregationFilterable] is also enabled.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            displayComparable: Boolean,
            displayAggregationFilterable: Boolean = false,
        ): QuerySensitivityPolicy = QuerySensitivityPolicy(displayComparable, displayAggregationFilterable)
    }
}

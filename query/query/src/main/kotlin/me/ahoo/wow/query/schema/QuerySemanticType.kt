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

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAccessor
import java.util.concurrent.TimeUnit

/**
 * What a field's value means beyond its type; a field has at most one. A `type` this version does not know reads as
 * [Unknown], so a client on an older version can still read a newer server's descriptor. The wire names (the
 * descriptor's `type`) are `TEMPORAL_DATE`, `TEMPORAL_EPOCH`, `TEMPORAL_FORMATTED`, `DECIMAL`, `MONEY`, `DURATION` and
 * `REFERENCE`, as [QueryJson][me.ahoo.wow.query.json.QueryJson] writes them.
 */
@ExperimentalWowApi
interface QuerySemanticType {
    /**
     * A semantic type whose `type` this version does not know, read from a newer server: treat the field as having
     * no semantic type. Only ever read, never declared: a schema that declares it is rejected when it is built.
     */
    data object Unknown : QuerySemanticType
}

/**
 * A temporal semantic type: how a field stores an instant or a date (`TEMPORAL_DATE`, `TEMPORAL_EPOCH`,
 * `TEMPORAL_FORMATTED`).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@ExperimentalWowApi
sealed interface Temporal : QuerySemanticType {
    data object Date : Temporal
    class Epoch @InternalWowApi constructor(
        val timeUnit: TimeUnit = TimeUnit.MILLISECONDS,
    ) : Temporal {
        override fun equals(other: Any?): Boolean =
            this === other || other is Epoch && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Epoch(timeUnit=$timeUnit)"

        private fun valueFields(): List<Any?> = listOf(timeUnit)

        companion object {
            /** A [Epoch] of the given values. */
            @JvmStatic
            @JvmOverloads
            fun of(timeUnit: TimeUnit = TimeUnit.MILLISECONDS): Epoch = Epoch(timeUnit)
        }
    }
    class Formatted @InternalWowApi constructor(
        val pattern: String,
    ) : Temporal {
        /** The formatter of [pattern], built once with the field's schema rather than per query. */
        private val formatter: DateTimeFormatter = run {
            require(pattern.isNotBlank()) { "Temporal pattern cannot be blank." }
            DateTimeFormatter.ofPattern(pattern)
        }

        /**
         * Whether text written in [pattern] orders as the moments it writes: its fields from the year down (year,
         * month, day, hour, minute, second, then a fraction), none skipped, each at a fixed width (`yyyy-MM-dd
         * HH:mm:ss`). Text written otherwise (`dd/MM/yyyy`, a month's name, a 12-hour clock, an offset) is compared by
         * equality alone ([storageFamilies]): a range, a sort or a relative-time window over it would compare text.
         * Read once from the pattern, and no member of the descriptor's JSON.
         */
        internal fun ordersAsText(): Boolean = textOrdered

        private val textOrdered: Boolean = writesFieldsFromTheYearDown(pattern)

        /** [moment] written in [pattern]. */
        internal fun format(moment: TemporalAccessor): String = formatter.format(moment)

        override fun equals(other: Any?): Boolean =
            this === other || other is Formatted && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Formatted(pattern=$pattern)"

        private fun valueFields(): List<Any?> = listOf(pattern)

        companion object {
            /** A [Formatted] of the given values. */
            @JvmStatic
            fun of(pattern: String): Formatted = Formatted(pattern)
        }
    }
}

/**
 * How a numeric field is meant to be read: its decimal [scale], and for [Money] its currency. This is
 * display and totalling semantics for query consumers, never inferred from the JVM type, and it does not change how
 * the field is queried.
 */
internal sealed interface NumericFormat : QuerySemanticType {
    /** The number of digits after the decimal point. */
    val scale: Int

    /** A fixed-point decimal with [scale] fraction digits. */
    data class Decimal(override val scale: Int) : NumericFormat {
        init {
            requireScale(scale)
        }
    }

    /**
     * An amount of money in exactly one of a fixed ISO 4217 [currency] or the currency named by the sibling string
     * field [currencyField]. With a fixed currency, [scale] defaults to the currency's standard fraction digits
     * (`java.util.Currency.defaultFractionDigits`: 2 for CNY, 0 for JPY); with [currencyField] it must be given.
     */
    data class Money(
        val currency: String? = null,
        val currencyField: String? = null,
        override val scale: Int,
    ) : NumericFormat {
        init {
            require((currency == null) != (currencyField == null)) {
                "MONEY names exactly one of currency and currencyField."
            }
            currency?.let(::standardCurrency)
            currencyField?.let {
                require(it.matches(PROPERTY_NAME)) { "MONEY currencyField [$it] must name a sibling property." }
            }
            requireScale(scale)
        }

        companion object {
            /** Resolves an omitted [scale]: a fixed [currency]'s standard fraction digits. */
            @JvmStatic
            fun of(
                currency: String? = null,
                currencyField: String? = null,
                scale: Int? = null,
            ): Money {
                require((currency == null) != (currencyField == null)) {
                    "MONEY names exactly one of currency and currencyField."
                }
                require(scale != null || currency != null) { "MONEY with a currencyField must declare its scale." }
                val resolved = scale ?: standardCurrency(checkNotNull(currency)).defaultFractionDigits
                require(resolved >= 0) { "MONEY currency [$currency] has no standard scale; declare one." }
                return Money(currency, currencyField, resolved)
            }

            private val PROPERTY_NAME = Regex("^@?[A-Za-z_][A-Za-z0-9_-]*$")

            private fun standardCurrency(code: String): java.util.Currency {
                val currency = try {
                    java.util.Currency.getInstance(code)
                } catch (error: IllegalArgumentException) {
                    throw IllegalArgumentException("MONEY currency [$code] is not an ISO 4217 code.", error)
                }
                require(currency.currencyCode == code) { "MONEY currency [$code] is not an ISO 4217 code." }
                return currency
            }
        }
    }

    companion object {
        /** The largest scale a decimal field may declare: the digits a 128-bit decimal holds. */
        const val MAX_SCALE: Int = 34

        private fun requireScale(scale: Int) {
            require(scale in 0..MAX_SCALE) { "Numeric scale must be within [0, $MAX_SCALE], but was [$scale]." }
        }
    }
}

/**
 * A number that is a length of time counted in [timeUnit], such as a timeout in seconds, so query consumers format it
 * as a duration. Declared on the model (`@QueryDuration`), never inferred: an `Int` does not tell its unit. It does
 * not change how the field is queried.
 */
internal data class TimeSpan(val timeUnit: TimeUnit) : QuerySemanticType

/**
 * A value that is the id of an aggregate: the one named by [contextName] and [aggregateName], or, per record, the one
 * named by the sibling string fields [contextNameField] and [aggregateNameField] (as a serialized `AggregateId` holds
 * them). Exactly one of the two pairs is given. Query consumers use it to look up and link to the aggregate; it does
 * not change how the field is queried.
 */
internal data class Reference(
    val contextName: String? = null,
    val aggregateName: String? = null,
    val contextNameField: String? = null,
    val aggregateNameField: String? = null,
    val tenantField: String? = null,
) : QuerySemanticType {
    init {
        val named = contextName != null || aggregateName != null
        val byFields = contextNameField != null || aggregateNameField != null
        require(named != byFields) {
            "REFERENCE names exactly one of contextName and aggregateName, or contextNameField and aggregateNameField."
        }
        if (named) {
            require(contextName != null && aggregateName != null) {
                "REFERENCE names both contextName and aggregateName."
            }
            listOf(contextName, aggregateName).forEach {
                require(it.matches(AGGREGATE_NAME)) { "REFERENCE name [$it] is invalid." }
            }
        } else {
            require(contextNameField != null && aggregateNameField != null) {
                "REFERENCE names both contextNameField and aggregateNameField."
            }
            listOf(contextNameField, aggregateNameField).forEach {
                require(it.matches(PROPERTY_NAME)) { "REFERENCE field [$it] must name a sibling property." }
            }
        }
        tenantField?.let {
            require(it.matches(PROPERTY_NAME)) { "REFERENCE tenantField [$it] must name a sibling property." }
        }
    }

    private companion object {
        val AGGREGATE_NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")
        val PROPERTY_NAME = Regex("^@?[A-Za-z_][A-Za-z0-9_-]*$")
    }
}

/**
 * Text read from a schema `format` whose written form does not order as the values it writes: an ISO-8601 duration
 * (`duration`, a `Duration`, a `Period` or a `kotlin.time.Duration`: `PT10M` before `PT5M`, `P1Y` before `P2M`) or a
 * time with its offset (`time` of an `OffsetTime`: `10:00+08:00`, 02:00 at UTC, after `03:00Z`). The Manifest's
 * reader declares it from the format, never the model; it is granted equality and no order ([storageFamilies]), and
 * the descriptor names no semantic type for it, as it named none before.
 */
internal data class UnorderedText(val format: String) : QuerySemanticType

/** The fields a pattern that orders as text writes, in order, each by its letters and its fixed width. */
private val TEXT_ORDERED_FIELDS = listOf(
    setOf('y', 'u') to 4,
    setOf('M') to 2,
    setOf('d') to 2,
    setOf('H') to 2,
    setOf('m') to 2,
    setOf('s') to 2,
)

/** The letter of a fraction of a second, which may end a pattern that orders as text, at any fixed width. */
private const val FRACTION = 'S'

/** Whether [pattern] writes its fields from the year down, each at a fixed width ([Temporal.Formatted.ordersAsText]). */
private fun writesFieldsFromTheYearDown(pattern: String): Boolean {
    val fields = patternFields(pattern)
    return !fields.isNullOrEmpty() && fields.withIndex().all { (index, field) ->
        val (letter, width) = field
        TEXT_ORDERED_FIELDS.getOrNull(index)?.let { (letters, fixed) -> letter in letters && width == fixed }
            ?: (index == TEXT_ORDERED_FIELDS.size && letter == FRACTION)
    }
}

/**
 * The fields of a `DateTimeFormatter` [pattern], each its letter and how many times it repeats, quoted text and other
 * literals left out; null when an optional section (`[…]`) makes its width vary. [pattern] is one the formatter accepted
 * ([Temporal.Formatted] builds it first), so each quote is closed and each `]` follows a `[`.
 */
private fun patternFields(pattern: String): List<Pair<Char, Int>>? {
    val fields = ArrayList<Pair<Char, Int>>()
    var at = 0
    while (at < pattern.length) {
        val char = pattern[at]
        when {
            char == '\'' -> at = pattern.indexOf('\'', at + 1) + 1
            char == '[' -> return null
            char in 'A'..'Z' || char in 'a'..'z' -> {
                var end = at
                while (end < pattern.length && pattern[end] == char) end++
                fields += char to end - at
                at = end
            }
            else -> at++
        }
    }
    return fields
}

/**
 * A field kept only for existing callers: it can still be queried, but new queries and view definitions should avoid
 * it. [message] says why, or what to use instead; omitted when the declaration gave none.
 */
@WowSpi
class QueryDeprecation @InternalWowApi constructor(val message: String? = null) {
    override fun equals(other: Any?): Boolean = this === other || other is QueryDeprecation && message == other.message

    override fun hashCode(): Int = message.hashCode()

    override fun toString(): String = "QueryDeprecation(message=$message)"
}

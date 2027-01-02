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

package me.ahoo.wow.api.query.annotation

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import kotlin.reflect.KClass

/**
 * How much the query subsystem protects a [Sensitive] field's raw value. Both levels mask the value in every query
 * result; they differ in what a query may do with the raw value, and in whether the service's own code may ask for it:
 * a revealing read (`TrustedQueries.revealed()`, a subscription handler's `queries.revealed()`) returns a `DISPLAY`
 * value raw, never a `CONFIDENTIAL` one.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. A level added within 10.x protects
 * no more than masking: one that protects more than [CONFIDENTIAL] is not added before a major version, since every node
 * would have to read it first. So a reader of `wow_catalog` rows that meets a level it does not know reads it as
 * [CONFIDENTIAL], the strongest it enforces, masked and never compared, and never protects it less than the level asks.
 * A node's reader of its own Manifest fragment (`ManifestTree.read` with `ReadMode.Strict`) refuses an unknown `x-wow-sensitive`
 * level at build time and startup; a peer contract or fetched Manifest warns on an unknown level so a peer on a later
 * 10.x minor still reads, and a scheduled command of such a schema is answered `null`.
 */
enum class SensitivityLevel(private val rank: Int) {
    /**
     * Masked in results. Not compared by default; when `wow.query.sensitivity.display-comparable` is enabled, filters
     * and paged sorts compare the raw value (where range conditions can approach it step by step). Grouping, `ANY`,
     * field metrics, arithmetic references and cursor sorts are always rejected.
     */
    DISPLAY(1),

    /**
     * Masked in results and never compared: no filter, sort, search, grouping or metric may reference the field.
     * Purely confidential arrays and maps fold to `[]` / `{}` in masked responses so neither count nor emptiness is
     * disclosed.
     */
    CONFIDENTIAL(2),
    ;

    /** The stricter of this level and [other] under the protection order (`CONFIDENTIAL > DISPLAY`). */
    fun stricterOf(other: SensitivityLevel): SensitivityLevel = if (rank >= other.rank) this else other

    /** Whether this level protects less than [other]. */
    fun isLooserThan(other: SensitivityLevel): Boolean = rank < other.rank

    companion object {
        private const val UNKNOWN_WIRE_RANK: Int = Int.MAX_VALUE

        /**
         * Compares two optional sensitivity levels under the protection order (`null < DISPLAY < CONFIDENTIAL`).
         */
        @JvmStatic
        fun compare(left: SensitivityLevel?, right: SensitivityLevel?): Int =
            (left?.rank ?: 0).compareTo(right?.rank ?: 0)

        /** The stricter of [left] and [right], or `null` when both are unprotected (`null`). */
        @JvmStatic
        fun stricterOf(left: SensitivityLevel?, right: SensitivityLevel?): SensitivityLevel? = when {
            left == null -> right
            right == null -> left
            else -> left.stricterOf(right)
        }

        /**
         * Compares two wire sensitivity level names (`"display"`, `"confidential"`, ...): `null` or blank ranks lowest,
         * known levels follow the protection order, and any unrecognized non-blank name ranks above every known level
         * so a level added in a newer release never ranks below a known one.
         */
        @JvmStatic
        fun compareWireNames(left: String?, right: String?): Int =
            wireRank(left).compareTo(wireRank(right))

        /**
         * Parses a wire or enum sensitivity level name case-insensitively (`"display"`, `"DISPLAY"`, `"confidential"`),
         * returning `null` when absent, blank, or unrecognized.
         */
        @JvmStatic
        fun parseOrNull(wireName: String?): SensitivityLevel? {
            val normalized = wireName?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return entries.firstOrNull {
                it.name.equals(normalized, ignoreCase = true) ||
                    it.name.replace('_', '-').equals(normalized, ignoreCase = true)
            }
        }

        /**
         * Parses a wire sensitivity level name, returning `null` when absent or blank and defaulting any unrecognized
         * non-blank name to [CONFIDENTIAL], the strongest level this version enforces.
         */
        @JvmStatic
        fun fromWireNameOrConfidential(wireName: String?): SensitivityLevel? {
            val normalized = wireName?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return parseOrNull(normalized) ?: CONFIDENTIAL
        }

        private fun wireRank(wireName: String?): Int {
            val normalized = wireName?.trim()?.takeIf(String::isNotEmpty) ?: return 0
            return parseOrNull(normalized)?.rank ?: UNKNOWN_WIRE_RANK
        }
    }
}

/**
 * Declares a sensitive field of a query model: its [level] and how query results [mask] it.
 *
 * It decides what a read from Wow's stores returns: a query, a state read, an event query, a trace, an entry of the
 * state view cache. A service route's answer stays unmasked and is written as the handler returns it: what a handler
 * reads through `call.queries` is already masked, and a handler that returns data it built itself is responsible for
 * it. A published stream carries both levels masked, unless its owner declares that it reveals its
 * [SensitivityLevel.DISPLAY] values (`@AggregateRoot(revealsDisplay = true)`) and the service shares them
 * (`wow.query.sensitivity.display-shared`): a topic's ACL is then what protects those. It does not change what Wow
 * stores or forwards, and it is not encryption at rest: the log, the snapshots, every `SinkProvider`'s sinks
 * (ClickHouse's tables, Elasticsearch's event index, and any third-party sink, each receiving raw records as a store of
 * the owner's), the command topic, peer calls and the timer store (which carry command bodies whole) hold the value as
 * written, so each store's grants, topic ACL or internal-port boundary is what protects it there.
 *
 * Sensitivity is declared only on the domain field, never in a declaration file or by a string path, so renaming the
 * field cannot silently drop the protection. The field must be a JVM `String` that serializes as a JSON string. A value
 * is masked by its path, so a recursive type (a tree whose children are trees) of a state, an event or a command holds
 * none: no path reaches one below the recursion, and the build refuses such a type.
 *
 * ```kotlin
 * data class AccountState(
 *     @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
 *     val password: String,
 *     @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
 *     val phone: String?,
 * )
 * ```
 *
 * It can also annotate an annotation class, which then declares the same sensitivity wherever it is used.
 *
 * On a value type — a Kotlin value class or a type with a `@JsonValue` member (its own, a superclass's or an
 * interface's getter), serialized as a string — it protects every property declared with that type, in a collection,
 * a map's values, an `Optional`, a `Sequence` or through a type parameter (`Page<PhoneNumber>`) alike, in states,
 * events and commands, so one value keeps one level everywhere. It is declared on the class, or on the member the type
 * is written by (the value class's property, the `@JsonValue` member, or a getter that member overrides). A value type
 * whose member holds a sensitive one, itself or in a container, is sensitive too, at that level or a stricter one it
 * declares, never a looser one. A class and its member that both declare it declare the same, or the build fails; so
 * does a `@Sensitive` on another member of the type, which is not written, and a generic value type holding a
 * sensitive one through its type parameter, which the schema describes as any value. A property may repeat or tighten
 * the type's level, never loosen it:
 *
 * ```kotlin
 * @JvmInline
 * @Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
 * value class PhoneNumber(val value: String)
 * ```
 *
 * Any other class carrying `@Sensitive` fails the schema build.
 *
 * A property also carries the `@Sensitive` of the members it overrides, a getter of an interface the state implements
 * or a property of its superclass, so a read model interface can declare it once (`@get:Sensitive`) for the states
 * that implement it, and an override cannot drop it. The overriding property may declare its own, to choose the mask
 * or tighten the level, never to loosen it. Two overridden members that declare different ones fail the build,
 * naming both; the property declares its own, at the stricter level, to choose.
 */
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class Sensitive(
    val level: SensitivityLevel,
    val mask: Mask = Mask(),
)

/**
 * How query results mask a [Sensitive] value.
 *
 * The built-in mask keeps [keepPrefix] leading and [keepSuffix] trailing Unicode code points and replaces every other
 * code point with one `*`; the default keeps nothing. A value too short to keep both edges is masked completely.
 * A custom [strategy] replaces the built-in mask; [keepPrefix] and [keepSuffix] must then stay `0`.
 */
@Target
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class Mask(
    val keepPrefix: Int = 0,
    val keepSuffix: Int = 0,
    /**
     * A custom strategy: a Kotlin `object` or a public class with a no-argument constructor. [MaskStrategy] itself,
     * the default, selects the built-in mask.
     */
    val strategy: KClass<out MaskStrategy> = MaskStrategy::class,
)

/**
 * Masks one string value of a query result ([SensitiveValue]). It must not return `null` and should keep an empty
 * string empty.
 */
fun interface MaskStrategy {
    fun mask(value: SensitiveValue): String
}

/**
 * A sensitive value as a [MaskStrategy] sees it: the raw [value] of a query result and the [level] its field declares.
 * Fields may be added in a minor release: construct it with [of]; the constructor is internal to Wow. Masking does not
 * depend on the caller, every caller seeing the same mask, so no caller is among its fields. A revealing read, which
 * returns a `DISPLAY` value raw, does not ask the strategy for it at all.
 *
 * Its [toString] names the level only, so a logged value never shows the raw one.
 */
@Poko
class SensitiveValue @InternalWowApi constructor(
    val value: String,
    val level: SensitivityLevel,
) {
    override fun toString(): String = "SensitiveValue(level=$level)"

    companion object {
        /** A [SensitiveValue] of the given values, for a strategy's own tests. */
        @JvmStatic
        fun of(value: String, level: SensitivityLevel): SensitiveValue = SensitiveValue(value, level)
    }
}

/** The built-in mask: keeps [keepPrefix] leading and [keepSuffix] trailing code points and masks the rest. */
class KeepMaskStrategy(private val keepPrefix: Int = 0, private val keepSuffix: Int = 0) : MaskStrategy {
    init {
        require(keepPrefix >= 0 && keepSuffix >= 0) { "Mask keepPrefix and keepSuffix must not be negative." }
    }

    override fun mask(value: SensitiveValue): String {
        val codePoints = value.value.codePoints().toArray()
        val size = codePoints.size
        if (keepPrefix >= size || keepSuffix >= size - keepPrefix) return "*".repeat(size)
        return buildString {
            codePoints.take(keepPrefix).forEach(::appendCodePoint)
            append("*".repeat(size - keepPrefix - keepSuffix))
            codePoints.takeLast(keepSuffix).forEach(::appendCodePoint)
        }
    }
}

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

package me.ahoo.wow.api.access

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko

/**
 * What an access policy decides for one caller ([AccessPolicy]): a predicate over an aggregate's access attributes,
 * the caller's claims already in it. The query side compiles it to a filter its storage applies; the kernel and the
 * test DSL evaluate it on an aggregate's attribute values ([allows]). Both read it alike:
 *
 * - **Deny by default.** A comparison with a claim the caller does not hold ([Unknown]) holds neither way, and nor does
 *   a comparison of a value the aggregate does not have: its attribute absent, or its record holding none. The
 *   predicate is read in negation normal form, `not` pushed down to the comparisons, each negated comparison holding
 *   only for a present value (`not(a eq x)` is `a` present and not `x`). So an absent value or a missing claim never
 *   grants, however the predicate negates it, and SQL, document and in-memory storage agree on it.
 * - **Logic.** [AllOf] holds when each of its predicates does (none: always), [AnyOf] when one does (none: never),
 *   [Not] when its predicate does not, as above; [Allowed] always, [Denied] never.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface AccessPredicate {
    /** Grants: holds for every aggregate (`allowAll()`, `allowIf(true)`). */
    object Allowed : AccessPredicate {
        override fun toString(): String = "Allowed"
    }

    /** Denies: holds for none (`denyAll()`, `allowIf(false)`). */
    object Denied : AccessPredicate {
        override fun toString(): String = "Denied"
    }

    /** A comparison with a claim the caller does not hold: it holds for none, and neither does its negation. */
    object Unknown : AccessPredicate {
        override fun toString(): String = "Unknown"
    }

    /**
     * The [attribute]'s value compared by [operator] with [values], the caller's, never empty but for the checks.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Comparison @InternalWowApi constructor(
        val attribute: AccessAttribute<*, *>,
        val operator: AccessOperator,
        val values: List<Any> = emptyList(),
    ) : AccessPredicate {
        init {
            require(attribute.multiple == operator.multiple) {
                "$operator compares ${if (operator.multiple) "several values" else "one value"}, not ${attribute.name}."
            }
            require(values.isNotEmpty() == operator.compares) {
                "$operator of ${attribute.name} takes ${if (operator.compares) "at least one value" else "no values"}."
            }
        }

        // Values may come from caller claims: name the attribute, operator and value count alone (#8131).
        override fun toString(): String = "${attribute.name} $operator (${values.size})"

        companion object {
            /** A Comparison of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(
                attribute: AccessAttribute<*, *>,
                operator: AccessOperator,
                values: List<Any> = emptyList(),
            ): Comparison = Comparison(attribute, operator, values.toList())
        }
    }

    /**
     * Holds when [predicate] does not, for a present value (see [AccessPredicate]).
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Not @InternalWowApi constructor(val predicate: AccessPredicate) : AccessPredicate {
        override fun toString(): String = "not($predicate)"

        companion object {
            /** A Not of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(predicate: AccessPredicate): Not = Not(predicate)
        }
    }

    /**
     * Holds when each of [predicates] does; always when there is none.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class AllOf @InternalWowApi constructor(val predicates: List<AccessPredicate>) : AccessPredicate {
        override fun toString(): String = "allOf$predicates"

        companion object {
            /** An AllOf of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(predicates: List<AccessPredicate>): AllOf = AllOf(predicates.toList())
        }
    }

    /**
     * Holds when one of [predicates] does; never when there is none.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class AnyOf @InternalWowApi constructor(val predicates: List<AccessPredicate>) : AccessPredicate {
        override fun toString(): String = "anyOf$predicates"

        companion object {
            /** An AnyOf of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(predicates: List<AccessPredicate>): AnyOf = AnyOf(predicates.toList())
        }
    }

    /**
     * Whether this predicate grants access to an aggregate whose attribute values [valueOf] gives: a single
     * attribute's value or null, a multiple one's values (a collection), or null when the aggregate has none of it.
     * An enum attribute's value is its constant, as the predicate holds it. A state holds every attribute its model
     * declares; a stored record stamped before an attribute was declared holds no key of it, which is no value but
     * [Unknown], and a query's filter reads a comparison of it so. So is an attribute the aggregate does not have at
     * all: one its model does not declare, or the owner of a tenant's aggregate. A null from [valueOf] holds
     * [AccessOperator.IS_NULL], so a comparison of an attribute without a key is read as [Unknown] before it is asked,
     * as the kernel reads it.
     */
    fun allows(valueOf: (AccessAttribute<*, *>) -> Any?): Boolean = holds(this, valueOf, negated = false)

    private companion object {
        fun holds(predicate: AccessPredicate, valueOf: (AccessAttribute<*, *>) -> Any?, negated: Boolean): Boolean =
            when (predicate) {
                Allowed -> !negated
                Denied -> negated
                Unknown -> false
                is Not -> holds(predicate.predicate, valueOf, !negated)
                is AllOf -> if (negated) {
                    predicate.predicates.any { holds(it, valueOf, negated = true) }
                } else {
                    predicate.predicates.all { holds(it, valueOf, negated = false) }
                }
                is AnyOf -> if (negated) {
                    predicate.predicates.all { holds(it, valueOf, negated = true) }
                } else {
                    predicate.predicates.any { holds(it, valueOf, negated = false) }
                }
                is Comparison -> compares(predicate, valueOf(predicate.attribute), negated)
            }

        /** [comparison] of [value], or its negation; an absent value holds neither way, but as one that is null. */
        fun compares(comparison: Comparison, value: Any?, negated: Boolean): Boolean {
            if (value == null) {
                return comparison.operator == AccessOperator.IS_NULL && !negated
            }
            val values = comparison.values
            val holds = when (comparison.operator) {
                AccessOperator.IS_NULL -> false
                AccessOperator.EQUAL -> value == values.single()
                AccessOperator.IN -> value in values
                AccessOperator.STARTS_WITH -> (value as String).startsWith(values.single() as String)
                AccessOperator.CONTAINS -> values.single() in value as Collection<*>
                AccessOperator.CONTAINS_ANY -> values.any { it in value as Collection<*> }
                AccessOperator.IS_EMPTY -> (value as Collection<*>).isEmpty()
            }
            return holds != negated
        }
    }
}

/**
 * How a [AccessPredicate.Comparison] compares an attribute's value with the caller's: [EQUAL], [IN], [STARTS_WITH] and
 * [IS_NULL] a single attribute's value, [CONTAINS], [CONTAINS_ANY] and [IS_EMPTY] a multiple one's.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class AccessOperator(val multiple: Boolean, val compares: Boolean) {
    /** The value is the one given. */
    EQUAL(multiple = false, compares = true),

    /** The value is one of those given. */
    IN(multiple = false, compares = true),

    /**
     * The value, a string, starts with the one given: a prefix of a materialized path such as `/acme/sales/`. Text is
     * compared, so end both the path and the claim with the separator.
     */
    STARTS_WITH(multiple = false, compares = true),

    /** The aggregate has no value. */
    IS_NULL(multiple = false, compares = false),

    /** The values hold the one given. */
    CONTAINS(multiple = true, compares = true),

    /** The values hold one of those given. */
    CONTAINS_ANY(multiple = true, compares = true),

    /** The values are none. */
    IS_EMPTY(multiple = true, compares = false),
}

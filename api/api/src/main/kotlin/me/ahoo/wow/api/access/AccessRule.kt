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

/**
 * Whether an [AccessPolicy] can be exported and evaluated locally as pure-data [AccessRule] IR ([DECLARATIVE]), or
 * contains Kotlin closures that must be delegated to the owning service ([DELEGATED]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class AccessPolicyMode {
    /** Both read and write predicates are built exclusively from declarative [AccessRule] IR. */
    DECLARATIVE,

    /** At least one predicate uses a Kotlin closure and cannot be exported as pure-data IR. */
    DELEGATED,
}

/**
 * The scalar value type of an access attribute referenced by an [AccessRule.Comparison]: [STRING] (including enum
 * names), [INT], [LONG] or [BOOLEAN].
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class AccessValueType {
    /** A string, or an enum constant represented by its name. */
    STRING,

    /** A 32-bit signed integer (`Int`). */
    INT,

    /** A 64-bit signed integer (`Long`). */
    LONG,

    /** A boolean (`Boolean`). */
    BOOLEAN,
}

/**
 * The right-hand value source of an [AccessRule.Comparison]: either a [Single] value (for `EQUAL`, `STARTS_WITH`,
 * `CONTAINS`) or [Multiple] values (for `IN`, `CONTAINS_ANY`), resolved from the caller or given as policy literals.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface AccessValue {
    /**
     * A value resolving to at most one scalar for [AccessOperator.EQUAL], [AccessOperator.STARTS_WITH] and
     * [AccessOperator.CONTAINS].
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    sealed interface Single : AccessValue

    /**
     * A value resolving to zero or more scalars for [AccessOperator.IN] and [AccessOperator.CONTAINS_ANY].
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    sealed interface Multiple : AccessValue

    /** The caller's subject ([me.ahoo.wow.api.caller.Caller.subject]). */
    object CallerSubject : Single {
        override fun toString(): String = "CallerSubject"
    }

    /** The caller's tenant ([me.ahoo.wow.api.caller.Caller.tenantId]). */
    object CallerTenant : Single {
        override fun toString(): String = "CallerTenant"
    }

    /** The owner of the caller's scope (`caller.scope.ownerId`). */
    object CallerOwner : Single {
        override fun toString(): String = "CallerOwner"
    }

    /** The space of the caller's scope (`caller.scope.spaceId`). */
    object CallerSpace : Single {
        override fun toString(): String = "CallerSpace"
    }

    /** The caller's application ([me.ahoo.wow.api.caller.Caller.app]). */
    object CallerApp : Single {
        override fun toString(): String = "CallerApp"
    }

    /** The first value of the caller's claim [name] that is not blank; a caller without one holds no value of it. */
    class CallerClaim(val name: String) : Single {
        init {
            require(name.isNotBlank()) { "A caller claim name is not blank." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is CallerClaim && name == other.name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "CallerClaim($name)"
    }

    /** All values of the caller's claim [name] that are not blank. */
    class CallerClaims(val name: String) : Multiple {
        init {
            require(name.isNotBlank()) { "A caller claim name is not blank." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is CallerClaims && name == other.name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "CallerClaims($name)"
    }

    /** A single policy literal scalar (`String`, `Int`, `Long` or `Boolean`). */
    class Literal(val value: Any) : Single {
        init {
            require(isScalar(value)) {
                "An access rule literal must be a String, Int, Long or Boolean, not ${value.javaClass.name}."
            }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Literal && value == other.value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "Literal(${value.javaClass.simpleName})"
    }

    /** Policy literal scalars (`String`, `Int`, `Long` or `Boolean`), possibly empty. */
    class Literals(values: List<Any>) : Multiple {
        val values: List<Any> = values.toList()

        init {
            this.values.forEach { value ->
                require(isScalar(value)) {
                    "An access rule literal must be a String, Int, Long or Boolean, not ${value.javaClass.name}."
                }
            }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Literals && values == other.values

        override fun hashCode(): Int = values.hashCode()

        override fun toString(): String = "Literals(${values.size})"
    }

    private companion object {
        fun isScalar(value: Any): Boolean = value is String || value is Int || value is Long || value is Boolean
    }
}

/**
 * A declarative, storage-neutral, JSON-serializable access rule IR ([AccessPolicy.readRule],
 * [AccessPolicy.writeRule]). Unlike a Kotlin closure predicate on [AccessPolicyBuilder], an [AccessRule] is pure data:
 * a source service evaluates it locally as an [AccessPredicate], and exports it with a deterministic
 * [AccessPolicy.policyDigest] so remote query nodes can evaluate it directly against a
 * [me.ahoo.wow.api.caller.Caller] with zero RPC.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface AccessRule {
    /** Grants every aggregate (`allowAll()`). */
    object Allow : AccessRule {
        override fun toString(): String = "Allow"
    }

    /** Denies every aggregate (`denyAll()`). */
    object Deny : AccessRule {
        override fun toString(): String = "Deny"
    }

    /**
     * The default scope rule (`ownerAndSpace()`): delegates to [ScopeAccess.of], comparing [AccessAttribute.OWNER] and
     * [AccessAttribute.SPACE] with the caller's scope as narrowed by the aggregate's
     * [me.ahoo.wow.api.aggregate.Ownership] (restricting an unstated ownerless caller on an owner-scoped aggregate to
     * records with no owner).
     */
    object OwnerAndSpace : AccessRule {
        override fun toString(): String = "OwnerAndSpace"
    }

    /** Grants every aggregate when the caller holds [role], and denies otherwise (`allowIf(caller.hasRole(role))`). */
    class HasRole(val role: String) : AccessRule {
        init {
            require(role.isNotBlank()) { "A role name is not blank." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is HasRole && role == other.role

        override fun hashCode(): Int = role.hashCode()

        override fun toString(): String = "HasRole($role)"
    }

    /**
     * Compares the aggregate's access attribute named [attribute] (of [valueType]) by [operator] against [value]
     * (required when [AccessOperator.compares] is true, null otherwise).
     */
    class Comparison(
        val attribute: String,
        val valueType: AccessValueType,
        val operator: AccessOperator,
        val value: AccessValue? = null,
    ) : AccessRule {
        init {
            require(attribute.isNotBlank()) { "An access attribute name is not blank." }
            if (attribute in AccessAttribute.BUILT_IN) {
                require(valueType == AccessValueType.STRING) {
                    "Built-in access attribute $attribute is of type STRING, not $valueType."
                }
                require(!operator.multiple) {
                    "$operator compares several values, not built-in single attribute $attribute."
                }
            }
            if (operator == AccessOperator.STARTS_WITH) {
                require(valueType == AccessValueType.STRING) {
                    "$operator requires a STRING attribute, not $valueType."
                }
            }
            when (operator) {
                AccessOperator.IS_NULL, AccessOperator.IS_EMPTY ->
                    require(value == null) { "$operator of $attribute takes no value." }

                AccessOperator.EQUAL, AccessOperator.STARTS_WITH, AccessOperator.CONTAINS -> {
                    require(value is AccessValue.Single) {
                        "$operator of $attribute requires a single AccessValue."
                    }
                    if (value is AccessValue.Literal) {
                        require(matchesType(value.value, valueType)) {
                            "$attribute of type $valueType cannot compare literal of ${value.value.javaClass.name}."
                        }
                    }
                }

                AccessOperator.IN, AccessOperator.CONTAINS_ANY -> {
                    require(value is AccessValue.Multiple) {
                        "$operator of $attribute requires a multiple AccessValue."
                    }
                    if (value is AccessValue.Literals) {
                        value.values.forEach { literal ->
                            require(matchesType(literal, valueType)) {
                                "$attribute of type $valueType cannot compare literal of ${literal.javaClass.name}."
                            }
                        }
                    }
                }
            }
        }

        override fun equals(other: Any?): Boolean =
            this === other ||
                other is Comparison &&
                attribute == other.attribute &&
                valueType == other.valueType &&
                operator == other.operator &&
                value == other.value

        override fun hashCode(): Int = listOf(attribute, valueType, operator, value).hashCode()

        override fun toString(): String =
            if (value == null) "$attribute $operator" else "$attribute $operator $value"

        private companion object {
            fun matchesType(value: Any, valueType: AccessValueType): Boolean = when (valueType) {
                AccessValueType.STRING -> value is String
                AccessValueType.INT -> value is Int
                AccessValueType.LONG -> value is Long
                AccessValueType.BOOLEAN -> value is Boolean
            }
        }
    }

    /** Holds when [rule] does not, under the same deny-by-default semantics as [AccessPredicate.Not]. */
    class Not(val rule: AccessRule) : AccessRule {
        override fun equals(other: Any?): Boolean =
            this === other || other is Not && rule == other.rule

        override fun hashCode(): Int = rule.hashCode()

        override fun toString(): String = "not($rule)"
    }

    /** Holds when each of [rules] does; always when empty. */
    class AllOf(rules: List<AccessRule>) : AccessRule {
        val rules: List<AccessRule> = rules.toList()

        override fun equals(other: Any?): Boolean =
            this === other || other is AllOf && rules == other.rules

        override fun hashCode(): Int = rules.hashCode()

        override fun toString(): String = "allOf$rules"
    }

    /** Holds when any of [rules] does; never when empty. */
    class AnyOf(rules: List<AccessRule>) : AccessRule {
        val rules: List<AccessRule> = rules.toList()

        override fun equals(other: Any?): Boolean =
            this === other || other is AnyOf && rules == other.rules

        override fun hashCode(): Int = rules.hashCode()

        override fun toString(): String = "anyOf$rules"
    }
}

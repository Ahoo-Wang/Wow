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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller

/**
 * Who may read and who may change the aggregates whose state is [S]: for a caller, a predicate over their access
 * attributes ([AccessPredicate]) to [read] them and one to [write] them. A service declares one per aggregate whose
 * state declares access attributes (`@Access`), as a bean; [aggregate] names the aggregate when several share the
 * state type, null otherwise. Build one with [accessPolicy].
 *
 * A policy replaces the default rule ([ScopeAccess]) for its aggregate: the caller's owner and space are compared
 * only where the policy compares them, so a policy that keeps the aggregates to their owner and space says so
 * ([AccessScope.ownerAndSpace]).
 *
 * It decides neither way ([AccessPredicate.Unknown]) by a role of a caller whose roles are not known
 * ([Caller.rolesKnown]): a rule's `callerHasRole` alone, so the rest of the rule still decides, and a closure as a whole,
 * as soon as it asks for the caller's roles, since its code may have used the answer anywhere.
 */
class AccessPolicy<S : Any> @InternalWowApi constructor(
    val stateType: Class<S>,
    val aggregate: AggregateType?,
    private val read: AccessScope<S>.(Caller) -> AccessPredicate,
    private val write: AccessScope<S>.(Caller) -> AccessPredicate,
    /** The declarative read rule IR when `read(AccessRule)` was used, or null when a Kotlin closure was used. */
    val readRule: AccessRule? = null,
    /** The access attributes the policy's rules compare, by name: [readRule] holds their names, not their classes. */
    @property:InternalWowApi
    val attributes: Map<String, AccessAttribute<S, *>> = emptyMap(),
    /** Whether [write] evaluates an [AccessRule], which reads the caller's roles as a rule does, not as a closure. */
    private val writeIsRule: Boolean = false,
) {
    private val readIsRule: Boolean = readRule != null

    private val scopes = Ownership.entries.associateWith { AccessScope<S>(it) }

    /** What [caller] may read of the aggregates, whose [ownership] is the aggregate's ([AccessScope.ownerAndSpace]). */
    fun read(caller: Caller, ownership: Ownership): AccessPredicate =
        if (readIsRule) scopes.getValue(ownership).read(caller) else decide(read, caller, ownership)

    /** What [caller] may change of the aggregates, whose [ownership] is the aggregate's ([AccessScope.ownerAndSpace]). */
    fun write(caller: Caller, ownership: Ownership): AccessPredicate =
        if (writeIsRule) scopes.getValue(ownership).write(caller) else decide(write, caller, ownership)

    /** What the closure [predicate] decides for [caller]: [AccessPredicate.Unknown] when it asks for unknown roles. */
    private fun decide(
        predicate: AccessScope<S>.(Caller) -> AccessPredicate,
        caller: Caller,
        ownership: Ownership,
    ): AccessPredicate {
        val scope = scopes.getValue(ownership)
        if (caller.rolesKnown) return scope.predicate(caller)
        val raw = (caller.attributes as? UnknownRolesAttributes)?.known ?: caller.attributes
        val attributes = UnknownRolesAttributes(raw)
        val guarded = caller.copyWith(attributes = attributes).also { attributes.guarding = true }
        val result = try {
            scope.predicate(guarded)
        } catch (_: UnknownRolesException) {
            return AccessPredicate.Unknown
        }
        return if (attributes.asked) AccessPredicate.Unknown else result
    }

    override fun toString(): String = "AccessPolicy(stateType=${stateType.name}, aggregate=$aggregate)"
}

/** Leaves a policy's closure that asked for the roles of a caller whose roles are not known ([Caller.rolesKnown]). */
private class UnknownRolesException : RuntimeException("The caller's roles are not known.") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The attributes of a caller whose roles are not known, as a policy's closure reads them: [known], each as it is, but
 * whatever would tell that the caller has no [Caller.ROLES] (a lookup of it, and any listing or count of them all)
 * latches [asked] and throws [UnknownRolesException] so even a closure that swallows exceptions still yields
 * [AccessPredicate.Unknown].
 */
private class UnknownRolesAttributes(
    val known: Map<String, List<String>>,
) : AbstractMap<String, List<String>>() {
    /** Off while the guarded caller is built, whose own check reads its roles. */
    @Volatile
    var guarding: Boolean = false

    /** Latched as soon as guarded code reads or enumerates the caller's unknown roles. */
    @Volatile
    var asked: Boolean = false
        private set

    override val entries: Set<Map.Entry<String, List<String>>>
        get() = if (guarding) unknown() else known.entries

    override val keys: Set<String> = object : AbstractSet<String>() {
        override val size: Int get() = entries.size

        override fun contains(element: String): Boolean = containsKey(element)

        override fun iterator(): Iterator<String> = entries.map { it.key }.iterator()

        // A closure may log its caller, whose text names its attributes.
        override fun toString(): String = known.keys.toString()
    }

    override fun get(key: String): List<String>? =
        if (guarding && key == Caller.ROLES) unknown() else known[key]

    override fun containsKey(key: String): Boolean = get(key) != null

    private fun unknown(): Nothing {
        asked = true
        throw UnknownRolesException()
    }
}

/**
 * The access policy of the aggregates whose state is [S], from [block]: it gives [AccessPolicyBuilder.read] and
 * [AccessPolicyBuilder.write], or [AccessPolicyBuilder.readWrite] for one predicate of both. [aggregate] names the
 * aggregate when several share the state type.
 *
 * ```kotlin
 * @Bean
 * fun documentAccess(): AccessPolicy<DocumentState> = accessPolicy {
 *     read { caller ->
 *         anyOf(
 *             DocumentStateAccess.DEPARTMENT isIn caller.claims("departments"),
 *             DocumentStateAccess.SHARED_WITH contains caller.subject,
 *             DocumentStateAccess.ORG startsWith caller.claim("org"), // Such as "/acme/sales/".
 *             allowIf(caller.hasRole("auditor")),
 *         )
 *     }
 *     write { caller -> DocumentStateAccess.DEPARTMENT isIn caller.claims("departments") }
 * }
 * ```
 */
inline fun <reified S : Any> accessPolicy(
    aggregate: AggregateType? = null,
    noinline block: AccessPolicyBuilder<S>.() -> Unit,
): AccessPolicy<S> = accessPolicy(S::class.java, aggregate, block)

/** The access policy of the aggregates whose state is [stateType], as the reified [accessPolicy] builds it. */
fun <S : Any> accessPolicy(
    stateType: Class<S>,
    aggregate: AggregateType? = null,
    block: AccessPolicyBuilder<S>.() -> Unit,
): AccessPolicy<S> = AccessPolicyBuilder(stateType, aggregate).apply(block).build()

/**
 * Builds an [AccessPolicy]. Nothing is granted by omission: a policy gives what may be read and what may be changed,
 * [read] and [write], or [readWrite] for both at once; one without a write predicate is refused, and
 * `write { denyAll() }` makes a read-only aggregate explicit.
 */
class AccessPolicyBuilder<S : Any> internal constructor(
    private val stateType: Class<S>,
    private val aggregate: AggregateType?,
) {
    private var read: (AccessScope<S>.(Caller) -> AccessPredicate)? = null
    private var write: (AccessScope<S>.(Caller) -> AccessPredicate)? = null
    private var readRule: AccessRule? = null
    private var writeRule: AccessRule? = null
    private val registeredAttributes: MutableMap<String, AccessAttribute<S, *>> = LinkedHashMap()

    /** What a caller may read of the aggregates. */
    fun read(predicate: AccessScope<S>.(Caller) -> AccessPredicate) {
        require(read == null && readRule == null) {
            "The access policy of ${stateType.name} gives two read predicates."
        }
        read = predicate
    }

    /** What a caller may read of the aggregates, as a declarative [AccessRule] IR. */
    fun read(rule: AccessRule) {
        require(read == null && readRule == null) {
            "The access policy of ${stateType.name} gives two read predicates."
        }
        readRule = rule
    }

    /** What a caller may change of the aggregates; `write { denyAll() }` or `write(denyAll())` for none. */
    fun write(predicate: AccessScope<S>.(Caller) -> AccessPredicate) {
        require(write == null && writeRule == null) {
            "The access policy of ${stateType.name} gives two write predicates."
        }
        write = predicate
    }

    /** What a caller may change of the aggregates, as a declarative [AccessRule] IR; `write(denyAll())` for none. */
    fun write(rule: AccessRule) {
        require(write == null && writeRule == null) {
            "The access policy of ${stateType.name} gives two write predicates."
        }
        writeRule = rule
    }

    /** What a caller may read and change of the aggregates alike. */
    fun readWrite(predicate: AccessScope<S>.(Caller) -> AccessPredicate) {
        read(predicate)
        write(predicate)
    }

    /** What a caller may read and change of the aggregates alike, as a declarative [AccessRule] IR. */
    fun readWrite(rule: AccessRule) {
        read(rule)
        write(rule)
    }

    /** The first value of the caller's claim [name] (`caller.claim(name)`). */
    fun callerClaim(name: String): AccessValue.Single = AccessValue.CallerClaim(name)

    /** The values of the caller's claim [name] (`caller.claims(name)`). */
    fun callerClaims(name: String): AccessValue.Multiple = AccessValue.CallerClaims(name)

    /** The caller's subject (`caller.subject`). */
    fun callerSubject(): AccessValue.Single = AccessValue.CallerSubject

    /** The caller's tenant (`caller.tenantId`). */
    fun callerTenant(): AccessValue.Single = AccessValue.CallerTenant

    /** The owner of the caller's scope (`caller.scope.ownerId`). */
    fun callerOwner(): AccessValue.Single = AccessValue.CallerOwner

    /** The space of the caller's scope (`caller.scope.spaceId`). */
    fun callerSpace(): AccessValue.Single = AccessValue.CallerSpace

    /** The caller's application (`caller.app`). */
    fun callerApp(): AccessValue.Single = AccessValue.CallerApp

    /** Every aggregate when the caller holds [role] (`caller.hasRole(role)`), none otherwise. */
    fun callerHasRole(role: String): AccessRule = AccessRule.HasRole(role)

    /** The attribute's value equals [value] (a caller value). */
    infix fun AccessAttribute.Single<S, String>.eq(value: AccessValue.Single): AccessRule =
        compareRule(this, AccessOperator.EQUAL, value)

    /** The attribute's value equals the literal [value]. */
    infix fun <V : Any> AccessAttribute.Single<S, V>.eq(value: V): AccessRule =
        compareRule(this, AccessOperator.EQUAL, AccessValue.Literal(toRuleScalar(value)))

    /** The attribute's value is one of [values] (a caller multi-value). */
    infix fun AccessAttribute.Single<S, String>.isIn(values: AccessValue.Multiple): AccessRule =
        compareRule(this, AccessOperator.IN, values)

    /** The attribute's value is one of the literal [values]. */
    infix fun <V : Any> AccessAttribute.Single<S, V>.isIn(values: Collection<V>): AccessRule =
        compareRule(this, AccessOperator.IN, AccessValue.Literals(values.map(::toRuleScalar).distinct()))

    /**
     * The attribute's string value starts with [prefix] (a caller value): a level of a materialized path, say. Text is
     * compared, so end both the path and the claim with the separator (`/acme/sales/`).
     */
    infix fun AccessAttribute.Single<S, String>.startsWith(prefix: AccessValue.Single): AccessRule =
        compareRule(this, AccessOperator.STARTS_WITH, prefix)

    /**
     * The attribute's string value starts with the literal [prefix]. Text is compared, so end both a path and its
     * prefix with the separator (`/acme/sales/`).
     */
    infix fun AccessAttribute.Single<S, String>.startsWith(prefix: String): AccessRule =
        compareRule(this, AccessOperator.STARTS_WITH, AccessValue.Literal(prefix))

    /** The aggregate has no value of the attribute. */
    fun AccessAttribute.Single<S, *>.isNull(): AccessRule =
        compareRule(this, AccessOperator.IS_NULL, null)

    /** The attribute's values contain [value] (a caller value). */
    infix fun AccessAttribute.Multiple<S, String>.contains(value: AccessValue.Single): AccessRule =
        compareRule(this, AccessOperator.CONTAINS, value)

    /** The attribute's values contain the literal [value]. */
    infix fun <V : Any> AccessAttribute.Multiple<S, V>.contains(value: V): AccessRule =
        compareRule(this, AccessOperator.CONTAINS, AccessValue.Literal(toRuleScalar(value)))

    /** The attribute's values contain any of [values] (a caller multi-value). */
    infix fun AccessAttribute.Multiple<S, String>.containsAny(values: AccessValue.Multiple): AccessRule =
        compareRule(this, AccessOperator.CONTAINS_ANY, values)

    /** The attribute's values contain any of the literal [values]. */
    infix fun <V : Any> AccessAttribute.Multiple<S, V>.containsAny(values: Collection<V>): AccessRule =
        compareRule(this, AccessOperator.CONTAINS_ANY, AccessValue.Literals(values.map(::toRuleScalar).distinct()))

    /** The attribute holds no value. */
    fun AccessAttribute.Multiple<S, *>.isEmpty(): AccessRule =
        compareRule(this, AccessOperator.IS_EMPTY, null)

    /** Each of [rules] holds; always when none is given. */
    fun allOf(vararg rules: AccessRule): AccessRule = AccessRule.AllOf(rules.toList())

    /** One of [rules] holds; never when none is given. */
    fun anyOf(vararg rules: AccessRule): AccessRule = AccessRule.AnyOf(rules.toList())

    /** [rule] does not hold, of a present value: an absent value grants neither way. */
    fun not(rule: AccessRule): AccessRule = AccessRule.Not(rule)

    /** Every aggregate: public data, said explicitly. */
    fun allowAll(): AccessRule = AccessRule.Allow

    /** No aggregate: `write(denyAll())` for one no caller changes. */
    fun denyAll(): AccessRule = AccessRule.Deny

    /** The default rule ([ScopeAccess]): the caller's owner and space, narrowed by the aggregate's ownership. */
    fun ownerAndSpace(): AccessRule = AccessRule.OwnerAndSpace

    private fun compareRule(
        attribute: AccessAttribute<S, *>,
        operator: AccessOperator,
        value: AccessValue?,
    ): AccessRule {
        registeredAttributes[attribute.name] = attribute
        return AccessRule.Comparison(attribute.name, accessValueTypeOf(attribute.type), operator, value)
    }

    internal fun build(): AccessPolicy<S> {
        val attributes = registeredAttributes.toMap()
        val readRule = this.readRule
        val writeRule = this.writeRule
        val readPredicate: AccessScope<S>.(Caller) -> AccessPredicate = if (readRule != null) {
            { caller -> evaluateAccessRule(readRule, caller, ownership, attributes) }
        } else {
            requireNotNull(read) {
                "The access policy of ${stateType.name} gives no read predicate: give read { … }, read(…), or " +
                    "readWrite { … } for one predicate of reading and changing."
            }
        }
        val writePredicate: AccessScope<S>.(Caller) -> AccessPredicate = if (writeRule != null) {
            { caller -> evaluateAccessRule(writeRule, caller, ownership, attributes) }
        } else {
            requireNotNull(write) {
                "The access policy of ${stateType.name} gives no write predicate: nothing is granted by omission. " +
                    "Give write { … }, write(…), readWrite { … } for one predicate of reading and changing, or " +
                    "write { denyAll() } for an aggregate no caller changes."
            }
        }
        return AccessPolicy(
            stateType,
            aggregate,
            readPredicate,
            writePredicate,
            readRule,
            attributes,
            writeIsRule = writeRule != null,
        )
    }
}

/**
 * What an access policy's predicates are written with, for the aggregates whose state is [S]: comparisons of their
 * access attributes (`<State>Access`, typed by [S]) with the caller's claims, and logic. A comparison with a claim the
 * caller does not hold, a null or no values, denies ([AccessPredicate.Unknown]), as does one of a value the aggregate
 * does not have. A node builds it for the aggregate the policy governs, of that aggregate's [ownership].
 */
class AccessScope<S : Any> internal constructor(internal val ownership: Ownership) {
    /** The attribute's value is [value]. */
    infix fun <V : Any> AccessAttribute.Single<S, V>.eq(value: V?): AccessPredicate =
        compare(this, AccessOperator.EQUAL, listOfNotNull(value))

    /** The attribute's value is one of [values]. */
    infix fun <V : Any> AccessAttribute.Single<S, V>.isIn(values: Collection<V>): AccessPredicate =
        compare(this, AccessOperator.IN, values.distinct())

    /**
     * The attribute's value, a string, starts with [prefix]: a level of a materialized path, say. Text is compared, so
     * end both the path and the claim with the separator (`/acme/sales/`).
     */
    infix fun AccessAttribute.Single<S, String>.startsWith(prefix: String?): AccessPredicate =
        compare(this, AccessOperator.STARTS_WITH, listOfNotNull(prefix))

    /** The aggregate has no value of the attribute. */
    fun AccessAttribute.Single<S, *>.isNull(): AccessPredicate =
        AccessPredicate.Comparison(this, AccessOperator.IS_NULL)

    /** The attribute's values hold [value]. */
    infix fun <V : Any> AccessAttribute.Multiple<S, V>.contains(value: V?): AccessPredicate =
        compare(this, AccessOperator.CONTAINS, listOfNotNull(value))

    /** The attribute's values hold one of [values]. */
    infix fun <V : Any> AccessAttribute.Multiple<S, V>.containsAny(values: Collection<V>): AccessPredicate =
        compare(this, AccessOperator.CONTAINS_ANY, values.distinct())

    /** The attribute holds no value. */
    fun AccessAttribute.Multiple<S, *>.isEmpty(): AccessPredicate =
        AccessPredicate.Comparison(this, AccessOperator.IS_EMPTY)

    /** Each of [predicates] holds; always when none is given. */
    fun allOf(vararg predicates: AccessPredicate): AccessPredicate = AccessPredicate.AllOf(predicates.toList())

    /** One of [predicates] holds; never when none is given. */
    fun anyOf(vararg predicates: AccessPredicate): AccessPredicate = AccessPredicate.AnyOf(predicates.toList())

    /** [predicate] does not hold, of a value the aggregate has: an absent value grants neither way. */
    fun not(predicate: AccessPredicate): AccessPredicate = AccessPredicate.Not(predicate)

    /** Every aggregate when [condition] holds, none otherwise: a condition on the caller alone, such as a role. */
    fun allowIf(condition: Boolean): AccessPredicate =
        if (condition) AccessPredicate.Allowed else AccessPredicate.Denied

    /** Every aggregate: public data, said explicitly. */
    fun allowAll(): AccessPredicate = AccessPredicate.Allowed

    /** No aggregate: `write { denyAll() }` for one no caller changes. */
    fun denyAll(): AccessPredicate = AccessPredicate.Denied

    /** The first value of the caller's claim [name] that is not blank, or null when the caller holds none. */
    fun Caller.claim(name: String): String? = claimsOf(this, name).firstOrNull()

    /** The values of the caller's claim [name], a blank one left out: none when the caller does not hold it. */
    fun Caller.claims(name: String): List<String> = claimsOf(this, name)

    /**
     * The default rule of [caller] ([ScopeAccess]): the aggregates whose owner is the owner of the scope the caller acts
     * in and whose space is its space, where the scope names one. A caller without an owner reaches every owner's only
     * when it reaches the whole tenant ([Caller.tenantLevel]), else those that record none; an aggregate of its tenant
     * ([Ownership.TENANT]) records no owner, so only the space is compared. A policy replaces the default rule for its
     * aggregate, so one that keeps the aggregates to their owner and space combines its own attributes with this:
     * `allOf(DocumentStateAccess.APP eq caller.app, ownerAndSpace(caller))`.
     */
    fun ownerAndSpace(caller: Caller): AccessPredicate = ScopeAccess.of(caller, ownership)

    private fun compare(attribute: AccessAttribute<*, *>, operator: AccessOperator, values: List<Any>): AccessPredicate =
        if (values.isEmpty()) AccessPredicate.Unknown else AccessPredicate.Comparison(attribute, operator, values)
}

/**
 * The aggregate each of [policies] governs, as a node resolves them once, for its reads and its commands alike: the
 * one it names, else the one of [aggregatesOf] its state type among the node's aggregates ([hosted]). It refuses,
 * naming the policy or the aggregate:
 *
 * - a policy whose state is no aggregate's of the node (when [strict], a node hosting every context of the
 *   service; otherwise such a policy is an aggregate's another node hosts, and is left out), or the state of
 *   several without naming one, or naming an aggregate whose state it is not;
 * - two policies of one aggregate;
 * - an aggregate of [declaring], one of the node that declares access attributes (with their names), without a
 *   policy: nothing is granted by omission.
 */
@InternalWowApi
fun resolveAccessPolicies(
    policies: List<AccessPolicy<*>>,
    hosted: Set<AggregateType>,
    aggregatesOf: (Class<*>) -> List<AggregateType>,
    declaring: Map<AggregateType, List<String>>,
    strict: Boolean = true,
): Map<AggregateType, AccessPolicy<*>> {
    val resolved = policies.mapNotNull { policy ->
        aggregateOf(policy, aggregatesOf(policy.stateType).filter(hosted::contains), strict)?.let { it to policy }
    }
    resolved.groupBy({ it.first }, { it.second }).forEach { (type, given) ->
        check(given.size == 1) { "The aggregate $type has ${given.size} access policies: $given." }
    }
    val byType = resolved.toMap()
    val ungoverned = declaring.filter { (type, names) -> names.isNotEmpty() && type !in byType }
    check(ungoverned.isEmpty()) {
        ungoverned.entries.joinToString("; ", postfix = ".") { (type, names) -> ungovernedAccess(type, names) }
    }
    return byType
}

/**
 * Why the aggregate [type], which declares the access attributes [names], is refused without an access policy, as
 * [resolveAccessPolicies] refuses it: nothing is granted by omission.
 */
@InternalWowApi
fun ungovernedAccess(type: AggregateType, names: List<String>): String =
    "The aggregate $type declares the access attributes $names, but no access policy is given for it: declare an " +
        "AccessPolicy bean of its state (accessPolicy { read { … }; write { … } }), since nothing is granted by " +
        "omission"

/** The aggregate [policy] is of among [candidates], those of the node whose state is its state type. */
private fun aggregateOf(policy: AccessPolicy<*>, candidates: List<AggregateType>, strict: Boolean): AggregateType? {
    val named = policy.aggregate
    if (named != null) {
        check(named in candidates || !strict && candidates.isEmpty()) {
            "The access policy $policy names $named, which is not an aggregate of this node whose state is " +
                "${policy.stateType.name}: its aggregates of that state are $candidates."
        }
        return named.takeIf { it in candidates }
    }
    check(candidates.size <= 1) {
        "The access policy $policy is of the state of several aggregates, $candidates: name the one it " +
            "governs with accessPolicy(aggregate = …)."
    }
    check(candidates.isNotEmpty() || !strict) {
        "The access policy $policy is of no aggregate of this node: no aggregate's state is " +
            "${policy.stateType.name}."
    }
    return candidates.singleOrNull()
}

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

package me.ahoo.wow.api.caller

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko

/**
 * Who sends a command or runs a query, as the edge authenticated it: the facts admission takes a
 * command's identity from (identity comes from the principal, never from the path or the body), and the
 * facts an access policy ([me.ahoo.wow.api.access.AccessPolicy]) compares and a read authorizer (`ReadAuthorizer`)
 * decides by. Commands and queries share it: the edge resolves one per request.
 *
 * - [tenantId] is the caller's tenant; a principal without one is in [DEFAULT_TENANT]. A platform role
 *   ([PlatformRoles]) counts only for a caller of [PLATFORM_TENANT].
 * - [scope] is the caller's owner and space: the scope it acts in.
 * - [subject] is the principal's opaque id, for authorizers, logs and the [Operator] of what it commits; null for an
 *   anonymous caller.
 * - [crossScope] says two things of the caller: it may name any other tenant or scope in the `Wow-Scope` header, and
 *   it reaches every tenant where a route reads reach (an operator's routes: the parked entries, the subscriptions).
 *   A target the service reserves (the view store's owner `(shared)`, `TenantPolicy.reservedTargets`) is named by any
 *   caller without it, and gives neither: no reach, and no other target (#7333).
 * - [attributes] are further facts about the principal (its policies and claims; never `"roles"`, which lives on
 *   [roles] alone) that an authorizer, a read authorizer (`ReadAuthorizer`) or an access policy
 *   ([me.ahoo.wow.api.access.AccessPolicy]) may read. They live only as long as the request: none of them is written
 *   into a fact, but for the standard attribute [APP], the calling application, which the edge records as the
 *   command's request fact [me.ahoo.wow.api.decide.RequestFacts.APP_ID].
 * - [service] says the caller is a service identity: another service of the system, which names itself on the
 *   internal port that only the platform's own services reach, calling for a saga of its own; the public routes refuse
 *   a caller their resolver returns as one. Only such a caller may assert the root command a call
 *   acts for (its tenant, scope, operator and causation, the `Wow-Call` header); the edge refuses that header from
 *   any other caller. A service identity has a [subject].
 * - [tenantLevel] says the caller reaches the whole tenant it acts in, each action still authorized: a member of staff,
 *   say, who ships every buyer's orders. Its resolver states it, and nothing infers it: a caller with neither an owner
 *   nor this statement reaches only the aggregates that record no owner and those that belong to their tenant
 *   ([me.ahoo.wow.api.access.ScopeAccess]). An owner rules it out, one that `Wow-Scope` names included. A [service]
 *   acting as itself, and a [crossScope] caller acting without an owner, reach the whole tenant without it.
 * - [roles] are the principal's roles as the edge authenticated them (empty when it authenticated none), or `null`
 *   when the caller was rebuilt from facts that carry no roles (a service's call for a caller's request via `Wow-Call`,
 *   a command's [me.ahoo.wow.api.decide.Command.recordedCaller], or a wire record that omits `roles`). When `null`,
 *   [hasRole] answers `null`, and an access policy that checks a role decides neither way
 *   ([me.ahoo.wow.api.access.AccessPredicate.Unknown]), so neither "has the role" nor "has it not" grants.
 *
 * A caller is the runtime's view of one request; the [Operator] is what a commit records of it ([toOperator]).
 *
 * Fields may be added: construct a fresh caller with [of] and derive one from an existing caller with [toBuilder] so
 * untouched fields ([roles] — `null` included — [tenantLevel], [crossScope], [attributes], and any field added later)
 * are preserved; the constructor is internal to Wow.
 */
@Poko
class Caller private constructor(
    val tenantId: String,
    val scope: Scope,
    val subject: String?,
    val crossScope: Boolean,
    val attributes: Map<String, List<String>>,
    val service: Boolean,
    val tenantLevel: Boolean,
    /**
     * The caller's roles, or `null` when its roles are not known. Wow's resolvers set it, the development callers from
     * the `Wow-Roles` header and CoSec's from the principal's roles in the request's scope, and an application's own
     * resolver passes the roles it authenticated to [of]. A role is the identity system's name; Wow gives none a
     * meaning.
     */
    val roles: List<String>?,
) {
    @InternalWowApi
    constructor(
        tenantId: String = DEFAULT_TENANT,
        scope: Scope = Scope.NONE,
        subject: String? = null,
        crossScope: Boolean = false,
        attributes: Map<String, List<String>> = emptyMap(),
        service: Boolean = false,
        tenantLevel: Boolean = false,
        roles: Collection<String>? = emptyList(),
    ) : this(
        tenantId = tenantId,
        scope = scope,
        subject = subject,
        crossScope = crossScope,
        attributes = copyAttributes(attributes),
        service = service,
        tenantLevel = tenantLevel,
        roles = roles?.toList(),
    )

    init {
        require(tenantId.isNotBlank()) { "A caller's tenant is not blank." }
        require(subject == null || subject.isNotBlank()) { "A caller's subject, when present, is not blank." }
        require(!service || subject != null) { "A service identity names its subject." }
        require(!tenantLevel || scope.ownerId == null) {
            "A tenant-level caller has no owner; this one is owned by ${scope.ownerId}."
        }
        require(ROLES_ATTRIBUTE !in attributes) {
            "A caller's roles are given by roles, not by the attribute $ROLES_ATTRIBUTE."
        }
    }

    /**
     * Whether this caller, acting in [acting], reaches every aggregate of the tenant it acts in, whoever owns it: it acts
     * without an owner, and either its resolver states so ([tenantLevel]), or it is a [service] acting as itself or may
     * act across scopes ([crossScope]). The one decision of it, which the default rule
     * ([me.ahoo.wow.api.access.ScopeAccess]) and all that decides beside it ask.
     */
    @InternalWowApi
    fun reachesWholeTenant(acting: Scope = scope): Boolean =
        acting.ownerId == null && (tenantLevel || service || crossScope)

    /**
     * The operator a command of this caller records: its [subject] as the id and its own [tenantId];
     * [actedElsewhere] when the command acts in another tenant or scope than the caller's own, through `Wow-Scope`.
     * Null for an anonymous caller.
     */
    fun toOperator(actedElsewhere: Boolean = false): Operator? =
        subject?.let { Operator(it, tenantId, actedElsewhere) }

    /**
     * The application the caller calls from: the first value of its [APP] attribute, which only its
     * resolver sets, from what it authenticated (CoSec's resolver: the application CoSec authorized the request in);
     * null when it has none. Access policies ([me.ahoo.wow.api.access.AccessPolicy]) and read authorizers
     * (`ReadAuthorizer`) read it here, and a command records it as its request fact
     * [me.ahoo.wow.api.decide.RequestFacts.APP_ID].
     */
    val app: String? get() = attributes[APP]?.firstOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Whether the caller holds [role] among its [roles], or `null` when its roles are not known ([roles] is `null`).
     *
     * | Answer | Meaning |
     * | --- | --- |
     * | `true` | The caller's roles are known and include [role] (`caller.hasRole(role) == true`). |
     * | `false` | The caller's roles are known and do not include [role] (`caller.hasRole(role) == false`). |
     * | `null` | The caller's roles are unknown; neither a positive nor a negated role check grants access. |
     *
     * In an [me.ahoo.wow.api.access.AccessPolicy] closure, pass `caller.hasRole(role)` directly to
     * `allowIf(caller.hasRole(role))` and negate with `not(allowIf(caller.hasRole(role)))` or
     * `allowIf(caller.hasRole(role)?.not())` (or use declarative `callerHasRole(role)` / `not(callerHasRole(role))`).
     * Do not collapse `hasRole(role)` with `== true` or `?: false` before negating or in a negative `if (...) denyAll()
     * else ...` branch, because `null == true` evaluates to `false` and drops the unknown state; an imperative check
     * that grants when a role is absent must require `caller.hasRole(role) == false`.
     */
    fun hasRole(role: String): Boolean? = roles?.contains(role)

    /**
     * The kind of credential that authenticated the caller: the single value of its [CREDENTIAL_KIND] attribute, which
     * only its resolver sets from what it authenticated; null when the resolver did not state one or the attribute is
     * unrecognized. Selects lookup or visibility rules (such as skipping per-person member narrowing for a
     * [CredentialKind.WORKLOAD] caller), and never grants access by itself.
     */
    val credentialKind: CredentialKind?
        get() = attributes[CREDENTIAL_KIND]?.singleOrNull()?.let(CredentialKind::of)

    /**
     * A [Builder] initialized from this caller, to derive a caller changing only the named fields while keeping the
     * rest ([roles] — including `null` — [tenantLevel], [crossScope], [attributes], and any field added later).
     */
    fun toBuilder(): Builder = Builder(this)

    /**
     * Builds a [Caller] derived from an existing one ([toBuilder]), keeping every field not explicitly changed.
     * Setting a [scope] that names an owner clears [tenantLevel], which an owner rules out; setting [tenantLevel] to
     * `true` afterwards on an owned scope still fails in [build].
     */
    class Builder internal constructor(private val origin: Caller) {
        private var tenantId: String = origin.tenantId
        private var scope: Scope = origin.scope
        private var subject: String? = origin.subject
        private var crossScope: Boolean = origin.crossScope
        private var attributes: Map<String, List<String>> = origin.attributes
        private var service: Boolean = origin.service
        private var tenantLevel: Boolean = origin.tenantLevel
        private var roles: Collection<String>? = origin.roles

        fun tenantId(tenantId: String): Builder = apply { this.tenantId = tenantId }

        fun scope(scope: Scope): Builder = apply {
            this.scope = scope
            if (scope.ownerId != null) {
                this.tenantLevel = false
            }
        }

        fun subject(subject: String?): Builder = apply { this.subject = subject }

        fun crossScope(crossScope: Boolean): Builder = apply { this.crossScope = crossScope }

        fun attributes(attributes: Map<String, List<String>>): Builder = apply { this.attributes = attributes }

        fun service(service: Boolean): Builder = apply { this.service = service }

        fun tenantLevel(tenantLevel: Boolean): Builder = apply { this.tenantLevel = tenantLevel }

        fun roles(roles: Collection<String>?): Builder = apply { this.roles = roles }

        fun build(): Caller = origin.copyWith(
            tenantId = tenantId,
            scope = scope,
            subject = subject,
            crossScope = crossScope,
            attributes = attributes,
            service = service,
            tenantLevel = tenantLevel,
            roles = roles,
        )
    }

    /**
     * This Caller with the given fields replaced: Wow's own copy, left out of the ABI. A [scope] that names an owner
     * drops the statement [tenantLevel], which an owner rules out.
     */
    @InternalWowApi
    fun copyWith(
        tenantId: String = this.tenantId,
        scope: Scope = this.scope,
        subject: String? = this.subject,
        crossScope: Boolean = this.crossScope,
        attributes: Map<String, List<String>> = this.attributes,
        service: Boolean = this.service,
        tenantLevel: Boolean = this.tenantLevel && scope.ownerId == null,
        roles: Collection<String>? = this.roles,
    ): Caller = Caller(
        tenantId = tenantId,
        scope = scope,
        subject = subject,
        crossScope = crossScope,
        attributes = if (attributes === this.attributes) this.attributes else copyAttributes(attributes),
        service = service,
        tenantLevel = tenantLevel,
        roles = if (roles === this.roles) this.roles else roles?.toList(),
    )

    // The attributes by their names and roles by their count alone: their values are the principal's roles and claims.
    override fun toString(): String =
        "Caller(tenantId=$tenantId, scope=$scope, subject=$subject, crossScope=$crossScope, " +
            "attributes=${attributes.keys}, service=$service, tenantLevel=$tenantLevel, roles=${roles?.size})"

    companion object {
        /** The tenant of a principal that has none. */
        const val DEFAULT_TENANT: String = "(0)"

        /**
         * The platform's own tenant, reserved for the platform's callers, as CoSec reserves it: a platform role
         * ([PlatformRoles]) counts only for a caller of this tenant, and a type fixed to it takes commands only from
         * callers of this tenant and from the service's own code (#7346). It is not [DEFAULT_TENANT].
         */
        const val PLATFORM_TENANT: String = "(platform)"

        /** The standard attribute naming the caller's [app]. */
        const val APP: String = "app"

        /** The standard attribute naming the caller's [credentialKind]. */
        const val CREDENTIAL_KIND: String = "credentialKind"

        internal const val ROLES_ATTRIBUTE: String = "roles"

        private fun copyAttributes(attributes: Map<String, List<String>>): Map<String, List<String>> =
            if (attributes.isEmpty()) emptyMap() else attributes.mapValues { (_, values) -> values.toList() }

        /** An unauthenticated caller: the default tenant, no scope, no subject. */
        @JvmField
        val ANONYMOUS: Caller = Caller()

        /** The subject of a service identity: [SERVICE_SUBJECT_PREFIX] and the service's name. */
        const val SERVICE_SUBJECT_PREFIX: String = "service:"

        /**
         * The subject prefixes the framework reserves for its own (#7364): [SERVICE_SUBJECT_PREFIX], a service identity,
         * and [Operator.SYSTEM_PREFIX], a framework component that issues a command on its own. A caller of a request
         * that is not a service identity may not take one, in any letter case ([reservedSubjectRefusal]).
         */
        @JvmField
        val RESERVED_SUBJECT_PREFIXES: List<String> = listOf(SERVICE_SUBJECT_PREFIX, Operator.SYSTEM_PREFIX)

        /**
         * Why [caller] may not make a request, or null when it may: a caller that is not a [service] identity whose
         * [subject] starts with one of [RESERVED_SUBJECT_PREFIXES], compared without regard to ASCII letter case
         * (`System:x` and `SERVICE:x` are refused too). The one decision of it, which the edge (`Authenticator`) and
         * admission (`CallerAdmission.admit`) both ask.
         *
         * The refusal is wider than the trust on purpose: what reads a prefix as proof (a peer read's root taken for a
         * service's own, `PeerRoots`) compares it exactly, so everything it would trust is refused here, and a subject
         * that only looks reserved to a reader of a log is refused too.
         */
        @InternalWowApi
        @JvmStatic
        fun reservedSubjectRefusal(caller: Caller): String? {
            val subject = caller.subject?.takeUnless { caller.service } ?: return null
            val prefix = reservedPrefixOf(subject) ?: return null
            return "The caller's subject $subject starts with $prefix, which the framework reserves for its own " +
                "(a service identity, or a component of its own): a caller of a request may not take it."
        }

        /**
         * The prefix of [RESERVED_SUBJECT_PREFIXES] [subject] starts with, ASCII letters compared without regard to
         * case, or null when it starts with none: the one predicate of a reserved subject, which
         * [reservedSubjectRefusal] and a command's recorded caller ([me.ahoo.wow.api.decide.Command.recordedCaller])
         * both ask.
         */
        @InternalWowApi
        @JvmStatic
        fun reservedPrefixOf(subject: String): String? =
            RESERVED_SUBJECT_PREFIXES.firstOrNull { subject.startsWithIgnoringAsciiCase(it) }

        /** Whether this starts with [prefix], ASCII letters compared without regard to case. */
        private fun String.startsWithIgnoringAsciiCase(prefix: String): Boolean =
            length >= prefix.length && prefix.indices.all { asciiLower(this[it]) == asciiLower(prefix[it]) }

        private fun asciiLower(char: Char): Char = if (char in 'A'..'Z') char + ('a' - 'A') else char

        /**
         * The [service] identity of the service named [name] in [tenantId]: what a service calls and reads another
         * service as for a commit of its own (a saga's call, a subscription handler's read of a peer), and what that
         * peer resolves from the service's name on its internal port.
         */
        @JvmStatic
        @JvmOverloads
        fun ofService(name: String, tenantId: String = DEFAULT_TENANT): Caller =
            Caller(tenantId = tenantId, subject = SERVICE_SUBJECT_PREFIX + name, service = true)

        /**
         * The caller [id] of [tenantId] that owns what it acts on: its [subject] and the owner of its [scope], as a
         * principal signed in as an owner is resolved (`Caller.owner("alice")`). It has no attributes: one an
         * authorizer reads is given with [of].
         */
        @JvmStatic
        @JvmOverloads
        fun owner(id: String, tenantId: String = DEFAULT_TENANT): Caller =
            Caller(tenantId, Scope(ownerId = id), subject = id)

        /**
         * A Caller of the given fields; parameters added later come last, with a default. [roles] are the principal's
         * roles (`Caller.of(subject = "e1", roles = listOf("editor"))`), or `null` for a caller rebuilt from facts that
         * carry no roles; `"roles"` is never given in [attributes]. [credentialKind] is its [CREDENTIAL_KIND]
         * attribute, failing when [attributes] also names [CREDENTIAL_KIND]. [tenantLevel] states that the caller
         * reaches its whole tenant, and fails for a [scope] that names an owner. It is an argument of its own and never
         * an attribute, so no claim a resolver copies grants it.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            tenantId: String = DEFAULT_TENANT,
            scope: Scope = Scope.NONE,
            subject: String? = null,
            crossScope: Boolean = false,
            attributes: Map<String, List<String>> = emptyMap(),
            service: Boolean = false,
            roles: Collection<String>? = emptyList(),
            credentialKind: CredentialKind? = null,
            tenantLevel: Boolean = false,
        ): Caller {
            require(credentialKind == null || CREDENTIAL_KIND !in attributes) {
                "A caller's credential kind is given once: by credentialKind or by the attribute $CREDENTIAL_KIND, not both."
            }
            val all = if (credentialKind == null) {
                attributes
            } else {
                buildMap {
                    putAll(attributes)
                    put(CREDENTIAL_KIND, listOf(credentialKind.value))
                }
            }
            return Caller(tenantId, scope, subject, crossScope, all, service, tenantLevel, roles)
        }
    }
}

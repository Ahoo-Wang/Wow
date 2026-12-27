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
 * - [attributes] are further facts about the principal (its [roles], policies, claims) that an authorizer, a read authorizer
 *   (`ReadAuthorizer`) or an access policy ([me.ahoo.wow.api.access.AccessPolicy]) may read. They live only as long
 *   as the request: none of them is written into a fact, but for the standard attribute [APP], the calling
 *   application, which the edge records as the command's request fact [me.ahoo.wow.api.decide.RequestFacts.APP_ID].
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
 * - [rolesKnown] says whether [roles] are what the principal holds, as they are of a caller an edge authenticated. A
 *   caller rebuilt from facts that carry no roles (a service's call for a caller's request, the `Wow-Call` header) says
 *   false and names none: an access policy that asks for a role of it decides neither way
 *   ([me.ahoo.wow.api.access.AccessPredicate.Unknown]), so neither "has the role" nor "has it not" grants.
 *
 * A caller is the runtime's view of one request; the [Operator] is what a commit records of it ([toOperator]).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class Caller @InternalWowApi constructor(
    val tenantId: String = DEFAULT_TENANT,
    val scope: Scope = Scope.NONE,
    val subject: String? = null,
    val crossScope: Boolean = false,
    val attributes: Map<String, List<String>> = emptyMap(),
    val service: Boolean = false,
    val tenantLevel: Boolean = false,
    val rolesKnown: Boolean = true,
) {
    init {
        require(tenantId.isNotBlank()) { "A caller's tenant is not blank." }
        require(subject == null || subject.isNotBlank()) { "A caller's subject, when present, is not blank." }
        require(!service || subject != null) { "A service identity names its subject." }
        require(!tenantLevel || scope.ownerId == null) {
            "A tenant-level caller has no owner; this one is owned by ${scope.ownerId}."
        }
        require(rolesKnown || roles.isEmpty()) { "A caller whose roles are unknown carries no roles." }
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
     * The caller's roles: the values of its [ROLES] attribute, none when it has none. Wow's resolvers set it, the
     * development callers from the `Wow-Roles` header and CoSec's from the principal's roles in the request's scope,
     * and an application's own resolver puts the roles it authenticated there. A role is the identity system's name;
     * Wow gives none a meaning. None too of a caller whose roles are not known ([rolesKnown]).
     */
    val roles: List<String> get() = attributes[ROLES].orEmpty()

    /** Whether the caller holds the role [role], one of its [roles]. */
    fun hasRole(role: String): Boolean = role in roles

    /**
     * The kind of credential that authenticated the caller: the single value of its [CREDENTIAL_KIND] attribute, which
     * only its resolver sets from what it authenticated; null when the resolver did not state one or the attribute is
     * unrecognized. Selects lookup or visibility rules (such as skipping per-person member narrowing for a
     * [CredentialKind.WORKLOAD] caller), and never grants access by itself.
     */
    val credentialKind: CredentialKind?
        get() = attributes[CREDENTIAL_KIND]?.singleOrNull()?.let(CredentialKind::of)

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
        rolesKnown: Boolean = this.rolesKnown,
    ): Caller = Caller(tenantId, scope, subject, crossScope, attributes, service, tenantLevel, rolesKnown)

    // The attributes by their names alone: their values are the principal's roles, policies and claims.
    override fun toString(): String =
        "Caller(tenantId=$tenantId, scope=$scope, subject=$subject, crossScope=$crossScope, " +
            "attributes=${attributes.keys}, service=$service, tenantLevel=$tenantLevel, rolesKnown=$rolesKnown)"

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

        /** The standard attribute listing the caller's [roles]. */
        const val ROLES: String = "roles"

        /** The standard attribute naming the caller's [credentialKind]. */
        const val CREDENTIAL_KIND: String = "credentialKind"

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
         * A Caller of the given fields; parameters added later come last, with a default. [roles] are its [ROLES]
         * attribute (`Caller.of(subject = "e1", roles = listOf("editor"))`), and [credentialKind] is its
         * [CREDENTIAL_KIND] attribute: each fails when [attributes] also names the same key, since the two would say
         * different things. [tenantLevel] states that the caller reaches its whole tenant, and fails for a [scope] that
         * names an owner. It is an argument of its own and never an attribute, so no claim a resolver copies grants it.
         * [rolesKnown] is false for a caller rebuilt from facts that carry no roles, and fails beside any role.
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
            roles: Collection<String> = emptyList(),
            credentialKind: CredentialKind? = null,
            tenantLevel: Boolean = false,
            rolesKnown: Boolean = true,
        ): Caller {
            require(roles.isEmpty() || ROLES !in attributes) {
                "A caller's roles are given once: by roles or by the attribute $ROLES, not both."
            }
            require(credentialKind == null || CREDENTIAL_KIND !in attributes) {
                "A caller's credential kind is given once: by credentialKind or by the attribute $CREDENTIAL_KIND, not both."
            }
            val all = if (roles.isEmpty() && credentialKind == null) {
                attributes
            } else {
                buildMap {
                    putAll(attributes)
                    if (roles.isNotEmpty()) put(ROLES, roles.toList())
                    if (credentialKind != null) put(CREDENTIAL_KIND, listOf(credentialKind.value))
                }
            }
            return Caller(tenantId, scope, subject, crossScope, all, service, tenantLevel, rolesKnown)
        }
    }
}

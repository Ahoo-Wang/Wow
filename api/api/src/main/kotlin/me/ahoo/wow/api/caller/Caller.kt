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
 *
 * A caller is the runtime's view of one request; the [Operator] is what a commit records of it ([toOperator]).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class Caller @InternalWowApi constructor(
    val tenantId: String = DEFAULT_TENANT,
    val scope: Scope = Scope.NONE,
    val subject: String? = null,
    val crossScope: Boolean = false,
    val attributes: Map<String, List<String>> = emptyMap(),
    val service: Boolean = false,
) {
    init {
        require(tenantId.isNotBlank()) { "A caller's tenant is not blank." }
        require(subject == null || subject.isNotBlank()) { "A caller's subject, when present, is not blank." }
        require(!service || subject != null) { "A service identity names its subject." }
    }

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
     * Wow gives none a meaning.
     */
    val roles: List<String> get() = attributes[ROLES].orEmpty()

    /** Whether the caller holds the role [role], one of its [roles]. */
    fun hasRole(role: String): Boolean = role in roles

    /** This Caller with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        tenantId: String = this.tenantId,
        scope: Scope = this.scope,
        subject: String? = this.subject,
        crossScope: Boolean = this.crossScope,
        attributes: Map<String, List<String>> = this.attributes,
        service: Boolean = this.service,
    ): Caller = Caller(tenantId, scope, subject, crossScope, attributes, service)

    override fun equals(other: Any?): Boolean =
        this === other || other is Caller && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "Caller(tenantId=$tenantId, scope=$scope, subject=$subject, crossScope=$crossScope, attributes=$attributes, " +
            "service=$service)"

    private fun valueFields(): List<Any?> = listOf(tenantId, scope, subject, crossScope, attributes, service)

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

        /** An unauthenticated caller: the default tenant, no scope, no subject. */
        @JvmField
        val ANONYMOUS: Caller = Caller()

        /** The subject of a service identity: [SERVICE_SUBJECT_PREFIX] and the service's name. */
        const val SERVICE_SUBJECT_PREFIX: String = "service:"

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
         * attribute (`Caller.of(subject = "e1", roles = listOf("editor"))`): given with [attributes] that name
         * [ROLES] too, it fails, since the two would say different things.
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
        ): Caller {
            require(roles.isEmpty() || ROLES !in attributes) {
                "A caller's roles are given once: by roles or by the attribute $ROLES, not both."
            }
            val all = if (roles.isEmpty()) attributes else attributes + (ROLES to roles.toList())
            return Caller(tenantId, scope, subject, crossScope, all, service)
        }
    }
}

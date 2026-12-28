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

package me.ahoo.wow.cosec

import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.runtime.http.RequestSecurity
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.CredentialKind
import me.ahoo.wow.http.caller.CallerResolver
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * What [CoSecCallerResolver] takes from the host (`wow.tenant.default` and `wow.cosec.*`).
 *
 * - [defaultTenant] is the tenant of a principal in CoSec's default tenant, `(0)`.
 * - A principal acts across scopes ([Caller.crossScope]) when it has one of [crossScopeRoles] in the scope CoSec
 *   resolved for its request and is of the platform tenant ([Caller.PLATFORM_TENANT]): a cross-scope role held in
 *   any other tenant grants nothing (#7346). The host contributes them as platform roles
 *   ([me.ahoo.wow.api.caller.PlatformRoles]), so the edge refuses a caller of another tenant that holds one.
 * - A principal is a tenant-level caller ([Caller.tenantLevel]) when it has one of [tenantRoles] there: its caller has
 *   no owner and states so, so it reads and writes every aggregate of its tenant, each action still authorized by
 *   CoSec. Any other principal is an owner-level caller, its own owner.
 *
 * Roles alone: CoSec 8 tells an application a principal's roles in the request's scope, never the policies it
 * attaches.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
@ExperimentalWowApi
@Poko
class CoSecCallerOptions @InternalWowApi constructor(
    val defaultTenant: String = Caller.DEFAULT_TENANT,
    val crossScopeRoles: Set<String> = emptySet(),
    val tenantRoles: Set<String> = emptySet(),
) {
    init {
        require(defaultTenant.isNotBlank()) { "The default tenant is not blank." }
    }
}

/**
 * The caller of a request from the security context CoSec's pipeline built for it: CoSec
 * authenticates the request and resolves its scope, deciding it itself or, behind a CoSec gateway
 * (`cosec.pipeline.mode=gateway`), reading what the gateway verified from `CoSec-Identity`. This resolver turns that
 * context into a [Caller].
 *
 * - **Unauthenticated**: no security context, or one whose principal no credential proved (CoSec's
 *   `authenticated`), is no caller: the edge answers 401. So is a principal whose id is blank (empty or white space
 *   alone), whatever its roles: it proves no identity, and a tenant-level role does not make it one. An id is not
 *   trimmed: ` a ` is an id.
 * - **Tenant**: the security context's; CoSec's default tenant `(0)` is [CoSecCallerOptions.defaultTenant].
 * - **Owner and subject**: the principal's id, the subject always. The owner is the principal's id for an owner-level
 *   caller, and none for a tenant-level one ([CoSecCallerOptions.tenantRoles], [Caller.tenantLevel]), such as an
 *   employee who ships every buyer's orders. Its role states the tenant level, the absent owner does not.
 * - **Space**: the space of CoSec's scope, which CoSec validated (`CoSec-Space-Id`, a space the principal has a role
 *   in); its default space is none. On a CoSec host `CoSec-Space-Id` is the host's space header ([CoSecSpaceHeader]),
 *   which the OpenAPI document lists in place of `Wow-Space`, and the public port refuses `Wow-Space` naming it.
 * - **Application** ([Caller.app]): the app of CoSec's scope, the one CoSec evaluated the request in: the host's
 *   (`cosec.authorization.scope.app-id`), else the one the request's credential declares (a token's `aud`, an API
 *   key's `app`), or, behind a gateway, the one the gateway forwarded. None when the scope names no app.
 * - **Cross scope**: [CoSecCallerOptions.crossScopeRoles], held by a caller of the platform tenant.
 * - **Never a service identity**: a service names itself on the internal port (`Wow-Service`), never
 *   through CoSec, so no principal asserts a synchronous call's root command, whatever headers its request carries.
 * - **Credential kind** ([Caller.credentialKind]): from CoSec's verified credential ([CredentialKind.PERSON] for a
 *   person token, [CredentialKind.WORKLOAD] for a workload token or API key), or `null` when the authenticator stated
 *   no credential or the context was not built by CoSec's pipeline.
 * - **Attributes**: the principal's roles in its scope ([Caller.ROLES], its [Caller.roles]), and every other attribute of the principal under its
 *   own name, the claims an access policy reads (`caller.claims("departments")`); a value is a list, an array or a
 *   comma-separated string. An attribute named as one of those the caller holds already ([Caller.ROLES], [Caller.APP],
 *   [Caller.CREDENTIAL_KIND]) is not a claim: CoSec's roles, application, and credential kind win.
 */
@ExperimentalWowApi
class CoSecCallerResolver(private val options: CoSecCallerOptions = CoSecCallerOptions()) : CallerResolver {
    init {
        CoSecVersionGuard.verifyDefault()
    }

    override suspend fun resolve(request: ServerRequest): Caller? =
        (request.attributes()[PRE_RESOLVED_CALLER_ATTRIBUTE] as? Caller)
            ?: request.exchange().securityContextOrNull()?.let(::callerOf)

    /**
     * The caller of [context]; null when it is anonymous, its principal's id is blank, or not one CoSec's pipeline
     * built.
     */
    fun callerOf(context: SecurityContext): Caller? {
        val principal = context.principal
        // A blank id proves no identity, a tenant-level role or not; Scope and Caller refuse it too.
        if (!principal.authenticated || principal.id.isBlank()) {
            return null
        }
        val scope = context.scope
        val claims = LinkedHashMap<String, List<String>>()
        principal.attributes.forEach { (key, value) ->
            val values = valuesOf(value)
            if (values.isNotEmpty()) {
                claims[key] = values
            }
        }
        return buildCaller(
            options = options,
            rawTenant = context.tenantId,
            subject = principal.id,
            rawRoles = scope.roles,
            rawApp = scope.appId,
            rawSpace = scope.spaceId,
            claims = claims,
            credentialKind = credentialKindOf(context),
        )
    }

    private fun credentialKindOf(context: SecurityContext): CredentialKind? {
        val principal = RequestSecurity.of(context)?.principal ?: return null
        if (principal.apiKey) return CredentialKind.WORKLOAD
        return when (principal.credential?.kind) {
            Identity.Credential.Kind.PERSON -> CredentialKind.PERSON
            Identity.Credential.Kind.WORKLOAD -> CredentialKind.WORKLOAD
            null -> null
        }
    }

    companion object {
        /** The attributes a caller holds from CoSec itself, which no attribute of the principal takes. */
        private val RESERVED = setOf(Caller.ROLES, Caller.APP, Caller.CREDENTIAL_KIND)

        private const val PRE_RESOLVED_CALLER_ATTRIBUTE =
            "me.ahoo.wow.cosec.CoSecCallerResolver.PRE_RESOLVED_CALLER"

        /**
         * Runs [block] with [caller] bound as the pre-resolved caller for [CoSecCallerResolver] on [request], restoring
         * any prior attribute value on exit. Used on internal routes (such as `POST /wow/internal/access/resolve`) that
         * authenticate via `CoSec-Identity` outside CoSec's WebFlux filter chain so registered
         * `DecoratingCallerResolver` wrappers still run over the parsed identity.
         */
        @InternalWowApi
        suspend fun <T> withPreResolvedCaller(
            request: ServerRequest,
            caller: Caller,
            block: suspend () -> T,
        ): T {
            val attributes = request.attributes()
            val previous = attributes.put(PRE_RESOLVED_CALLER_ATTRIBUTE, caller)
            return try {
                block()
            } finally {
                if (previous == null) {
                    attributes.remove(PRE_RESOLVED_CALLER_ATTRIBUTE)
                } else {
                    attributes[PRE_RESOLVED_CALLER_ATTRIBUTE] = previous
                }
            }
        }

        /** The Wow tenant of [context]: its CoSec tenant, CoSec's default one being [defaultTenant]. */
        internal fun tenantOf(context: SecurityContext, defaultTenant: String): String =
            tenantOf(context.tenantId, defaultTenant)

        internal fun tenantOf(rawTenant: String, defaultTenant: String): String =
            rawTenant.takeUnless { it == CoSecIdentity.DEFAULT_TENANT } ?: defaultTenant

        internal fun buildCaller(
            options: CoSecCallerOptions,
            rawTenant: String,
            subject: String,
            rawRoles: Iterable<String>,
            rawApp: String?,
            rawSpace: String?,
            claims: Map<String, List<String>>,
            credentialKind: CredentialKind? = null,
        ): Caller {
            val tenantId = tenantOf(rawTenant, options.defaultTenant)
            val roles = rawRoles.distinct().sorted()
            val app = rawApp?.trim()?.ifEmpty { null }
            val space = rawSpace?.trim()?.ifEmpty { null }
            val tenantLevel = roles.any { it in options.tenantRoles }
            // Even where no edge stands in front: a cross-scope role outside the platform tenant grants nothing.
            val crossScope = tenantId == Caller.PLATFORM_TENANT && roles.any { it in options.crossScopeRoles }
            val attributes = LinkedHashMap<String, List<String>>()
            if (roles.isNotEmpty()) {
                attributes[Caller.ROLES] = roles
            }
            claims.forEach { (key, values) ->
                if (key.isNotBlank() && key !in RESERVED && values.isNotEmpty()) {
                    attributes[key] = values
                }
            }
            if (app != null) {
                attributes[Caller.APP] = listOf(app)
            }
            if (credentialKind != null) {
                attributes[Caller.CREDENTIAL_KIND] = listOf(credentialKind.value)
            }
            return Caller(
                tenantId = tenantId,
                scope = Scope(ownerId = subject.takeUnless { tenantLevel }, spaceId = space),
                subject = subject,
                crossScope = crossScope,
                attributes = attributes,
                service = false,
                tenantLevel = tenantLevel,
            )
        }

        internal fun valuesOf(value: Any?): List<String> = when (value) {
            null -> emptyList()
            is Iterable<*> -> value.mapNotNull { it?.toString()?.trim() }
            is Array<*> -> value.mapNotNull { it?.toString()?.trim() }
            else -> value.toString().split(',').map(String::trim)
        }.filter(String::isNotEmpty).distinct()
    }
}

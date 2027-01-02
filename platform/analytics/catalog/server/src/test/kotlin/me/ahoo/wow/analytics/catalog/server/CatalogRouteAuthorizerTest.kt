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

package me.ahoo.wow.analytics.catalog.server

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.testkit.PermittedRequest
import me.ahoo.cosec.testkit.webflux.CoSecTestBindings
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.security.CoSecAuthorizersAutoConfiguration
import me.ahoo.wow.spring.boot.security.CoSecAutoConfiguration
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import java.util.function.Supplier

/** [CatalogRouteAuthorizer]: who calls the catalog's service routes, alone and where CoSec's policies decide too. */
class CatalogRouteAuthorizerTest {
    private val authorizer = CatalogRouteAuthorizer()

    private val viewer = caller("vic", AnalyticsCatalogRoles.VIEWER)
    private val stranger = caller("nat", "someone.else")

    private fun caller(
        subject: String,
        vararg roles: String,
        tenantId: String = AnalyticsCatalogContext.TENANT_ID,
    ): Caller = Caller.of(tenantId = tenantId, subject = subject, roles = roles.toList())

    private fun route(name: String, context: String = AnalyticsCatalogContext.NAME): RouteAction = RouteAction.of(
        context = context,
        name = name,
        method = "GET",
        path = "/$context/$name",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        scope = Scope.NONE,
    )

    @Test
    fun `a reader of the platform tenant should call the feed`(): Unit = runBlocking {
        AnalyticsCatalogRoles.READERS.forEach { role ->
            authorizer.authorize(caller("ada", role), route(FEED)).assert().describedAs(role)
                .isEqualTo(Authorization.Allowed)
        }
    }

    @Test
    fun `anyone else should be refused the feed as forbidden, told the roles and the tenant it needs`(): Unit =
        runBlocking {
            listOf(
                stranger,
                caller("nora"),
                Caller.of(tenantId = AnalyticsCatalogContext.TENANT_ID, subject = "uri", roles = null),
                // The reader's role in another tenant than the platform's, the edge's refusal of it aside.
                caller("mallory", AnalyticsCatalogRoles.ADMIN, tenantId = Caller.DEFAULT_TENANT),
                Caller.ofService("peer", AnalyticsCatalogContext.TENANT_ID),
            ).forEach { caller ->
                val refused = authorizer.authorize(caller, route(FEED)) as Authorization.Denied
                refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.message.assert().startsWith("${caller.subject} may not call analytics-catalog.publications")
                    .contains(AnalyticsCatalogRoles.VIEWER, AnalyticsCatalogContext.TENANT_ID)
            }
            (authorizer.authorize(Caller.ANONYMOUS, route(FEED)) as Authorization.Denied).message.assert()
                .startsWith("An anonymous caller may not call")
        }

    @Test
    fun `the open routes and other contexts' should draw no objection, a route nobody listed a refusal`(): Unit =
        runBlocking {
            CatalogRouteAuthorizer.OPEN.forEach { name ->
                authorizer.authorize(stranger, route(name)).assert().describedAs(name).isEqualTo(Authorization.Allowed)
            }
            authorizer.authorize(stranger, route("ops.subscriptions", context = "wow")).assert()
                .isEqualTo(Authorization.Allowed)
            authorizer.authorize(stranger, route("addedLater")).assert().isInstanceOf(Authorization.Denied::class.java)
            authorizer.authorize(viewer, route("addedLater")).assert().isEqualTo(Authorization.Allowed)
        }

    @Test
    fun `where CoSec decides too, a reader should also need a policy that allows the feed`() {
        val denying = checker(permits = false)
        val refused = authorizeWithCoSec(denying, viewer) as Authorization.Denied
        refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.message.assert()
            .isEqualTo("CoSec does not permit analytics-catalog:publications on route/publications.")
        coVerify(exactly = 1) {
            denying.check(any<SecurityContext>(), "analytics-catalog:publications", "route/publications")
        }

        authorizeWithCoSec(checker(permits = true), viewer).assert().isEqualTo(Authorization.Allowed)
        // A policy is no reader's role: the catalog refuses the caller CoSec permits.
        (authorizeWithCoSec(checker(permits = true), stranger) as Authorization.Denied).message.assert()
            .startsWith("nat may not call analytics-catalog.publications")
    }

    /** CoSec deciding here (enforce mode, its checker), its policies permitting everything or nothing. */
    private fun checker(permits: Boolean): AuthorizationChecker = mockk {
        coEvery { check(any<SecurityContext>(), any<String>(), any<String>()) } returns permits
    }

    /**
     * The node's decision on [caller]'s call of the feed with `wow.cosec.authorizer.enabled`: the catalog's authorizer
     * and the host's of CoSec, all asked, within a request CoSec's pipeline permitted. A security context made by hand
     * reads as none, so it is the kit's.
     */
    @OptIn(
        ExperimentalWowApi::class, // wow-cosec and the host's CoSec configurations are experimental in 10.0
        InternalWowApi::class, // The Manifest the host's configurations are given.
    )
    private fun authorizeWithCoSec(checker: AuthorizationChecker, caller: Caller): Authorization {
        val properties = mapOf<String, Any>("wow.cosec.authorizer.enabled" to true)
        return AnnotationConfigApplicationContext().use { context ->
            context.environment.propertySources.addFirst(MapPropertySource("test", properties))
            context.registerBean(Manifest::class.java, Supplier { Manifest() })
            context.registerBean(AuthorizationChecker::class.java, Supplier { checker })
            context.registerBean(
                ServiceRouteAuthorizer::class.java,
                Supplier { AnalyticsCatalogConfiguration().catalogRouteAuthorizer() },
            )
            context.register(CoSecAutoConfiguration::class.java, CoSecAuthorizersAutoConfiguration::class.java)
            context.refresh()
            val authorizers = context.getBeanProvider(ServiceRouteAuthorizer::class.java).orderedStream().toList()
            authorizers.assert().hasSize(2)
            val decision = mono { ServiceRouteAuthorizer.allOf(authorizers).authorize(caller, route(FEED)) }
            val request = PermittedRequest.forSubject(subject = caller.subject!!, tenant = caller.tenantId)
            CoSecTestBindings.withSecurityContext(decision, request).block()!!
        }
    }

    private companion object {
        const val FEED = "publications"
    }
}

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

package me.ahoo.wow.spring.boot

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.identity.IdentityGate
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spi.snapshot.InMemorySnapshotDocumentStore
import me.ahoo.cosec.spi.snapshot.SnapshotDocumentStore
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.webflux.PipelineWebFilter
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.node.ServiceNodeListener
import me.ahoo.wow.spring.boot.node.WowModels
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Outside development, unless CoSec decides the requests, the public port starts only once the application states who
 * authorizes each kind it serves: commands, reads and, where it has a `@ServiceRoute`, service routes. A kind is stated
 * by an authorizer of the application's, by CoSec at the service's entrance or at a CoSec gateway, or by the type's
 * `ALLOW_ALL` as a bean.
 */
@OptIn(InternalCoSecApi::class, ExperimentalCoSecApi::class)
class HostPublicPortAuthorizationTest {
    /** A node outside development, in memory on purpose, so that the backend is not what it refuses. */
    private val deployed = arrayOf<Pair<String, Any>>(
        "wow.internal.host" to "0.0.0.0",
        "wow.backend" to "memory",
        NO_DEVELOPMENT,
    )

    /** CoSec's starter and the host's CoSec configuration, which the other host tests run without. */
    private val withStarter = arrayOf<Pair<String, Any>>(
        "spring.autoconfigure.exclude" to "",
        CoSecStarterSwitch.PROPERTY to true,
    )

    private fun sources(stated: List<Class<*>>, routes: Boolean): List<Class<*>> =
        listOfNotNull(HostTestApp::class.java, ArchiveServiceRoute::class.java.takeIf { routes }) + stated

    /** A deployed service with a `CallerResolver`, [stated] and, unless [routes] is false, a `@ServiceRoute`. */
    private fun start(
        stated: List<Class<*>>,
        vararg properties: Pair<String, Any>,
        routes: Boolean = true,
    ): Host = startHost(*deployed, *properties, sources = sources(stated + Callers::class.java, routes))

    /** A deployed service with a `@ServiceRoute` and the real CoSec, whose callers are CoSec's. */
    private fun startCoSec(
        vararg properties: Pair<String, Any>,
        stated: List<Class<*>> = emptyList(),
    ): Host = startHost(*deployed, *withStarter, *properties, sources = sources(stated, routes = true))

    private fun refusalOf(start: () -> Host): WowConfigurationException {
        val failure = assertThrows<Exception> { start().close() }
        return generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first()
    }

    private fun refusal(
        stated: List<Class<*>>,
        vararg properties: Pair<String, Any>,
        routes: Boolean = true,
    ): WowConfigurationException = refusalOf { start(stated, *properties, routes = routes) }

    private fun WowConfigurationException.assertUnstated(kinds: String) {
        key.assert().isEqualTo("wow.dev-profiles")
        reason.assert().startsWith(
            "Nothing says who authorizes the $kinds of the public port, and the node is not in development",
        )
    }

    @Test
    fun `a service that states nothing is told every kind in one refusal, with every way to state it`() {
        val refused = refusal(emptyList())
        refused.assertUnstated("commands, reads and service routes")
        refused.reason.assert().endsWith("every caller would be allowed.")
        refused.fix.assert().isEqualTo(
            "Give a CommandAuthorizer bean, a ReadAuthorizer bean and a ServiceRouteAuthorizer bean; or let CoSec " +
                "decide in this service (cosec.pipeline.mode=enforce); or set wow.cosec.mode=gateway behind a CoSec " +
                "gateway; or, where another gateway decides or the port is open to everyone, register the type's " +
                "ALLOW_ALL as its bean. For a local run, activate a profile of wow.dev-profiles (dev).",
        )
    }

    @Test
    fun `a service without a service route is not asked who authorizes one`() {
        val refused = refusal(emptyList(), routes = false)
        refused.assertUnstated("commands and reads")
        refused.message.assert().doesNotContain("ServiceRouteAuthorizer")
        start(listOf(CommandsOpen::class.java, ReadsOpen::class.java), routes = false).close()
    }

    @Test
    fun `each kind is stated by a bean of its own or by its ALLOW_ALL, and refused when neither is there`() {
        Kind.entries.forEach { kind ->
            val others = (Kind.entries - kind).map { it.open }
            start(others + kind.own).close()
            start(others + kind.open).close()
            refusal(others).assertUnstated(kind.kinds)
        }
    }

    @Test
    fun `behind a CoSec gateway every kind is decided there, by either key`() {
        start(emptyList(), "wow.cosec.mode" to "gateway").close()
        start(emptyList(), "cosec.pipeline.mode" to "gateway").close()
    }

    @Test
    fun `CoSec's settings state nothing where CoSec does not decide`() {
        listOf<Array<Pair<String, Any>>>(
            arrayOf("cosec.pipeline.mode" to "gateway", "cosec.enabled" to false),
            arrayOf("wow.cosec.mode" to "disabled"),
            arrayOf("cosec.pipeline.mode" to "enforce"),
            arrayOf("cosec.pipeline.mode" to "enforce", "cosec.pipeline.caller" to "forwarded-identity"),
        ).forEach { properties ->
            refusal(emptyList(), *properties).assertUnstated("commands, reads and service routes")
        }
    }

    @Test
    fun `an application that turns CoSec off is not behind the gateway wow's mode names`() {
        refusalOf {
            startHost(
                *deployed,
                "wow.cosec.mode" to "gateway",
                sources = sources(listOf(Callers::class.java), routes = true),
                // As the application's own setting does, this outranks the mode's defaults.
                args = listOf("--cosec.enabled=false"),
            )
        }.assertUnstated("commands, reads and service routes")
    }

    @Test
    fun `a node in a development profile starts with nothing stated`() {
        start(emptyList(), "spring.profiles.active" to "dev").close()
    }

    @Test
    fun `authorizers of the operational commands alone do not state who authorizes commands`() {
        val others = listOf(ReadsOpen::class.java, RoutesOpen::class.java)
        listOf(
            listOf(Operators::class.java),
            listOf(AuthenticatedOperators::class.java),
            listOf(TenantOperators::class.java),
            listOf(Operators::class.java, TenantOperators::class.java),
            listOf(CombinedOperators::class.java),
        ).forEach { operators ->
            val refused = refusal(others + operators)
            refused.assertUnstated("commands")
            refused.reason.assert()
                .endsWith("CommandAuthorizer.operational decides Wow's operational commands alone.")
        }
    }

    @Test
    fun `an operational authorizer beside ALLOW_ALL starts, and ALLOW_ALL alone opens no operational command`() {
        val open = Kind.entries.map { it.open }
        val ops = "wow.http.ops.enabled" to true
        val parked = "${OpsPaths.PARKED}/${OpsPaths.LIST}"
        start(open + Operators::class.java, ops).use { host ->
            host.post(OPEN_ACCOUNT, OWNER).status.assert().isEqualTo(200)
            host.post(parked).status.assert().isEqualTo(200)
        }
        start(open, ops).use { host ->
            host.post(OPEN_ACCOUNT, OWNER).status.assert().isEqualTo(200)
            host.post(parked).status.assert().isEqualTo(403)
        }
    }

    @Test
    fun `with the query plane off, an own ReadAuthorizer refuses the start and ALLOW_ALL states the reads`() {
        val others = listOf(CommandsOpen::class.java, RoutesOpen::class.java)
        val off = "wow.query.enabled" to false
        // No one would ask it, so the refusal names the query plane, not a kind left unstated; ALLOW_ALL beside it too.
        listOf(others + OwnReads::class.java, others + OwnReads::class.java + ReadsOpen::class.java).forEach { stated ->
            val refused = refusal(stated, off)
            refused.key.assert().isEqualTo("wow.query.enabled")
            refused.value.assert().isEqualTo(false)
            refused.reason.assert().startsWith("The service has beans of ReadAuthorizer and no query plane")
            refused.fix.assert().contains("wow.query.enabled=true", "ReadAuthorizer.ALLOW_ALL")
        }
        val unstated = refusal(others, off)
        unstated.assertUnstated("reads")
        unstated.reason.assert().endsWith("every caller would be allowed.")
        start(others + ReadsOpen::class.java, off).close()
    }

    @Test
    fun `a node without callers is told so before it is told of authorizers`() {
        refusalOf { startHost(*deployed, sources = sources(emptyList(), routes = true)) }
            .reason.assert().startsWith("No CallerResolver bean")
    }

    @Test
    fun `lazy initialization still refuses an unstated public port at startup, before the node starts and after callers`() {
        val lazy = arrayOf<Pair<String, Any>>(
            "spring.main.lazy-initialization" to true,
            "springdoc.api-docs.enabled" to false,
        )
        NodeStartProbe.started.set(false)
        refusal(listOf(NodeStartProbe::class.java), *lazy)
            .assertUnstated("commands, reads and service routes")
        NodeStartProbe.started.get().assert().isFalse()
        refusalOf { startHost(*deployed, *lazy, sources = sources(emptyList(), routes = true)) }
            .reason.assert().startsWith("No CallerResolver bean")
    }

    @Test
    fun `CoSec's pipeline at the service's entrance states every kind`() {
        startCoSec(
            "cosec.jwt.enabled" to false,
            stated = listOf(CoSecDocuments::class.java, CoSecCredentials::class.java),
        ).use { host ->
            host.context.getBean(CallerResolver::class.java).assert().isInstanceOf(CoSecCallerResolver::class.java)
            host.context.getBeanNamesForType(PipelineWebFilter::class.java).toList().assert().isNotEmpty()
            host.context.getBeanNamesForType(Pipeline::class.java).toList().assert().isNotEmpty()
            host.context.getBeanNamesForType(IdentityGate::class.java).toList().assert().isEmpty()
            host.context.getBeanNamesForType(CommandAuthorizer::class.java).toList().assert().isEmpty()
        }
    }

    @Test
    fun `the real CoSec in gateway mode starts with nothing stated`() {
        startCoSec("wow.cosec.mode" to "gateway", "cosec.pipeline.identity.only-gateway-can-reach" to true).close()
    }

    @Test
    fun `a host that takes a forwarded identity does not decide at its entrance`() {
        val forwarded = arrayOf<Pair<String, Any>>(
            "cosec.pipeline.caller" to "forwarded-identity",
            "cosec.pipeline.identity.only-trusted-callers-can-reach" to true,
            "cosec.jwt.enabled" to false,
        )
        // The control: the same CoSec settings start once every kind is stated.
        startCoSec(*forwarded, stated = listOf(CoSecDocuments::class.java, OpenToEveryone::class.java)).close()
        refusalOf { startCoSec(*forwarded, stated = listOf(CoSecDocuments::class.java)) }
            .assertUnstated("commands, reads and service routes")
    }

    private enum class Kind(val kinds: String, val own: Class<*>, val open: Class<*>) {
        COMMANDS("commands", OwnCommands::class.java, CommandsOpen::class.java),
        READS("reads", OwnReads::class.java, ReadsOpen::class.java),
        ROUTES("service routes", OwnRoutes::class.java, RoutesOpen::class.java),
    }

    @Configuration(proxyBeanMethods = false)
    class Callers {
        @Bean
        fun callerResolver(): CallerResolver = CallerResolver.ANONYMOUS
    }

    @Configuration(proxyBeanMethods = false)
    class NodeStartProbe {
        @Bean
        fun serviceNodeListener(): ServiceNodeListener = ServiceNodeListener { started.set(true) }

        companion object {
            val started = AtomicBoolean(false)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnCommands {
        @Bean
        fun ownCommands(): CommandAuthorizer = CommandAuthorizer { _, _ -> Authorization.Allowed }
    }

    @Configuration(proxyBeanMethods = false)
    class CommandsOpen {
        @Bean
        fun commandsOpen(): CommandAuthorizer = CommandAuthorizer.ALLOW_ALL
    }

    @Configuration(proxyBeanMethods = false)
    class OwnReads {
        @Bean
        fun ownReads(): ReadAuthorizer = ReadAuthorizer { _, _ -> Authorization.Allowed }
    }

    @Configuration(proxyBeanMethods = false)
    class ReadsOpen {
        @Bean
        fun readsOpen(): ReadAuthorizer = ReadAuthorizer.ALLOW_ALL
    }

    @Configuration(proxyBeanMethods = false)
    class OwnRoutes {
        @Bean
        fun ownRoutes(): ServiceRouteAuthorizer = ServiceRouteAuthorizer { _, _ -> Authorization.Allowed }
    }

    @Configuration(proxyBeanMethods = false)
    class RoutesOpen {
        @Bean
        fun routesOpen(): ServiceRouteAuthorizer = ServiceRouteAuthorizer.ALLOW_ALL
    }

    @Configuration(proxyBeanMethods = false)
    class Operators {
        @Bean
        fun operators(): CommandAuthorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
    }

    @Configuration(proxyBeanMethods = false)
    class AuthenticatedOperators {
        @Bean
        fun authenticatedOperators(): CommandAuthorizer = CommandAuthorizer.operationalAuthenticated()
    }

    @Configuration(proxyBeanMethods = false)
    class TenantOperators {
        @Bean
        fun tenantOperators(): CommandAuthorizer = CommandAuthorizer.operationalTenant()
    }

    @Configuration(proxyBeanMethods = false)
    class CombinedOperators {
        @Bean
        fun combinedOperators(): CommandAuthorizer = CommandAuthorizer.allOf(
            listOf(CommandAuthorizer.operationalAuthenticated(), CommandAuthorizer.operationalTenant()),
        )
    }

    /** What a service deciding by CoSec's policies brings: its documents, one platform policy in memory. */
    @Configuration(proxyBeanMethods = false)
    class CoSecDocuments {
        @Bean
        fun documents(): SnapshotDocumentStore = InMemorySnapshotDocumentStore().apply {
            put(SnapshotKey.Platform, SnapshotDocuments.read(PLATFORM_DOCUMENT.toByteArray()))
        }
    }

    /** Who authenticates the credentials of a host that verifies them itself. */
    @Configuration(proxyBeanMethods = false)
    class CoSecCredentials {
        @Bean
        fun authenticator(): Authenticator = Authenticator { AuthnResult.Anonymous }
    }

    private companion object {
        const val OPEN_ACCOUNT = "/$BANK/account/open-account"
        const val OWNER = """{"owner":"gina"}"""

        val PLATFORM_DOCUMENT =
            """
            {
              "schema": 2,
              "revision": 1,
              "publishedAt": "2026-11-24T00:00:00Z",
              "policies": [{
                "id": "bank",
                "statements": [
                  { "name": "accounts opened", "effect": "allow", "action": "bank:OpenAccount", "resource": "account" }
                ]
              }],
              "bindings": [{ "id": "bank", "subject": "*", "app": "*", "space": "*", "policy": "bank" }]
            }
            """.trimIndent()
    }
}

/** A `@ServiceRoute` of the bank context, as a service declares one: its Manifest entry and its handler. */
@Configuration(proxyBeanMethods = false)
class ArchiveServiceRoute {
    @Bean
    fun archiveServiceRoutePostProcessor(): BeanPostProcessor = object : BeanPostProcessor {
        override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = when (bean) {
            is Manifest -> bean.copyWith(contexts = bean.contexts.map(::withArchive))
            is WowModels -> WowModels(bean.providers.map(::withArchiveHandler), bean.models, bean.leftOut)
            else -> bean
        }
    }

    private fun withArchive(context: ContextManifest): ContextManifest = if (context.name != BANK) {
        context
    } else {
        val route = ServiceRouteManifest(name = ARCHIVE, route = RouteManifest("GET", "/$BANK/$ARCHIVE/{year}"))
        context.copyWith(routes = context.routes + route)
    }

    private fun withArchiveHandler(provider: ModelProvider): ModelProvider = if (provider.context != BANK) {
        provider
    } else {
        object : ModelProvider by provider {
            override fun routes(dependencies: Dependencies): List<ServiceRouteHandler> =
                provider.routes(dependencies) + archiveHandler
        }
    }

    private val archiveHandler = object : ServiceRouteHandler {
        override val context: String = BANK
        override val name: String = ARCHIVE
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any = "archived"
    }

    private companion object {
        const val ARCHIVE = "archive"
    }
}

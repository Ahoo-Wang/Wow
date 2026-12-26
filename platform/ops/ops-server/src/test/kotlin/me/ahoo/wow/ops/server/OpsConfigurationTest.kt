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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.ops.server

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.testkit.PermittedRequest
import me.ahoo.cosec.testkit.webflux.CoSecTestBindings
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.cosec.CoSecCommandAuthorizer
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.ops.api.parked.RecordParked
import me.ahoo.wow.ops.api.parked.Retry
import me.ahoo.wow.ops.server.topology.TopologyReadFailure
import me.ahoo.wow.ops.server.topology.TopologyReader
import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.security.CoSecAuthorizersAutoConfiguration
import me.ahoo.wow.spring.boot.security.CoSecAutoConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.client.ReactorResourceFactory
import java.time.Clock
import java.util.function.Supplier

@OptIn(
    InternalWowApi::class, // The host's settings, as the configuration reads them.
)
class OpsConfigurationTest {
    private val retry = CommandAction(
        CommandType("ops.parked.Retry", Retry::class.java),
        AggregateType("ops", "parked").ref(Caller.PLATFORM_TENANT, "p-1"),
        Scope.NONE,
        Creation.NONE,
    )

    /** A caller without the operator's role, whom only CoSec's policies may let act. */
    private val granted = Caller.of(subject = "grace")

    private val record = CommandAction(
        CommandType("ops.parked.RecordParked", RecordParked::class.java),
        AggregateType("ops", "parked").ref(Caller.PLATFORM_TENANT, "p-1"),
        Scope.NONE,
        Creation.NONE,
    )

    /** CoSec deciding here (enforce mode, its checker), permitting what [permits] says. */
    private fun checker(permits: Boolean): AuthorizationChecker = mockk {
        coEvery { check(any<SecurityContext>(), any<String>(), any<String>()) } returns permits
    }

    /**
     * The security context CoSec's pipeline permitted [subject]'s request in, in CoSec's default tenant. A context made
     * by hand reads as none (PIP-27), so it is the kit's.
     */
    private fun request(subject: String): SecurityContext = PermittedRequest.forSubject(subject)

    /**
     * The node's decision on [action] by [caller], within the request [security] when there is one: every authorizer
     * the ops service and the host register, all asked.
     */
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    private fun authorize(
        checker: AuthorizationChecker?,
        authorizerEnabled: Boolean,
        caller: Caller = granted,
        action: CommandAction = retry,
        security: SecurityContext? = request(caller.subject!!),
    ): Authorization = configured(checker, authorizerEnabled) { context ->
        val authorizers = context.getBeanProvider(CommandAuthorizer::class.java).orderedStream().toList()
        val authorize = mono { CommandAuthorizer.allOf(authorizers).authorize(caller, action) }
        // Without a request: a command of a saga, which carries what admission authorized at its root.
        if (security == null) {
            authorize.block()!!
        } else {
            CoSecTestBindings.withSecurityContext(authorize, security).block()!!
        }
    }

    /** Whether a read of the entries by [caller] passes every read authorizer the ops service registers. */
    private fun reads(checker: AuthorizationChecker?, authorizerEnabled: Boolean, caller: Caller = granted): Boolean =
        configured(checker, authorizerEnabled) { context ->
            val authorizers = context.getBeanProvider(ReadAuthorizer::class.java).orderedStream().toList()
            runBlocking {
                when (val decision = ReadAuthorizer.allOf(authorizers).authorize(caller, entriesRead)) {
                    Authorization.Allowed -> true
                    is Authorization.Denied -> {
                        decision.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                        false
                    }
                }
            }
        }

    /** [use] of the ops service's configuration, with CoSec deciding here as [checker] says. */
    @OptIn(ExperimentalWowApi::class) // wow-cosec and the host's CoSec configurations are experimental in 10.0
    private fun <T> configured(
        checker: AuthorizationChecker?,
        authorizerEnabled: Boolean,
        use: (AnnotationConfigApplicationContext) -> T,
    ): T {
        val properties = mapOf<String, Any>("wow.cosec.authorizer.enabled" to authorizerEnabled)
        return AnnotationConfigApplicationContext().use { context ->
            context.environment.propertySources.addFirst(MapPropertySource("test", properties))
            context.registerBean(Manifest::class.java, Supplier { Manifest() })
            checker?.let { context.registerBean(AuthorizationChecker::class.java, Supplier { it }) }
            context.register(
                CoSecAutoConfiguration::class.java,
                CoSecAuthorizersAutoConfiguration::class.java,
                OpsConfiguration::class.java,
            )
            context.refresh()
            use(context)
        }
    }

    @Test
    fun `a record should be refused whoever decides who the operators are, CoSec allowing all`() {
        authorize(checker(permits = true), authorizerEnabled = true, action = record).assert()
            .isInstanceOf(Authorization.Denied::class.java)
        val operator = Caller.of(
            subject = "alice",
            attributes = mapOf(Caller.ROLES to listOf(OpsRoles.OPERATOR))
        )
        authorize(null, authorizerEnabled = false, caller = operator, action = record).assert()
            .isInstanceOf(Authorization.Denied::class.java)
        authorize(null, authorizerEnabled = false, caller = operator).assert().isEqualTo(Authorization.Allowed)
    }

    @Test
    fun `CoSec's policies should decide who is an operator where CoSec decides and its authorizer is on`() {
        authorize(checker(permits = true), authorizerEnabled = true).assert().isEqualTo(Authorization.Allowed)
        authorize(checker(permits = false), authorizerEnabled = true).assert()
            .isInstanceOf(Authorization.Denied::class.java)
        // A command without a request of its own, a saga's, carries what admission authorized at its root.
        authorize(checker(permits = false), authorizerEnabled = true, security = null).assert()
            .isEqualTo(Authorization.Allowed)
    }

    @Test
    fun `the operator's role should decide behind the gateway, where CoSec decides nothing, or with it off`() {
        authorize(checker(permits = true), authorizerEnabled = false).assert()
            .isInstanceOf(Authorization.Denied::class.java)
        authorize(null, authorizerEnabled = true).assert().isInstanceOf(Authorization.Denied::class.java)
        authorize(null, authorizerEnabled = true, security = null).assert()
            .isInstanceOf(Authorization.Denied::class.java)
    }

    @Test
    fun `the reader roles should decide who reads, whether or not CoSec decides (UI-1, #7510)`() {
        // A caller with no ops role reads nothing, though CoSec's policies of the query routes let it: every tenant's
        // entries are in one tenant, which every read of them is narrowed to.
        reads(checker(permits = true), authorizerEnabled = true).assert().isFalse()
        reads(checker(permits = true), authorizerEnabled = false).assert().isFalse()
        reads(null, authorizerEnabled = true).assert().isFalse()
        val viewer = Caller.of(
            subject = "victor",
            attributes = mapOf(Caller.ROLES to listOf(OpsRoles.VIEWER))
        )
        reads(null, authorizerEnabled = false, caller = viewer).assert().isTrue()
    }

    @Test
    fun `the node's read authorizer should be the reader roles, where CoSec decides too (UI-1, #7510)`() {
        val nobody = Caller.of(subject = "nobody")
        configured(checker(permits = true), authorizerEnabled = true) { context ->
            context.getBeanProvider(CoSecCommandAuthorizer::class.java).ifAvailable.assert().isNotNull()
            val authorizer = context.getBean(ReadAuthorizer::class.java)
            authorizer.assert().isInstanceOf(ReaderRole::class.java)
            runBlocking {
                authorizer.authorize(nobody, entriesRead).assert().isInstanceOf(Authorization.Denied::class.java)
            }
        }
        configured(null, authorizerEnabled = true) { context ->
            context.getBeanProvider(CoSecCommandAuthorizer::class.java).ifAvailable.assert().isNull()
            val authorizer = context.getBean(ReadAuthorizer::class.java)
            authorizer.assert().isInstanceOf(ReaderRole::class.java)
            runBlocking {
                authorizer.authorize(nobody, entriesRead).assert().isInstanceOf(Authorization.Denied::class.java)
            }
        }
    }

    @Test
    fun `newTopologyReader marks a context NOT_RECORDED when SyncTopology does not succeed`(): Unit = runBlocking {
        val own = Manifest(
            service = ServiceInfo("ops-service", "1.0.0"),
            contexts = listOf(ContextManifest(name = "ops")),
        )
        val commands = mockk<CommandClient>()
        val scoped = mockk<CommandClient>()
        every { commands.of(any()) } returns scoped
        val failedResult = mockk<CommandResult>()
        every { failedResult.status } returns CommandResult.Status.FAILED
        every { failedResult.error } returns ErrorInfo.of("ops.topology.rejected", "simulated refusal")
        coEvery { scoped.wait(any<CommandRequest<*>>()) } returns failedResult
        val manifestProvider = mockk<ObjectProvider<Manifest>>()
        every { manifestProvider.ifAvailable } returns own
        val clientProvider = mockk<ObjectProvider<WowClient>>()
        every { clientProvider.ifAvailable } returns null
        val commandsProvider = mockk<ObjectProvider<CommandClient>>()
        every { commandsProvider.getObject() } returns commands
        val clockProvider = mockk<ObjectProvider<Clock>>()
        every { clockProvider.ifAvailable } returns Clock.systemUTC()

        val reader = OpsConfiguration.newTopologyReader(
            manifest = manifestProvider,
            client = clientProvider,
            commands = commandsProvider,
            launch = { _, _ -> Job() },
            clock = clockProvider,
            environment = StandardEnvironment(),
        )
        reader.start()
        reader.runRound()
        reader.health().status.assert().isEqualTo(TopologyReader.DEGRADED)
        reader.reads().contexts.single().failure.assert().isEqualTo(TopologyReadFailure.NOT_RECORDED)
        reader.stop()
    }

    @Test
    fun `console view-store router should work with or without a ReactorResourceFactory bean`() {
        val configuration = OpsConfiguration()
        val lifecycle = configuration.opsRelayLifecycle()
        val factory = ReactorResourceFactory().apply {
            isUseGlobalResources = false
            afterPropertiesSet()
        }
        try {
            listOf<ReactorResourceFactory?>(null, factory).forEach { resourceFactory ->
                val provider = mockk<ObjectProvider<ReactorResourceFactory>> {
                    every { ifAvailable } returns resourceFactory
                }
                configuration.opsConsoleViewStoreRouter(
                    ConsoleProperties(),
                    provider,
                    StandardEnvironment(),
                    lifecycle,
                ).assert().isNotNull()
            }
        } finally {
            factory.destroy()
        }
    }

    /** A list of the parked entries over HTTP. */
    private val entriesRead =
        ReadAction.of(QueryModelRef.Snapshot(AggregateType("ops", "parked")), QueryType.LIST, QueryEntry.HTTP)
}

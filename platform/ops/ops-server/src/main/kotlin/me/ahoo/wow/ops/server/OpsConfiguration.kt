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

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.cosec.CoSecCommandAuthorizer
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.ops.server.topology.TopologyReader
import me.ahoo.wow.ops.server.topology.TopologyReadsRoute
import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.platform.console.ConsoleViewStoreRoutes
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import java.time.Clock
import kotlin.time.Duration

/**
 * The ops service's beans: who calls it, and what each caller may send.
 *
 * Who calls it: CoSec's callers, the operator the edge's resolver reads from the security context CoSec put on the
 * request, which the `cosec` profile has CoSec's gateway mode read from the identity the CoSec gateway verified and
 * forwarded (`CoSec-Identity`; only the gateway reaches the service). In development without CoSec, the host's, from
 * the `Wow-*` identity headers any client sets (`DevelopmentCallerResolver`), of which a request without a user is no
 * caller here ([requireSignedInCaller]): it is answered 401, as behind the gateway. A node outside development without
 * CoSec does not start.
 *
 * What each caller may send: no caller may forge a record ([OpsAuthorizer]); whether a caller is an operator, CoSec's
 * policies of each action when CoSec decides the requests itself (its `AuthorizationChecker`, which a service behind
 * the gateway has none of) and `wow.cosec.authorizer.enabled` is on ([CoSecCommandAuthorizer]), else the operator's
 * role among its CoSec roles ([OperatorRole]). An operator's
 * action is authorized here, as `ops.parked.Retry` and the others: the owning service runs the ledger command
 * the saga sends it through its command topic, and guards its own operator routes (`/wow/ops/parked`) itself.
 *
 * What each caller may read: a reader's role among its CoSec roles ([ReaderRole]), whoever decides the commands; a
 * caller with neither role reads nothing. Where CoSec decides the requests itself, its policies of the query routes'
 * paths decide first, at its filter, and the role is still asked: every read of the entries is narrowed to the platform
 * tenant whatever the reader's own (a fixed tenant), so CoSec's policies alone would open every tenant's entries to a
 * principal of any tenant they permit (#7510). The entries are the platform tenant's, so a caller's owner keeps none of
 * them from it.
 *
 * Where the callers are: the ops roles are platform roles ([OpsRoles.PLATFORM], [opsPlatformRoles]), so only a caller
 * of the platform's tenant, `(platform)`, where the services' ledgers publish every tenant's entries, holds one; the
 * edge refuses a caller of another tenant that does (#7510).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsoleProperties::class)
class OpsConfiguration {
    /** The records no caller may forge ([OpsAuthorizer]), refused whoever the operators are. */
    @Bean
    fun opsAuthorizer(): CommandAuthorizer = OpsAuthorizer()

    /**
     * Who the operators are: steps aside when CoSec decides ([CoSecCommandAuthorizer], its policies alone, this one
     * then having no objection); otherwise the operator role decides ([OperatorRole]).
     */
    @Bean
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun opsOperatorRole(cosec: ObjectProvider<CoSecCommandAuthorizer>): CommandAuthorizer =
        if (cosec.ifAvailable == null) OperatorRole() else CommandAuthorizer.ALLOW_ALL

    /**
     * Who reads the entries: the reader roles ([ReaderRole]), platform roles, whether or not CoSec decides; where it
     * does, its policies of the query routes' paths decide before them (see the class).
     */
    @Bean
    fun opsReaderRole(): ReadAuthorizer = ReaderRole()

    /**
     * Who calls the service routes this service serves, the ops context's own (such as `GET /ops/topology-reads`) and
     * the framework's (`GET /wow/ops/subscriptions`): [OpsRoles.READERS].
     */
    @Bean
    fun opsRouteAuthorizer(): ServiceRouteAuthorizer = OpsRouteAuthorizer()

    /** The service's roles, declared platform roles: the edge refuses a caller of another tenant that holds one. */
    @Bean
    fun opsPlatformRoles(): PlatformRoles = OpsRoles.PLATFORM

    /**
     * Periodically pulls each listed peer's Manifest (`wow.peers.<context>` with `contract: manifest`), together with
     * this ops service's own [manifest], and records them in `ops.topology`.
     */
    @Bean
    @OptIn(InternalWowApi::class)
    fun opsTopologyReader(
        manifest: ObjectProvider<Manifest>,
        client: ObjectProvider<WowClient>,
        commands: ObjectProvider<CommandClient>,
        node: ObjectProvider<ServiceNode>,
        clock: ObjectProvider<Clock>,
        environment: Environment,
    ): TopologyReader = newTopologyReader(
        manifest = manifest,
        client = client,
        commands = commands,
        launch = { loop, round -> node.getObject().launchWorker(loop, round) },
        standby = { node.ifAvailable?.standby == true },
        clock = clock,
        environment = environment,
    )

    /** `GET /ops/topology-reads`: in-memory freshness of each context's last good Manifest read on this ops node. */
    @Bean
    fun opsTopologyReadsRoute(reader: TopologyReader): TopologyReadsRoute = TopologyReadsRoute(reader::reads)

    /** `opsTopology`: `UNKNOWN` before first read, `UP` when all contexts read cleanly, `DEGRADED` naming failing ones. */
    @Bean
    fun opsTopologyHealthIndicator(reader: TopologyReader): HealthIndicator = HealthIndicator { reader.health() }

    /** Shutdown signal aborting open view-store relay streams after the web server stops. */
    @Bean
    fun opsRelayLifecycle(): RelayLifecycle = RelayLifecycle()

    /**
     * Runtime console configuration (`GET /console-config.json`) and, when enabled with an upstream URL, the
     * server-side `/view-store/...` relay.
     */
    @Bean
    fun opsConsoleViewStoreRouter(
        consoleProperties: ConsoleProperties,
        resourceFactory: ObjectProvider<ReactorResourceFactory>,
        environment: Environment,
        lifecycle: RelayLifecycle,
    ): RouterFunction<ServerResponse> = ConsoleViewStoreRoutes.router(
        consoleProperties,
        RelayHttpClients.webClient(
            responseTimeout = consoleProperties.viewStore.timeout,
            resourceFactory = resourceFactory.ifAvailable,
        ),
        environment,
        lifecycle,
    )

    companion object {
        private const val DEFAULT_SERVICE = "ops-service"

        @Suppress("LongParameterList")
        internal fun newTopologyReader(
            manifest: ObjectProvider<Manifest>,
            client: ObjectProvider<WowClient>,
            commands: ObjectProvider<CommandClient>,
            launch: (loop: String, round: suspend () -> Boolean) -> kotlinx.coroutines.Job,
            standby: () -> Boolean = { false },
            clock: ObjectProvider<Clock>,
            environment: Environment,
            interval: Duration = TopologyReader.DEFAULT_INTERVAL,
            retryInterval: Duration = TopologyReader.DEFAULT_RETRY_INTERVAL,
        ): TopologyReader {
            val service = manifest.ifAvailable?.service?.name?.takeIf { it.isNotBlank() }
                ?: environment.getProperty("spring.application.name")?.takeIf { it.isNotBlank() }
                ?: DEFAULT_SERVICE
            val caller = Caller.ofService(service, Caller.PLATFORM_TENANT)
            return TopologyReader(
                ownManifest = { manifest.ifAvailable },
                peerContexts = { client.ifAvailable?.manifestPeers.orEmpty() },
                readPeer = { context -> client.getObject().manifestOf(context, caller) },
                sync = { context, command ->
                    val result = commands.getObject().of(caller).wait(command, context) {
                        wait(WaitPlan.SNAPSHOT)
                    }
                    check(result.status == CommandResult.Status.SUCCEEDED) {
                        "SyncTopology for context '$context' ended as ${result.status}" +
                            result.error?.message?.let { ": $it" }.orEmpty()
                    }
                },
                launch = launch,
                standby = standby,
                interval = interval,
                retryInterval = retryInterval,
                clock = clock.ifAvailable ?: Clock.systemUTC(),
            )
        }

        /**
         * Requires a signed-in caller: in development, a request without a user is no caller here
         * ([DevelopmentCallerResolver] gives the anonymous one), so the edge answers it 401 on every route, as CoSec's
         * resolver has it answered, and the console asks who calls. The health probes and the console's assets are
         * not the edge's routes, and answer without a caller.
         */
        @Bean
        @JvmStatic
        fun requireSignedInCaller(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is DevelopmentCallerResolver) SignedInCallerResolver(bean) else bean
        }
    }
}

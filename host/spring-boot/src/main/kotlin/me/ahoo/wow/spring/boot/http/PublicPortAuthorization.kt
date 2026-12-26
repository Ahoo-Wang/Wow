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

package me.ahoo.wow.spring.boot.http

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import me.ahoo.wow.spring.boot.security.CoSecDecision
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.Environment

/**
 * Who authenticates ([callers]) and authorizes what the public port serves, stated by the time it starts; [routes] are
 * the node's [ServiceRouteAuthorizer]s, in their order.
 *
 * Outside development, unless CoSec decides the requests ([CoSecDecision]), the application states an authorizer of
 * each kind the port serves, or the node does not start:
 *
 * - commands: a [CommandAuthorizer] that speaks of more than Wow's operational commands, so
 *   [CommandAuthorizer.operational] ones alone do not state it;
 * - reads: a [ReadAuthorizer]; one other than [ReadAuthorizer.ALLOW_ALL] with the query plane on, which asks it;
 * - service routes, where the Manifest has any: a [ServiceRouteAuthorizer].
 *
 * The type's `ALLOW_ALL` as a bean states that a kind is open to everyone, or decided by another gateway.
 */
@InternalWowApi
class PublicPortAuthorization(
    val callers: CallerResolver,
    val routes: List<ServiceRouteAuthorizer>,
) {
    @InternalWowApi
    companion object {
        /** Development is the one exemption, so its key is the one a refusal names. */
        private const val KEY = "wow.dev-profiles"

        /** The authorization of the node's public port, or a refusal of the start naming every kind unstated. */
        fun of(
            development: DevelopmentMode,
            manifest: Manifest,
            environment: Environment,
            beans: ListableBeanFactory,
            callers: CallerResolver,
            commands: ObjectProvider<CommandAuthorizer>,
            reads: ObjectProvider<ReadAuthorizer>,
            queries: ObjectProvider<HttpQueries>,
            routes: ObjectProvider<ServiceRouteAuthorizer>,
        ): PublicPortAuthorization {
            val authorization = PublicPortAuthorization(callers, routes.orderedStream().toList())
            if (development.active || CoSecDecision.decides(environment, beans)) {
                return authorization
            }
            val unstated = listOfNotNull(
                unstatedCommands(commands.orderedStream().toList()),
                unstatedReads(reads.orderedStream().toList(), queries),
                unstatedRoutes(manifest, authorization.routes),
            )
            configCheck(unstated.isEmpty(), KEY, null, fixOf(unstated)) { reasonOf(unstated) }
            return authorization
        }

        private fun unstatedCommands(authorizers: List<CommandAuthorizer>): Unstated? {
            if (!authorizers.all(CommandAuthorizer::isOperationalOnly)) {
                return null
            }
            val note = if (authorizers.isEmpty()) {
                ""
            } else {
                " CommandAuthorizer.operational decides Wow's operational commands alone."
            }
            return Unstated("commands", "a CommandAuthorizer bean", note)
        }

        private fun unstatedReads(
            authorizers: List<ReadAuthorizer>,
            queries: ObjectProvider<HttpQueries>,
        ): Unstated? {
            val stated = authorizers.isNotEmpty() &&
                (authorizers.any { it === ReadAuthorizer.ALLOW_ALL } || queries.getIfAvailable()?.reads != null)
            if (stated) {
                return null
            }
            val note = if (authorizers.isEmpty()) {
                ""
            } else {
                " A ReadAuthorizer is asked only with the query plane on (wow.query.enabled)."
            }
            return Unstated("reads", "a ReadAuthorizer bean", note)
        }

        private fun unstatedRoutes(manifest: Manifest, authorizers: List<ServiceRouteAuthorizer>): Unstated? =
            if (authorizers.isEmpty() && manifest.contexts.any { it.routes.isNotEmpty() }) {
                Unstated("service routes", "a ServiceRouteAuthorizer bean")
            } else {
                null
            }

        private fun reasonOf(unstated: List<Unstated>): String =
            "Nothing says who authorizes the ${unstated.map { it.kind }.inProse()} of the public port, and the node " +
                "is not in development (no profile of wow.dev-profiles): every caller would be allowed." +
                unstated.joinToString("") { it.note }

        private fun fixOf(unstated: List<Unstated>): String =
            "Give ${unstated.map { it.bean }.inProse()}; or let CoSec decide in this service " +
                "(cosec.pipeline.mode=enforce); or set wow.cosec.mode=gateway behind a CoSec gateway; or, where " +
                "another gateway decides or the port is open to everyone, register the type's ALLOW_ALL as its " +
                "bean. For a local run, activate a profile of wow.dev-profiles (dev)."

        private fun List<String>.inProse(): String =
            if (size < 2) joinToString() else "${dropLast(1).joinToString()} and ${last()}"
    }

    /** A kind of the public port that no authorizer of the application's speaks for, and the [bean] that would. */
    private class Unstated(val kind: String, val bean: String, val note: String = "")
}

/**
 * The node's [PublicPortAuthorization], which the public routes are built with. Never lazy, so it runs at startup
 * before the node starts whatever `spring.main.lazy-initialization` says (#6851), after [CallerResolver] is resolved.
 */
@Configuration(proxyBeanMethods = false)
@InternalWowApi
class NodePublicPortAuthorization {
    @Bean
    @Lazy(false)
    @InternalWowApi
    fun wowPublicPortAuthorization(
        development: DevelopmentMode,
        manifest: Manifest,
        environment: Environment,
        beans: ListableBeanFactory,
        callers: CallerResolver,
        commands: ObjectProvider<CommandAuthorizer>,
        reads: ObjectProvider<ReadAuthorizer>,
        queries: ObjectProvider<HttpQueries>,
        routes: ObjectProvider<ServiceRouteAuthorizer>,
    ): PublicPortAuthorization = PublicPortAuthorization.of(
        development,
        manifest,
        environment,
        beans,
        callers,
        commands,
        reads,
        queries,
        routes,
    )
}

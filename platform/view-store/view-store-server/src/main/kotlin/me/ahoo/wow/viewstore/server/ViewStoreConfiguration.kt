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

package me.ahoo.wow.viewstore.server

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessScope
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.spring.boot.query.QueryProperties
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.preferences.ViewPreferencesState
import me.ahoo.wow.viewstore.domain.preferences.ViewPreferencesStateAccess
import me.ahoo.wow.viewstore.domain.view.SharedBoardReferences
import me.ahoo.wow.viewstore.domain.view.ViewReads
import me.ahoo.wow.viewstore.domain.view.ViewState
import me.ahoo.wow.viewstore.domain.view.ViewStateAccess
import me.ahoo.wow.viewstore.domain.view.ViewStoreRoutes
import me.ahoo.wow.viewstore.domain.wording.DatasetWordingState
import me.ahoo.wow.viewstore.domain.wording.DatasetWordingStateAccess
import me.ahoo.wow.viewstore.server.system.ConfiguredSystemViews
import me.ahoo.wow.viewstore.server.system.StoredSystemViews
import me.ahoo.wow.viewstore.server.system.ViewStoreProperties
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/**
 * The view store's beans: its callers, its write rules, its derived ids, its access policies and the application its
 * reads need, the board lookup, the system views and the handlers of its own routes.
 *
 * Its access policies: a view, preferences or a wording is read and changed by its owner, in its space (the default
 * rule, which a policy replaces, so each says so), within the caller's application ([ViewStateAccess.APP_ID] and the
 * others' `appId`), named as the domain stores it ([ViewApps.appOf]). So what a caller may not see is answered exactly
 * like something that does not exist, to a read and to a command that creates nothing. A derived command has no caller
 * for a policy to ask, whether a topic or another service's call brings it: the domain's own check keeps it to the
 * application it carries, and refuses it without one. A dataset wording belongs to its tenant: no owner is compared.
 * Preferences and a wording are kept to the caller's exact space, those of no space for a caller that names none
 * (#8976). A caller's read ([ViewStoreApps]) or write ([ViewStoreAuthorizer]) without an application is refused.
 *
 * Its callers: CoSec's, the user, its roles and the app of its scope, which the edge's resolver reads from the
 * security context CoSec put on the request, which the `cosec` profile has CoSec's gateway mode read from the identity
 * the CoSec gateway verified and forwarded (`CoSec-Identity`, the app the gateway decided the request in). In
 * development without CoSec, the host's, from the `Wow-*`
 * identity headers any client sets (`DevelopmentCallerResolver`; a user acts as an owner with `Wow-Owner`, in the
 * application `Wow-App` names); a request without a user is the anonymous caller, which reads the reserved owners'
 * views. Either is behind the view store's reserved owners ([ReservedScopeCallers]). A node
 * outside development without CoSec does not start.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ViewStoreProperties::class)
class ViewStoreConfiguration {
    @Bean
    fun viewStoreAuthorizer(): CommandAuthorizer = ViewStoreAuthorizer()

    /**
     * The reserved owners' targets, which any caller names ([ReservedScopeCallers]) and which reach nothing else: the
     * service's policy, the same on every node (#7333).
     */
    @Bean
    @OptIn(ExperimentalWowApi::class)
    fun viewStoreReservedTargets(): ReservedTargets = ViewStoreRoles.RESERVED_TARGETS

    /** The system writer, a declared platform role: the edge refuses a caller of another tenant that holds it. */
    @Bean
    fun viewStorePlatformRoles(): PlatformRoles = ViewStoreRoles.PLATFORM

    @Bean
    fun preferencesTarget(): CommandTransformer = PreferencesTarget()

    @Bean
    fun wordingTarget(): CommandTransformer = WordingTarget()

    @Bean
    fun wordingClearTarget(): CommandTransformer = WordingClearTarget()

    @Bean
    fun viewStoreApps(): ReadAuthorizer = ViewStoreApps()

    // region access
    @Bean
    fun viewAccess(): AccessPolicy<ViewState> = accessPolicy {
        readWrite { caller -> allOf(ViewStateAccess.APP_ID eq ViewApps.appOf(caller), ownerAndSpace(caller)) }
    }

    /** Preferences are one per space: a caller sees one stream of a definition, the one whose id it derives. */
    @Bean
    fun preferencesAccess(): AccessPolicy<ViewPreferencesState> = accessPolicy {
        readWrite { caller ->
            allOf(
                ViewPreferencesStateAccess.APP_ID eq ViewApps.appOf(caller),
                ownerAndSpace(caller),
                exactSpace(ViewPreferencesStateAccess.SPACE, caller),
            )
        }
    }

    /** A wording is one per space, as preferences are: a caller sees one stream of a dataset. */
    @Bean
    fun wordingAccess(): AccessPolicy<DatasetWordingState> = accessPolicy {
        readWrite { caller ->
            allOf(
                DatasetWordingStateAccess.APP_ID eq ViewApps.appOf(caller),
                ownerAndSpace(caller),
                exactSpace(DatasetWordingStateAccess.SPACE, caller),
            )
        }
    }

    /** The aggregates of [caller]'s exact space, or of none when it names none (the default rule then compares none). */
    private fun <S : Any> AccessScope<S>.exactSpace(space: AccessAttribute.Single<S, String>, caller: Caller) =
        caller.scope.spaceId?.let { space eq it } ?: space.isNull()
    // endregion

    /** Looks the queries up on use: they are built with the node, which this binding is part of. */
    @Bean
    fun sharedBoardReferences(queries: ObjectProvider<NodeQueryApi>): SharedBoardReferences =
        QueriedBoardReferences { queries.getObject() }

    /** `wow.view-store.system-views`, checked at startup. */
    @Bean
    fun configuredSystemViews(properties: ViewStoreProperties): ConfiguredSystemViews =
        ConfiguredSystemViews(properties.systemViews)

    @Bean
    fun storedSystemViews(configured: ConfiguredSystemViews, queries: ObjectProvider<NodeQueryApi>): StoredSystemViews =
        StoredSystemViews(configured) { queries.ifAvailable }

    @Bean
    fun viewReads(systemViews: StoredSystemViews, queries: ObjectProvider<NodeQueryApi>): ViewReads =
        QueriedViewReads(systemViews) { queries.ifAvailable }

    /**
     * Refuses to start a node whose snapshot queries the view store cannot read its aggregates through: every read of
     * a view and every claim would be refused. Checked once the beans are there, before the node takes a request.
     */
    @Bean
    fun viewStoreQueriesServed(
        queries: ObjectProvider<NodeQueryApi>,
        backends: ObjectProvider<HostBackends>,
    ): SmartInitializingSingleton = SmartInitializingSingleton {
        ViewSnapshots { queries.ifAvailable }.requireServed(
            memoryBackend = backends.ifAvailable?.type == MEMORY_BACKEND
        )
    }

    /** The handlers of the view store's service routes, which Wow's routes mount from the Manifest. */
    @Bean
    fun viewStoreRoutes(reads: ViewReads): ViewStoreRoutes = ViewStoreRoutes(reads)

    /** Authoritative capability probe (`GET /view-store/capabilities`) mounted from the Manifest. */
    @Bean
    @OptIn(InternalWowApi::class)
    fun viewStoreCapabilitiesRoute(
        queryProperties: ObjectProvider<QueryProperties>,
        environment: Environment,
    ): ViewStoreCapabilitiesRoute {
        val properties = queryProperties.ifAvailable ?: QueryProperties.of(environment)
        val limits = ViewStoreCapabilityLimits(maxPageSize = properties.budgets.http.maxPageSize.takeIf { it > 0 })
        return ViewStoreCapabilitiesRoute(limits)
    }

    companion object {
        /** The type of the stores in memory, as `wow.backend` names it. */
        private const val MEMORY_BACKEND = "memory"

        /**
         * Puts CoSec's callers, or the host's in development ([DevelopmentCallerResolver]), behind the view store's
         * reserved owners ([ReservedScopeCallers]).
         */
        @Bean
        @JvmStatic
        @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
        fun reservedScopeCallers(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is CoSecCallerResolver || bean is DevelopmentCallerResolver) {
                    ReservedScopeCallers(bean as CallerResolver)
                } else {
                    bean
                }
        }
    }
}

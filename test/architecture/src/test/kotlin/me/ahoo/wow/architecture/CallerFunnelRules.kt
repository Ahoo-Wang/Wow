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

package me.ahoo.wow.architecture

import java.io.File

/**
 * Keeps public-port caller authentication funneled through `Authenticator` / `PublicCallers` (#10499):
 *
 * - [callerResolverCalls]: direct calls to `CallerResolver.resolve` appear only in [ALLOWED_CALLER_RESOLVER_CALLS]
 *   (the public/internal authenticators, `PublicCallers`, internal-port chains, and `DecoratingCallerResolver`
 *   wrappers), never in application or platform routes/filters which must ask `PublicCallers`.
 * - [coRouters]: Spring WebFlux `coRouter` (and `router` DSL) definitions appear only in [ALLOWED_CO_ROUTERS], each
 *   audited for caller authentication.
 * - [routerFunctionsRoutes]: `RouterFunctions.route` definitions appear only in [ALLOWED_ROUTER_FUNCTIONS_ROUTES],
 *   each audited for caller authentication.
 */
object CallerFunnelRules {
    /** Projects whose main Kotlin and Java sources are audited: modules, platform servers, and examples. */
    val PROJECTS: List<WowProject> =
        ArchitectureRules.MODULES + ArchitectureRules.PLATFORM_SERVERS + ArchitectureRules.EXAMPLES

    /** Production files allowed to invoke `CallerResolver.resolve`, each with why it stands outside `PublicCallers`. */
    val ALLOWED_CALLER_RESOLVER_CALLS: Map<String, String> = mapOf(
        "edge/http/src/main/kotlin/me/ahoo/wow/http/caller/Authenticator.kt" to
            "Wow's own route authenticator, feeding verifyCaller",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/caller/PublicCallers.kt" to
            "the public-port caller bean, feeding verifyCaller",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/PeerReadRoutes.kt" to
            "internal port peer-read service identity resolution",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/WowRoutes.kt" to
            "internal port callRoutes anonymous fallback before Authenticator",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/internal/AccessResolveRoutes.kt" to
            "internal port access-resolve route, feeding verifyCaller",
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/http/NodeInternalPort.kt" to
            "internal port composite CallerResolver chain",
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/security/CoSecAutoConfiguration.kt" to
            "CoSecAccessResolveCallerResolver delegating over forwarded CoSec-Identity",
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/security/DecoratingCallerResolver.kt" to
            "SignedInCallerResolver decorator delegating to decorated",
        "platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/ReservedScopeCallers.kt" to
            "ReservedScopeCallers decorator delegating to decorated",
    )

    /** Production files allowed to build functional routes with `coRouter` / `router`, each with how it authenticates. */
    val ALLOWED_CO_ROUTERS: Map<String, String> = mapOf(
        "edge/http/src/main/kotlin/me/ahoo/wow/http/bff/FederatedDatasetBff.kt" to
            "federated dataset BFF forwarding caller headers to upstream services",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/internal/AccessResolveRoutes.kt" to
            "internal port access-resolve route, authenticated via verifyCaller",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/ops/ParkedRoutes.kt" to
            "operator parked-entry routes, authenticated via Authenticator.public",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/ops/QueryIndexRoutes.kt" to
            "operator query-index routes, authenticated via Authenticator.public",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/ops/ScheduleOpsRoutes.kt" to
            "operator schedule routes, authenticated via Authenticator.public",
        "edge/http/src/main/kotlin/me/ahoo/wow/http/ops/SubscriptionRoutes.kt" to
            "operator subscription routes on the public port, authenticated via Authenticator.public",
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
            "DatasetPublicationsRoute.kt" to
            "analytics catalog publications feed, authenticated via PublicCallers",
        "platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/" +
            "ViewStoreCapabilities.kt" to
            "view store capabilities route, authenticated via PublicCallers",
        "test/test-spring-boot/src/main/kotlin/me/ahoo/wow/test/server/FakePeer.kt" to
            "in-process fake peer server for tests",
    )

    /** Production files allowed to call `RouterFunctions.route`, each with why it sits outside `wowRouter`. */
    val ALLOWED_ROUTER_FUNCTIONS_ROUTES: Map<String, String> = mapOf(
        "edge/http/src/main/kotlin/me/ahoo/wow/http/SuspendRoutes.kt" to
            "Wow's own wowRouter builder",
        "platform/analytics/insights/server/src/main/kotlin/me/ahoo/wow/analytics/insights/server/" +
            "AnalyticsInsightsConfiguration.kt" to
            "unauthenticated empty dataset directory fallback and static SPA index.html fallback",
        "platform/console-relay/src/main/kotlin/me/ahoo/wow/platform/console/ConsoleViewStoreRoutes.kt" to
            "unauthenticated console-config.json and header-checked /view-store upstream relay",
    )

    private val CALLER_PACKAGE = Regex("""\bpackage\s+me\.ahoo\.wow\.http\.caller\b""")
    private val CALLER_RESOLVER_MENTION = Regex("""\b(?:\w*CallerResolver|ReservedScopeCallers)\b""")
    private val CALLER_PACKAGE_WILDCARD = Regex("""\bimport\s+me\.ahoo\.wow\.http\.caller\.\*""")
    private val RESOLVE_DECL = Regex("""\bfun\s+resolve\s*\(""")
    private val RESOLVE_CALL = Regex("""(?:\.\s*resolve\s*\(|::\s*resolve\b|(?<![\w:.])resolve\s*\()""")
    private val CO_ROUTER = Regex(
        """(?:\bcoRouter\s*[({]|\bimport\s+org\.springframework\.web\.reactive\.function\.server\.(?:coRouter|router)\b)""",
    )
    private val ROUTER_FUNCTIONS_ROUTE = Regex(
        """(?:\bRouterFunctions\s*(?:\.\s*route\s*\(|::\s*route\b)|""" +
            """\bimport\s+org\.springframework\.web\.reactive\.function\.server\.RouterFunctions\s+as\b|""" +
            """\bimport\s+(?:static\s+)?org\.springframework\.web\.reactive\.function\.server\.RouterFunctions\.""" +
            """(?:route\b|\*))""",
    )

    /** Production files in [projects] that invoke `CallerResolver.resolve`. */
    fun callerResolverCalls(repositoryRoot: File, projects: List<WowProject> = PROJECTS): Set<String> =
        sources(repositoryRoot, projects).mapNotNull { (path, code) ->
            path.takeIf { mentionsCallerResolver(code) && callsResolve(code) }
        }.toSet()

    /** Production files in [projects] that use `coRouter` or the WebFlux `router` DSL. */
    fun coRouters(repositoryRoot: File, projects: List<WowProject> = PROJECTS): Set<String> =
        sources(repositoryRoot, projects).mapNotNull { (path, code) ->
            path.takeIf { CO_ROUTER.containsMatchIn(code) }
        }.toSet()

    /** Production files in [projects] that use `RouterFunctions.route`. */
    fun routerFunctionsRoutes(repositoryRoot: File, projects: List<WowProject> = PROJECTS): Set<String> =
        sources(repositoryRoot, projects).mapNotNull { (path, code) ->
            path.takeIf { ROUTER_FUNCTIONS_ROUTE.containsMatchIn(code) }
        }.toSet()

    private fun mentionsCallerResolver(code: String): Boolean =
        CALLER_PACKAGE.containsMatchIn(code) ||
            CALLER_RESOLVER_MENTION.containsMatchIn(code) ||
            CALLER_PACKAGE_WILDCARD.containsMatchIn(code)

    private fun callsResolve(code: String): Boolean =
        RESOLVE_CALL.containsMatchIn(code.replace(RESOLVE_DECL, "fun _decl("))

    private fun sources(repositoryRoot: File, projects: List<WowProject>): List<Pair<String, String>> =
        projects.flatMap { project ->
            listOf("src/main/kotlin", "src/main/java")
                .map { File(repositoryRoot, "${project.dir}/$it") }
                .filter { it.isDirectory }
                .flatMap { root ->
                    root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                }
        }.sortedBy { it.path }.map { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            val code = ArchitectureRules.stripCommentsAndStrings(file.readText(), kotlin = file.extension == "kt")
            path to code
        }
}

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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.architecture.ArchitectureFixtures.writeSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Guards [CallerFunnelRules] (#10499): direct `CallerResolver.resolve` calls, `coRouter` blocks, and
 * `RouterFunctions.route` builders appear only in their explicitly listed files.
 */
class CallerFunnelRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `CallerResolver resolve should appear only in listed files`() {
        val found = CallerFunnelRules.callerResolverCalls(repositoryRoot)
        (found - CallerFunnelRules.ALLOWED_CALLER_RESOLVER_CALLS.keys).assert()
            .describedAs("Use PublicCallers instead of calling CallerResolver.resolve directly, or list with a reason")
            .isEmpty()
        (CallerFunnelRules.ALLOWED_CALLER_RESOLVER_CALLS.keys - found).assert()
            .describedAs("Listed files that no longer call CallerResolver.resolve")
            .isEmpty()
    }

    @Test
    fun `coRouter should appear only in listed files`() {
        val found = CallerFunnelRules.coRouters(repositoryRoot)
        (found - CallerFunnelRules.ALLOWED_CO_ROUTERS.keys).assert()
            .describedAs("Unlisted coRouter route definition")
            .isEmpty()
        (CallerFunnelRules.ALLOWED_CO_ROUTERS.keys - found).assert()
            .describedAs("Listed files that no longer use coRouter")
            .isEmpty()
    }

    @Test
    fun `RouterFunctions route should appear only in listed files`() {
        val found = CallerFunnelRules.routerFunctionsRoutes(repositoryRoot)
        (found - CallerFunnelRules.ALLOWED_ROUTER_FUNCTIONS_ROUTES.keys).assert()
            .describedAs("Unlisted RouterFunctions.route definition")
            .isEmpty()
        (CallerFunnelRules.ALLOWED_ROUTER_FUNCTIONS_ROUTES.keys - found).assert()
            .describedAs("Listed files that no longer use RouterFunctions.route")
            .isEmpty()
    }

    @Test
    fun `rule catches unlisted CallerResolver resolve, coRouter, and RouterFunctions route and ignores comments`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/BypassFilter.kt",
            """
            package me.ahoo.wow.spring.boot
            import me.ahoo.wow.http.caller.CallerResolver
            import org.springframework.web.reactive.function.server.ServerRequest
            suspend fun bypass(resolver: CallerResolver, request: ServerRequest) = resolver.resolve(request)
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.HTTP.dir,
            "me/ahoo/wow/http/MethodRefBypass.kt",
            """
            package me.ahoo.wow.http
            import me.ahoo.wow.http.caller.CallerResolver
            fun ref(resolver: CallerResolver) = resolver::resolve
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/CustomCoRouter.kt",
            """
            package me.ahoo.wow.spring.boot
            import org.springframework.web.reactive.function.server.coRouter
            fun routes() = coRouter { GET("/a") { TODO() } }
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/AliasedCoRouter.kt",
            """
            package me.ahoo.wow.spring.boot
            import org.springframework.web.reactive.function.server.coRouter as customRouter
            fun routes() = customRouter { GET("/b") { TODO() } }
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/CustomRouterFunctions.kt",
            """
            package me.ahoo.wow.spring.boot
            import org.springframework.web.reactive.function.server.RouterFunctions
            fun routes() = RouterFunctions.route().build()
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/ResolverImplOnly.kt",
            """
            package me.ahoo.wow.spring.boot
            import me.ahoo.wow.api.caller.Caller
            import me.ahoo.wow.http.caller.CallerResolver
            import org.springframework.web.reactive.function.server.ServerRequest
            /** Mentions resolver.resolve(request), coRouter { }, and RouterFunctions.route() in KDoc only. */
            class ResolverImplOnly : CallerResolver {
                val doc = "resolver.resolve(request) coRouter { } RouterFunctions.route()"
                override suspend fun resolve(request: ServerRequest): Caller = Caller.ANONYMOUS
            }
            """.trimIndent(),
        )

        CallerFunnelRules.callerResolverCalls(root).assert().containsExactlyInAnyOrder(
            "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/BypassFilter.kt",
            "${ArchitectureRules.HTTP.dir}/src/main/kotlin/me/ahoo/wow/http/MethodRefBypass.kt",
        )
        CallerFunnelRules.coRouters(root).assert().containsExactlyInAnyOrder(
            "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/CustomCoRouter.kt",
            "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/AliasedCoRouter.kt",
        )
        CallerFunnelRules.routerFunctionsRoutes(root).assert().containsExactlyInAnyOrder(
            "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/CustomRouterFunctions.kt",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}

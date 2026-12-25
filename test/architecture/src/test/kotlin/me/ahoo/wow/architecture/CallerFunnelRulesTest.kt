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
 * Guards [CallerFunnelRules] (#10499): direct `CallerResolver.resolve` calls, `coRouter`/`router` blocks, and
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
    fun `rule catches unlisted CallerResolver resolve forms and ignores comments and impls`(
        @TempDir root: File,
    ) {
        val imports = "import me.ahoo.wow.http.caller.CallerResolver\n" +
            "import org.springframework.web.reactive.function.server.ServerRequest\n"
        val samples = listOf(
            "BypassFilter.kt" to "${imports}suspend fun f(r: CallerResolver, req: ServerRequest) = r.resolve(req)",
            "MethodRefBypass.kt" to "${imports}fun f(r: CallerResolver) = r::resolve",
            "WithBypass.kt" to
                "${imports}suspend fun f(r: CallerResolver, req: ServerRequest) = with(r) { resolve(req) }",
            "RunBypass.kt" to
                "${imports}suspend fun f(r: CallerResolver, req: ServerRequest) = r.run { resolve(req) }",
            "ExtensionBypass.kt" to "${imports}suspend fun CallerResolver.ext(r: ServerRequest) = resolve(r)",
            "ReservedScopeBypass.kt" to "import me.ahoo.wow.viewstore.server.ReservedScopeCallers\n" +
                "import org.springframework.web.reactive.function.server.ServerRequest\n" +
                "suspend fun f(r: ReservedScopeCallers, req: ServerRequest) = r.resolve(req)",
        )
        samples.forEach { (name, body) -> root.writeBoot(name, body) }
        root.writeBoot(
            "ResolverImplOnly.kt",
            "import me.ahoo.wow.api.caller.Caller\n$imports" +
                "/** Mentions resolver.resolve(request), coRouter { }, and RouterFunctions.route() in KDoc only. */\n" +
                "class ResolverImplOnly : CallerResolver {\n" +
                "    val doc = \"resolver.resolve(request) coRouter { } RouterFunctions.route()\"\n" +
                "    override suspend fun resolve(request: ServerRequest): Caller = Caller.ANONYMOUS\n" +
                "}",
        )
        CallerFunnelRules.callerResolverCalls(root).assert()
            .containsExactlyInAnyOrder(*samples.map { bootPath(it.first) }.toTypedArray())
    }

    @Test
    fun `rule catches coRouter, aliased coRouter, plain router DSL, and RouterFunctions route bypasses`(
        @TempDir root: File,
    ) {
        val coRouterSamples = listOf(
            "CustomCoRouter.kt" to "import org.springframework.web.reactive.function.server.coRouter\n" +
                "fun routes() = coRouter { GET(\"/a\") { TODO() } }",
            "AliasedCoRouter.kt" to "import org.springframework.web.reactive.function.server.coRouter as r\n" +
                "fun routes() = r { GET(\"/b\") { TODO() } }",
            "PlainRouterDsl.kt" to "import org.springframework.web.reactive.function.server.router\n" +
                "fun routes() = router { GET(\"/p\") { TODO() } }",
        )
        val routerFunctionsSamples = listOf(
            "CustomRouterFunctions.kt" to "import org.springframework.web.reactive.function.server.RouterFunctions\n" +
                "fun routes() = RouterFunctions.route().build()",
            "AliasedRouterFunctions.kt" to
                "import org.springframework.web.reactive.function.server.RouterFunctions as RF\n" +
                "fun routes() = RF.route().build()",
            "MethodRefRouterFunctions.kt" to
                "import org.springframework.web.reactive.function.server.RouterFunctions\n" +
                "val builder = RouterFunctions::route",
        )
        (coRouterSamples + routerFunctionsSamples).forEach { (name, body) -> root.writeBoot(name, body) }
        val javaPath = "${ArchitectureRules.SPRING_BOOT.dir}/src/main/java/me/ahoo/wow/spring/boot/JavaStaticRoute.java"
        File(root, javaPath).apply {
            parentFile.mkdirs()
            writeText(
                "package me.ahoo.wow.spring.boot;\n" +
                    "import static org.springframework.web.reactive.function.server.RouterFunctions.*;\n" +
                    "class JavaStaticRoute { Object r = route().build(); }\n",
            )
        }
        CallerFunnelRules.coRouters(root).assert()
            .containsExactlyInAnyOrder(*coRouterSamples.map { bootPath(it.first) }.toTypedArray())
        CallerFunnelRules.routerFunctionsRoutes(root).assert()
            .containsExactlyInAnyOrder(*(routerFunctionsSamples.map { bootPath(it.first) } + javaPath).toTypedArray())
    }

    private fun File.writeBoot(name: String, body: String) {
        writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/$name",
            "package me.ahoo.wow.spring.boot\n$body\n"
        )
    }

    private fun bootPath(name: String): String =
        "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/$name"

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}

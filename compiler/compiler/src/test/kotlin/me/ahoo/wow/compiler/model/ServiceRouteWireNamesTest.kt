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

package me.ahoo.wow.compiler.model

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.ManifestFragmentFixtures.read
import me.ahoo.wow.manifest.RouteParameterManifest
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * A service route's arguments are one per wire name per location (#9043): two `@RouteQuery` parameters of one name
 * are refused where the author wrote them, as a path variable named twice, two bodies and two `RouteCall`s are, and a
 * query parameter that shares its name with a path variable stays a route of its own two parameters (#5528).
 */
@OptIn(ExperimentalCompilerApi::class)
class ServiceRouteWireNamesTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-server",
    )

    private fun routes(vararg functions: String) = SourceFile.kotlin(
        "Storefront.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.RouteQuery
        import me.ahoo.wow.api.annotation.ServiceRoute
        import me.ahoo.wow.api.route.RouteCall

        data class Listing(val total: Int)

        class Storefront {
        ${functions.joinToString("\n\n") { it.prependIndent("    ") }}
        }
        """.trimIndent(),
    )

    @Test
    fun `two RouteQuery parameters of one wire name should be refused, naming the function and both parameters`() {
        val (_, result) = compileModel(
            "generate",
            options,
            routes(
                // Both named by the annotation (the issue's case).
                """
                @ServiceRoute(method = RouteMethod.GET, path = "listings")
                suspend fun listings(call: RouteCall, @RouteQuery("limit") first: Int?, @RouteQuery("limit") second: Int?): Listing = Listing(0)
                """.trimIndent(),
                // One named by its parameter, the other by the annotation.
                """
                @ServiceRoute(method = RouteMethod.GET, path = "offers")
                suspend fun offers(@RouteQuery limit: Int?, @RouteQuery("limit") other: Int?): Listing = Listing(0)
                """.trimIndent(),
                // Three of one name, reported once; another name of the same route is not reported.
                """
                @ServiceRoute(method = RouteMethod.GET, path = "pages")
                suspend fun pages(@RouteQuery("page") a: Int?, @RouteQuery("page") b: Int?, @RouteQuery("page") c: Int?, @RouteQuery size: Int?): Listing = Listing(0)
                """.trimIndent(),
            ),
        )
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "service route Storefront.listings takes the query parameter limit twice, as its parameters first " +
                    "and second; give each its own name with @RouteQuery(name)"
            )
            .contains(
                "service route Storefront.offers takes the query parameter limit twice, as its parameters limit and " +
                    "other; give each its own name with @RouteQuery(name)"
            )
        val pages = "service route Storefront.pages takes the query parameter page 3 times, as its parameters a, b and " +
            "c; give each its own name with @RouteQuery(name)"
        result.messages.split(pages).size.assert().withFailMessage { result.messages }.isEqualTo(2)
        result.messages.assert().doesNotContain("query parameter size")
    }

    @Test
    fun `a query parameter of a path variable's name should still compile, each listed once in its location`() {
        val (compilation, result) = compileModel(
            "generate",
            options,
            routes(
                """
                @ServiceRoute(method = RouteMethod.GET, path = "entries/{id}")
                suspend fun lookup(id: String, @RouteQuery("id") queryId: String?, @RouteQuery limit: Int?): Listing = Listing(0)
                """.trimIndent(),
            ),
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val parameters = read(ManifestFragmentFixtures.fragments(compilation).single())
            .contexts.single().routes.single().parameters
        parameters.map { "${it.location}:${it.name}" }.assert()
            .containsExactly("PATH:id", "QUERY:id", "QUERY:limit")
        parameters.first().location.assert().isEqualTo(RouteParameterManifest.Location.PATH)
    }
}

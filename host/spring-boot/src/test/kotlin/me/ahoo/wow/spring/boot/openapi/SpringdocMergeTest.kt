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

package me.ahoo.wow.spring.boot.openapi

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.Paths
import io.swagger.v3.oas.models.SpecVersion
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.tags.Tag
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.openapi.OpenApiSecurityScheme
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** How the Wow document joins springdoc's (decision D233 ①②): what is added, and what conflicts. */
class SpringdocMergeTest {
    @Test
    fun `an empty document should take every part of the Wow document`() {
        val target = OpenAPI(SpecVersion.V31)
        SpringdocMerge.merge(target, wow())
        target.paths.keys.assert().containsExactly("/shop/cart/{id}/put-item")
        target.components.schemas.keys.assert().containsExactly("wow.Problem")
        target.tags.map { it.name }.assert().containsExactly("shop.cart")
        target.security.assert().containsExactly(SecurityRequirement().addList("bearer"))
        target.info.title.assert().isEqualTo("shop-service")
        // Neither declares a dialect (UI-63): the merged document reads its schemas in OpenAPI's default.
        target.jsonSchemaDialect.assert().isNull()
    }

    @Test
    fun `a path both have should get the Wow operations beside the application's`() {
        val target = springdoc().path("/shop/cart/{cartId}/put-item", PathItem().get(Operation().operationId("app")))
        target.path("/shop/cart/{id}/put-item", PathItem().get(Operation().operationId("same")))
        SpringdocMerge.merge(target, wow())
        target.paths["/shop/cart/{id}/put-item"]!!.let {
            it.get.operationId.assert().isEqualTo("same")
            it.post.operationId.assert().isEqualTo("put")
        }
    }

    @Test
    fun `a route both define should be a conflict, its variables compared by position`() {
        val target = springdoc().path("/shop/cart/{cartId}/put-item", PathItem().post(Operation()))
        val failure = assertThrows<IllegalStateException> { SpringdocMerge.merge(target, wow()) }
        failure.message.assert().contains("POST /shop/cart/{id}/put-item is a route of both")
    }

    @Test
    fun `route normalization should erase regex constraints with nested quantifiers while keeping catch-alls distinct`() {
        val constrainedWow = OpenAPI(SpecVersion.V31)
            .info(Info().title("archive-service").version("1"))
            .paths(
                Paths()
                    .addPathItem(
                        "/archive/{kind:[a-z]+}/{year:[0-9]{4}}/items",
                        PathItem().get(Operation().operationId("byYear")),
                    )
                    .addPathItem("/files/{*rest}", PathItem().get(Operation().operationId("files"))),
            )

        // Springdoc strips regex constraints from @RestController paths; conflict must still be detected.
        val strippedSpringdoc = springdoc().path("/archive/{kind}/{year}/items", PathItem().get(Operation()))
        assertThrows<IllegalStateException> { SpringdocMerge.merge(strippedSpringdoc, constrainedWow) }
            .message.assert().contains("GET /archive/{kind:[a-z]+}/{year:[0-9]{4}}/items is a route of both")

        // Same regex constraint with nested quantifier and different variable names also conflicts.
        val nestedConflict = springdoc().path("/archive/{k:[a-z]+}/{y:[0-9]{4}}/items", PathItem().get(Operation()))
        assertThrows<IllegalStateException> { SpringdocMerge.merge(nestedConflict, constrainedWow) }
            .message.assert().contains("GET /archive/{kind:[a-z]+}/{year:[0-9]{4}}/items is a route of both")

        // Same catch-all with different variable name conflicts.
        val catchAllConflict = springdoc().path("/files/{*tail}", PathItem().get(Operation()))
        assertThrows<IllegalStateException> { SpringdocMerge.merge(catchAllConflict, constrainedWow) }
            .message.assert().contains("GET /files/{*rest} is a route of both")

        // Plain single-segment variable vs catch-all does not falsely conflict.
        val distinct = springdoc()
            .path("/files/{id}", PathItem().get(Operation().operationId("singleFile")))
        SpringdocMerge.merge(distinct, constrainedWow)
        distinct.paths.keys.assert().containsAll(
            listOf(
                "/archive/{kind:[a-z]+}/{year:[0-9]{4}}/items",
                "/files/{id}",
                "/files/{*rest}",
            ),
        )
    }

    @Test
    fun `a component both define should be kept once when equal, and be a conflict when not`() {
        val equal = springdoc().components(Components().addSchemas("wow.Problem", problem()))
        SpringdocMerge.merge(equal, wow())
        equal.components.schemas["wow.Problem"].assert().isEqualTo(problem())
        val other = springdoc().components(Components().addSchemas("wow.Problem", IntegerSchema()))
        assertThrows<IllegalStateException> { SpringdocMerge.merge(other, wow()) }
            .message.assert().contains("the component schemas/wow.Problem is defined differently")
    }

    @Test
    fun `the application's tags, security and info should be kept`() {
        val target = springdoc().info(Info().title("Shop").version("2"))
            .addTagsItem(Tag().name("shop.cart").description("The application's"))
            .addSecurityItem(SecurityRequirement().addList("bearer"))
        SpringdocMerge.merge(target, wow())
        target.tags.single().description.assert().isEqualTo("The application's")
        target.security.assert().hasSize(1)
        target.info.title.assert().isEqualTo("Shop")
    }

    @Test
    fun `a document of another OpenAPI version should be a conflict`() {
        val failure = assertThrows<IllegalStateException> { SpringdocMerge.merge(OpenAPI(SpecVersion.V30), wow()) }
        failure.message.assert().contains("springdoc.api-docs.version")
    }

    @Test
    fun `a Wow document without components should leave the application's untouched`() {
        val target = springdoc()
        SpringdocMerge.merge(target, wow().components(null))
        target.components.assert().isNull()
    }

    @Test
    fun `the host's security should be CoSec's bearer token for CoSec's resolver, none otherwise`() {
        WowOpenApiSecurity.of(CallerResolver.ANONYMOUS).assert().isEqualTo(WowOpenApiSecurity.NONE)
        WowOpenApiSecurity.of(DevelopmentCallerResolver()).assert().isEqualTo(WowOpenApiSecurity.DEVELOPMENT)
        // Through the resolvers that decorate another: the credentials are the decorated one's.
        WowOpenApiSecurity.of(SignedInCallerResolver(SignedInCallerResolver(DevelopmentCallerResolver()))).assert()
            .isEqualTo(WowOpenApiSecurity.DEVELOPMENT)
        WowOpenApiSecurity.of(
            SignedInCallerResolver(CallerResolver.ANONYMOUS)
        ).assert().isEqualTo(WowOpenApiSecurity.NONE)
        WowOpenApiSecurity.DEVELOPMENT.schemes.keys.assert().containsExactly(
            DevelopmentHeaders.USER,
            DevelopmentHeaders.OWNER,
            DevelopmentHeaders.ROLES,
            DevelopmentHeaders.TENANT,
            DevelopmentHeaders.APP,
        )
        WowOpenApiSecurity.DEVELOPMENT.schemes.values.map { it.name }.assert()
            .isEqualTo(WowOpenApiSecurity.DEVELOPMENT.schemes.keys.toList())
        // wow-cosec's tests pin its resolver's name (CoSecCallerResolverTest).
        WowOpenApiSecurity.ofType(WowOpenApiSecurity.COSEC_CALLER_RESOLVER).assert().isEqualTo(WowOpenApiSecurity.COSEC)
        WowOpenApiSecurity.COSEC.schemes[WowOpenApiSecurity.BEARER]
            .assert().isEqualTo(OpenApiSecurityScheme.bearer("JWT", "CoSec's access token."))
        WowOpenApiSecurity.COSEC.hashCode().assert().isEqualTo(WowOpenApiSecurity.COSEC.schemes.hashCode())
        WowOpenApiSecurity.NONE.toString().assert().isEqualTo("WowOpenApiSecurity(schemes={})")
    }

    @Test
    fun `paths matching by position join under the application key and rename inline path parameters`() {
        val target = springdoc().path(
            "/a/{x}",
            PathItem().get(
                Operation().operationId("appGet").addParametersItem(pathParam("x")),
            ),
        )
        val wowDoc = OpenAPI(SpecVersion.V31)
            .info(Info().title("shop-service").version("1"))
            .paths(
                Paths().addPathItem(
                    "/a/{y}",
                    PathItem().post(
                        Operation().operationId("wowPost")
                            .addParametersItem(pathParam("y"))
                            .addParametersItem(
                                io.swagger.v3.oas.models.parameters.Parameter().`in`("header").name("y"),
                            ),
                    ),
                ),
            )
        SpringdocMerge.merge(target, wowDoc)
        target.paths.keys.assert().containsExactly("/a/{x}")
        val merged = target.paths["/a/{x}"]!!
        merged.get.operationId.assert().isEqualTo("appGet")
        merged.post.operationId.assert().isEqualTo("wowPost")
        merged.post.parameters.single { it.`in` == "path" }.name.assert().isEqualTo("x")
        // Non-path parameters with the same name are left untouched.
        merged.post.parameters.single { it.`in` == "header" }.name.assert().isEqualTo("y")
    }

    @Test
    fun `positional path join inlines renamed ref path parameters without mutating components`() {
        val target = springdoc().path(
            "/shop/cart/{cartId}/put-item",
            PathItem().get(
                Operation().operationId("appCart").addParametersItem(pathParam("cartId")),
            ),
        )
        val wowDoc = OpenAPI(SpecVersion.V31)
            .info(Info().title("shop-service").version("1"))
            .components(
                Components().addParameters(
                    "id",
                    pathParam("id").description("Aggregate id").schema(StringSchema()),
                ),
            )
            .paths(
                Paths().addPathItem(
                    "/shop/cart/{id}/put-item",
                    PathItem().post(
                        Operation().operationId("wowPut").addParametersItem(
                            io.swagger.v3.oas.models.parameters.Parameter().`$ref`("#/components/parameters/id"),
                        ),
                    ),
                ),
            )
        SpringdocMerge.merge(target, wowDoc)
        target.paths.keys.assert().containsExactly("/shop/cart/{cartId}/put-item")
        val inlined = target.paths["/shop/cart/{cartId}/put-item"]!!.post.parameters.single()
        inlined.`$ref`.assert().isNull()
        inlined.`in`.assert().isEqualTo("path")
        inlined.name.assert().isEqualTo("cartId")
        inlined.required.assert().isEqualTo(true)
        inlined.description.assert().isEqualTo("Aggregate id")
        // Shared component parameter keeps its original name for other Wow routes.
        target.components.parameters["id"]!!.name.assert().isEqualTo("id")
    }

    @Test
    fun `positional path join merges path-level parameters and leaves non-path or unresolved refs untouched`() {
        val target = springdoc().path(
            "/a/{x}/b/{z}",
            PathItem().get(Operation().operationId("appGet")),
        )
        val wowDoc = OpenAPI(SpecVersion.V31)
            .info(Info().title("shop-service").version("1"))
            .components(
                Components()
                    .addParameters("hdr", io.swagger.v3.oas.models.parameters.Parameter().`in`("header").name("x-hdr"))
                    .addParameters("first", pathParam("p1")),
            )
            .paths(
                Paths().addPathItem(
                    "/a/{p1}/b/{z}",
                    PathItem()
                        .addParametersItem(
                            io.swagger.v3.oas.models.parameters.Parameter().`$ref`("#/components/parameters/first"),
                        )
                        .addParametersItem(
                            io.swagger.v3.oas.models.parameters.Parameter().`$ref`("#/components/parameters/hdr"),
                        )
                        .addParametersItem(pathParam("z"))
                        .post(
                            Operation().operationId("wowPost")
                                .addParametersItem(pathParam("z"))
                                .addParametersItem(refParam("#/components/parameters/hdr"))
                                .addParametersItem(refParam("#/components/parameters/missing"))
                                .addParametersItem(refParam("external.json#/p")),
                        ),
                ),
            )
        SpringdocMerge.merge(target, wowDoc)
        target.paths.keys.assert().containsExactly("/a/{x}/b/{z}")
        val params = target.paths["/a/{x}/b/{z}"]!!.post.parameters
        params.count { it.`in` == "path" && it.name == "x" }.assert().isEqualTo(1)
        params.count { it.`in` == "path" && it.name == "z" }.assert().isEqualTo(1)
        params.count { it.`$ref` == "#/components/parameters/hdr" }.assert().isEqualTo(1)
        params.any { it.`$ref` == "#/components/parameters/missing" }.assert().isTrue()
        params.any { it.`$ref` == "external.json#/p" }.assert().isTrue()
    }

    @Test
    fun `regex-distinct Wow routes sharing a position stay on separate keys instead of overwriting each other`() {
        val wowDoc = OpenAPI(SpecVersion.V31)
            .info(Info().title("shop-service").version("1"))
            .paths(
                Paths()
                    .addPathItem(
                        "/shop/entries/{kind:[a-z]+}",
                        PathItem().get(Operation().operationId("byKind").addParametersItem(pathParam("kind"))),
                    )
                    .addPathItem(
                        "/shop/entries/{n:[0-9]+}",
                        PathItem().get(Operation().operationId("byNum").addParametersItem(pathParam("n"))),
                    ),
            )
        // Alone: both regex-distinct Wow GETs survive on their own keys.
        val alone = springdoc()
        SpringdocMerge.merge(alone, wowDoc)
        alone.paths.keys.assert().containsExactlyInAnyOrder("/shop/entries/{kind:[a-z]+}", "/shop/entries/{n:[0-9]+}")
        alone.paths["/shop/entries/{kind:[a-z]+}"]!!.get.operationId.assert().isEqualTo("byKind")
        alone.paths["/shop/entries/{n:[0-9]+}"]!!.get.operationId.assert().isEqualTo("byNum")

        // Beside an application POST at the same position: first Wow GET joins the app path, second stays distinct.
        val besideApp = springdoc().path(
            "/shop/entries/{id}",
            PathItem().post(Operation().operationId("appPost").addParametersItem(pathParam("id"))),
        )
        SpringdocMerge.merge(besideApp, wowDoc)
        besideApp.paths.keys.assert().containsExactlyInAnyOrder("/shop/entries/{id}", "/shop/entries/{n:[0-9]+}")
        besideApp.paths["/shop/entries/{id}"]!!.post.operationId.assert().isEqualTo("appPost")
        besideApp.paths["/shop/entries/{id}"]!!.get.operationId.assert().isEqualTo("byKind")
        besideApp.paths["/shop/entries/{id}"]!!.get.parameters.single().name.assert().isEqualTo("id")
        besideApp.paths["/shop/entries/{n:[0-9]+}"]!!.get.operationId.assert().isEqualTo("byNum")
        besideApp.paths["/shop/entries/{n:[0-9]+}"]!!.get.parameters.single().name.assert().isEqualTo("n")
    }

    @Test
    fun `exact-key Wow route merges into application path before regex-distinct sibling regardless of order`() {
        val routes = listOf(
            "/shop/entries/{code:[a-z]+}" to Operation().operationId("byCode").addParametersItem(pathParam("code")),
            "/shop/entries/{id}" to Operation().operationId("byId").addParametersItem(pathParam("id")),
        )
        listOf(routes, routes.reversed()).forEach { ordered ->
            val target = springdoc().path(
                "/shop/entries/{id}",
                PathItem().post(Operation().operationId("appPost").addParametersItem(pathParam("id"))),
            )
            val wowPaths = Paths()
            ordered.forEach { (path, op) -> wowPaths.addPathItem(path, PathItem().get(op)) }
            val wowDoc = OpenAPI(SpecVersion.V31).info(Info().title("shop-service").version("1")).paths(wowPaths)
            SpringdocMerge.merge(target, wowDoc)
            target.paths.keys.assert().containsExactlyInAnyOrder("/shop/entries/{id}", "/shop/entries/{code:[a-z]+}")
            target.paths["/shop/entries/{id}"]!!.post.operationId.assert().isEqualTo("appPost")
            target.paths["/shop/entries/{id}"]!!.get.operationId.assert().isEqualTo("byId")
            target.paths["/shop/entries/{code:[a-z]+}"]!!.get.operationId.assert().isEqualTo("byCode")
        }
    }

    private fun pathParam(name: String) =
        io.swagger.v3.oas.models.parameters.Parameter().`in`("path").name(name).required(true)

    private fun refParam(ref: String) = io.swagger.v3.oas.models.parameters.Parameter().`$ref`(ref)

    /** springdoc's document of an application without its own OpenAPI bean: its default info. */
    private fun springdoc(): OpenAPI = OpenAPI(SpecVersion.V31).info(Info().title("OpenAPI definition").version("v0"))

    private fun problem() = StringSchema().description("A problem")

    private fun wow(): OpenAPI = OpenAPI(SpecVersion.V31)
        .info(Info().title("shop-service").version("1"))
        .paths(Paths().addPathItem("/shop/cart/{id}/put-item", PathItem().post(Operation().operationId("put"))))
        .components(Components().addSchemas("wow.Problem", problem()))
        .addTagsItem(Tag().name("shop.cart"))
        .addSecurityItem(SecurityRequirement().addList("bearer"))
}

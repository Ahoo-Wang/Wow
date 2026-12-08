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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The options are a plain class (decision D216) that keeps a data class's equality, hash and string. */
class OpenApiOptionsTest {
    @Test
    fun `an option equals another with the same fields, and prints them`() {
        valueSemantics(OpenApiOptions(), OpenApiOptions(), OpenApiOptions(title = "Shop"))
        val bearer = mapOf("bearer" to OpenApiSecurityScheme.bearer())
        valueSemantics(
            OpenApiOptions().withSecuritySchemes(bearer),
            OpenApiOptions(title = OpenApiOptions.DEFAULT_TITLE).withSecuritySchemes(bearer),
            OpenApiOptions(),
        )
        OpenApiOptions().withSecuritySchemes(bearer).securitySchemes.assert().isEqualTo(bearer)
    }

    @Test
    fun `what the host adds should be its options', and a header the framework names is left to the framework`() {
        fun hosted() = OpenApiOptions(
            requestFacts = setOf("X-Region", "traceparent", "CoSec-Request-Id"),
            requestIdHeaders = listOf("CoSec-Request-Id", "Wow-Wait"),
            filterCodes = listOf("wow.request.rate-limited"),
        )
        val options = hosted()
        valueSemantics(options, hosted(), OpenApiOptions())
        options.withSecuritySchemes(emptyMap()).filterCodes.assert().containsExactly("wow.request.rate-limited")
        // A request id header first, then the facts; the framework's own parameters keep their names.
        OpenApiParameters.host(options).map { it.key }.assert().containsExactly("CoSec-Request-Id", "X-Region")
    }

    @Test
    fun `a host's header should be named once, ignoring case, and written inline when its name is no component key`() {
        val options = OpenApiOptions(
            requestFacts = linkedSetOf("if-match", "cosec-request-id", "X-Region", "x-region", "X~Region", "Wow!Tag"),
            requestIdHeaders = listOf("CoSec-Request-Id"),
        )
        val hosted = OpenApiParameters.host(options)
        // If-Match is the framework's, cosec-request-id the request id header's, x-region X-Region's.
        hosted.map { it.parameter["name"] }.assert()
            .containsExactly("CoSec-Request-Id", "X-Region", "X~Region", "Wow!Tag")
        hosted.map { it.key }.assert().containsExactly("CoSec-Request-Id", "X-Region", null, null)
        val document = ManifestOpenApi.write(EShopOpenApiSnapshotTest.manifest("catalog"), options)
        OpenApiChecks.check(document)
        val parameters = (document["components"] as Map<*, *>)["parameters"] as Map<*, *>
        parameters.keys.assert().contains("CoSec-Request-Id", "X-Region").doesNotContain("X~Region", "Wow!Tag")
    }

    @Test
    fun `a filter code the document cannot describe should be refused, naming it`() {
        val catalog = EShopOpenApiSnapshotTest.manifest("catalog")
        assertThrows<IllegalArgumentException> {
            ManifestOpenApi.write(catalog, OpenApiOptions(filterCodes = listOf("shop.no-such-code")))
        }.message.assert().contains("OpenApiOptions.filterCodes names [shop.no-such-code]")
        ManifestOpenApi.write(catalog, OpenApiOptions(filterCodes = listOf("wow.request.rate-limited")))
    }

    @Test
    fun `of should build options equal to the internal constructor, with defaults and all fields`() {
        OpenApiOptions.of().assert().isEqualTo(OpenApiOptions())
        val schemes = mapOf("bearer" to OpenApiSecurityScheme.bearer("JWT"))
        val built = OpenApiOptions.of(
            title = "Shop",
            servers = listOf("https://api.example.com"),
            datasets = false,
            manifestEndpoint = false,
            openApiEndpoint = false,
            errorStatuses = mapOf("wow.aggregate.not-found" to 410),
            securitySchemes = schemes,
            requestFacts = setOf("X-Region"),
            requestIdHeaders = listOf("CoSec-Request-Id"),
            filterCodes = listOf("wow.request.rate-limited"),
            spaceHeader = "CoSec-Space-Id",
        )
        built.assert().isEqualTo(
            OpenApiOptions(
                title = "Shop",
                servers = listOf("https://api.example.com"),
                datasets = false,
                manifestEndpoint = false,
                openApiEndpoint = false,
                errorStatuses = mapOf("wow.aggregate.not-found" to 410),
                securitySchemes = schemes,
                requestFacts = setOf("X-Region"),
                requestIdHeaders = listOf("CoSec-Request-Id"),
                filterCodes = listOf("wow.request.rate-limited"),
                spaceHeader = "CoSec-Space-Id",
            ),
        )
    }

    @Test
    fun `the host's space header should replace Wow-Space on every operation and in components`() {
        val catalog = EShopOpenApiSnapshotTest.manifest("catalog")
        val options = OpenApiOptions(
            spaceHeader = "CoSec-Space-Id",
            requestFacts = setOf("cosec-space-id", "X-Region"),
            requestIdHeaders = listOf("CoSec-Space-Id", "CoSec-Request-Id"),
        )
        valueSemantics(
            options,
            OpenApiOptions(
                spaceHeader = "CoSec-Space-Id",
                requestFacts = setOf("cosec-space-id", "X-Region"),
                requestIdHeaders = listOf("CoSec-Space-Id", "CoSec-Request-Id"),
            ),
            OpenApiOptions(),
        )
        options.withSecuritySchemes(emptyMap()).spaceHeader.assert().isEqualTo("CoSec-Space-Id")
        OpenApiParameters.host(options).map { it.key }.assert().containsExactly("CoSec-Request-Id", "X-Region")

        val document = ManifestOpenApi.write(catalog, options)
        OpenApiChecks.check(document)
        val parameters = (document["components"] as Map<*, *>)["parameters"] as Map<*, *>
        parameters.keys.assert().contains("CoSec-Space-Id").doesNotContain(WowHttpContract.SPACE_HEADER)
        val paths = document["paths"] as Map<*, *>
        paths.forEach { (path, item) ->
            (item as Map<*, *>).forEach { (method, rawOperation) ->
                val operation = rawOperation as Map<*, *>
                val names = (operation["parameters"] as List<*>).map { parameter ->
                    val map = parameter as Map<*, *>
                    val resolved = map["\$ref"]?.let { OpenApiChecks.resolve(document, it.toString()) as Map<*, *> } ?: map
                    resolved["name"]
                }
                names.assert().describedAs("$method $path").contains("CoSec-Space-Id")
                    .doesNotContain(WowHttpContract.SPACE_HEADER)
            }
        }
    }

    @Test
    fun `a space header that is no component key or collides with a fixed key should be written inline without Wow-Space`() {
        val catalog = EShopOpenApiSnapshotTest.manifest("catalog")
        val options = OpenApiOptions(spaceHeader = "X~Space", requestFacts = setOf("x~space"))
        val document = ManifestOpenApi.write(catalog, options)
        OpenApiChecks.check(document)
        val parameters = (document["components"] as Map<*, *>)["parameters"] as Map<*, *>
        parameters.keys.assert().doesNotContain(WowHttpContract.SPACE_HEADER, "X~Space")
        OpenApiParameters.host(options).assert().isEmpty()
        // A header whose name collides with a path parameter's component key ("id") stays inline too.
        val collided = ManifestOpenApi.write(catalog, OpenApiOptions(spaceHeader = OpenApiParameters.ID))
        OpenApiChecks.check(collided)
        val collidedParams = (collided["components"] as Map<*, *>)["parameters"] as Map<*, *>
        (collidedParams[OpenApiParameters.ID] as Map<*, *>)["in"].assert().isEqualTo("path")
        collidedParams.keys.assert().doesNotContain(WowHttpContract.SPACE_HEADER)
    }

    @Test
    fun `a blank or reserved space header should be refused`() {
        listOf("", " ", "X Space", "Wow-Wait", "If-Match", "traceparent").forEach { header ->
            assertThrows<IllegalArgumentException> { OpenApiOptions(spaceHeader = header) }
        }
    }

    @Test
    fun `a security scheme equals another of the same fields, and prints them`() {
        valueSemantics(
            OpenApiSecurityScheme.bearer("JWT"),
            OpenApiSecurityScheme.bearer("JWT"),
            OpenApiSecurityScheme.header("X-User"),
        )
    }

    @Test
    fun `a header security scheme should name its header`() {
        assertThrows<IllegalArgumentException> { OpenApiSecurityScheme.header(" ") }
    }

    private fun valueSemantics(value: Any, same: Any, other: Any) {
        (value == value).assert().isTrue()
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        (value == value.javaClass.simpleName).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(").isEqualTo(same.toString())
    }
}

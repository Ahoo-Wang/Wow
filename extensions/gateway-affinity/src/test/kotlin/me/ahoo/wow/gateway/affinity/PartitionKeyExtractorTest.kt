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

package me.ahoo.wow.gateway.affinity

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.wire.WowHeaders
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.route.Route
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import java.net.URI

@OptIn(ExperimentalWowApi::class)
class PartitionKeyExtractorTest {
    private fun route(
        metadata: Map<String, Any> = mapOf(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED to true),
    ): Route =
        Route.async().id("ordering").uri(URI.create("lb://eshop-ordering-service")).predicate { true }.apply {
            metadata.forEach { (k, v) -> metadata(k, v) }
        }.build()

    @Test
    fun `header syntax disambiguates slash and question mark left-to-right`() {
        val aggregateKey = PartitionKeyExtractor.parsePartitionKeyHeader("eshop-ordering.order/ord-1?v=2&x=3")
        aggregateKey.assert().isEqualTo(
            PartitionKey("eshop-ordering", "order", "ord-1?v=2&x=3", isRequestKey = false, fromHeader = true),
        )

        val requestKey = PartitionKeyExtractor.parsePartitionKeyHeader("eshop-ordering.order?req/abc/123")
        requestKey.assert().isEqualTo(
            PartitionKey("eshop-ordering", "order", "req/abc/123", isRequestKey = true, fromHeader = true),
        )
    }

    @Test
    fun `header rejects overlong, non-ASCII, whitespace, reserved context and malformed values`() {
        val maxOk = "ctx.agg/" + "a".repeat(PartitionKeyExtractor.MAX_PARTITION_KEY_LENGTH - 8)
        PartitionKeyExtractor.parsePartitionKeyHeader(maxOk).assert().isNotNull()

        val tooLong = maxOk + "b"
        PartitionKeyExtractor.parsePartitionKeyHeader(tooLong).assert().isNull()

        listOf(
            "",
            "ctx.agg/",
            "ctx.agg?",
            ".agg/id",
            "ctx./id",
            "ctxagg/id",
            "wow.order/o-1",
            "1ctx.agg/id",
            "ctx.1agg/id",
            "ctx.agg/id with space",
            "ctx.agg/id\r\n",
            "ctx.agg/id-中文",
        ).forEach { raw ->
            PartitionKeyExtractor.parsePartitionKeyHeader(raw)
                .assert().describedAs("invalid header: $raw").isNull()
        }
    }

    @Test
    fun `extract prefers Wow-Partition-Key over rawPath for unaddressed creation commands`() {
        val headers = HttpHeaders()
        headers.set(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order?req-777")
        val key = PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/submit-order",
            headers,
            route(),
        )
        key.assert().isEqualTo(
            PartitionKey("eshop-ordering", "order", "req-777", isRequestKey = true, fromHeader = true),
        )
    }

    @Test
    fun `rawPath fallback extracts 4-segment POST and 3-segment DELETE write commands`() {
        val postKey = PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-42/pay-order",
            HttpHeaders(),
            route(),
        )
        postKey.assert().isEqualTo(
            PartitionKey("eshop-ordering", "order", "ord-42", isRequestKey = false, fromHeader = false),
        )

        val lifecycleKey = PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-42/wow.lifecycle.restore-aggregate",
            HttpHeaders(),
            route(),
        )
        lifecycleKey.assert().isEqualTo(
            PartitionKey("eshop-ordering", "order", "ord-42", isRequestKey = false, fromHeader = false),
        )

        val deleteKey = PartitionKeyExtractor.extract(
            HttpMethod.DELETE,
            "/eshop-ordering/order/ord-42",
            HttpHeaders(),
            route(),
        )
        deleteKey.assert().isEqualTo(
            PartitionKey("eshop-ordering", "order", "ord-42", isRequestKey = false, fromHeader = false),
        )
    }

    @Test
    fun `extract rejects GET, queries, wow namespace, Wow-Scope, multi-value key, unaddressed POST and unsafe paths`() {
        val spoofed = HttpHeaders().apply {
            set(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/ord-1")
        }
        // GET and query/wow routes (case-insensitive) must ignore even a valid Wow-Partition-Key header.
        PartitionKeyExtractor.extract(HttpMethod.GET, "/eshop-ordering/order/ord-1/state", spoofed, route())
            .assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "/eshop-ordering/order/snapshot/query", spoofed, route())
            .assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "/eshop-ordering/order/snapshot/Query/", spoofed, route())
            .assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "/wow/dataset/eshop-ordering/orders/query", spoofed, route())
            .assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "/WOW/ops/command/run", spoofed, route())
            .assert().isNull()

        // Requests carrying Wow-Scope (including multi-line with blank first line) always fall back to RR.
        val scoped = HttpHeaders().apply {
            set(WowHeaders.SCOPE, "tenant=other")
            set(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/ord-1")
        }
        PartitionKeyExtractor.extract(HttpMethod.POST, "/eshop-ordering/order/ord-1/pay-order", scoped, route())
            .assert().isNull()

        val blankFirstLineScoped = HttpHeaders().apply {
            add(WowHeaders.SCOPE, "")
            add(WowHeaders.SCOPE, "tenant=other")
        }
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-1/pay-order",
            blankFirstLineScoped,
            route(),
        ).assert().isNull()

        // Multi-valued Wow-Partition-Key fails closed without falling back to rawPath.
        val multiPartitionKey = HttpHeaders().apply {
            add(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/ord-1")
            add(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/ord-2")
        }
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-1/pay-order",
            multiPartitionKey,
            route(),
        ).assert().isNull()

        // 3-segment POST (creation / body @AggregateId / OWNER) and unsafe path tokens fail safe to null.
        listOf(
            "/eshop-ordering/order/submit-order",
            "/eshop-ordering/order/ord%2F1/pay-order",
            "/eshop-ordering//order/ord-1/pay-order",
            "/eshop-ordering/order/../pay-order",
            "/eshop-ordering/order/./pay-order",
            "/eshop-ordering/order/ord-1;x=1/pay-order",
            "/eshop-ordering/order/ord-1/state",
            "/eshop-ordering/order/ord-1/trace",
        ).forEach { path ->
            PartitionKeyExtractor.extract(HttpMethod.POST, path, HttpHeaders(), route())
                .assert().describedAs("unsafe or non-affinity path: $path").isNull()
        }
    }

    @Test
    fun `extract honors exclude-paths and sse-enabled route metadata`() {
        val customRoute = route(
            mapOf(
                GatewayAffinityConstants.METADATA_AFFINITY_ENABLED to true,
                GatewayAffinityConstants.METADATA_EXCLUDE_PATHS to "/eshop-ordering/custom/",
                GatewayAffinityConstants.METADATA_SSE_ENABLED to false,
            ),
        )
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/custom/a/b",
            HttpHeaders(),
            customRoute,
        ).assert().isNull()

        val sseHeaders = HttpHeaders().apply {
            set(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
        }
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-1/pay-order",
            sseHeaders,
            customRoute,
        ).assert().isNull()

        // Default sse-enabled is true.
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-1/pay-order",
            sseHeaders,
            route(),
        ).assert().isNotNull()

        // sse-enabled=false still allows null headers and non-SSE Accept headers.
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-1/pay-order",
            null,
            customRoute,
        ).assert().isNotNull()
        val jsonHeaders = HttpHeaders().apply { set(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE) }
        PartitionKeyExtractor.extract(
            HttpMethod.POST,
            "/eshop-ordering/order/ord-1/pay-order",
            jsonHeaders,
            customRoute,
        ).assert().isNotNull()
    }

    @Test
    fun `PartitionKey and AffinityAttempt preserve value equality, hashCode and redacted toString`() {
        val k1 = PartitionKey("ctx", "agg", "secret-id", isRequestKey = false)
        val k2 = PartitionKey("ctx", "agg", "secret-id", isRequestKey = false, fromHeader = false)
        (k1 == k1).assert().isTrue()
        (k1.equals("other")).assert().isFalse()
        k1.assert().isEqualTo(k2)
        k1.hashCode().assert().isEqualTo(k2.hashCode())
        k1.toString().contains("secret-id").assert().isFalse()
        k1.toString().contains("context=ctx").assert().isTrue()
        k1.assert().isNotEqualTo(PartitionKey("ctx2", "agg", "secret-id", isRequestKey = false))
        k1.assert().isNotEqualTo(PartitionKey("ctx", "agg2", "secret-id", isRequestKey = false))
        k1.assert().isNotEqualTo(PartitionKey("ctx", "agg", "other-id", isRequestKey = false))
        k1.assert().isNotEqualTo(PartitionKey("ctx", "agg", "secret-id", isRequestKey = true))
        k1.assert().isNotEqualTo(PartitionKey("ctx", "agg", "secret-id", isRequestKey = false, fromHeader = true))

        val a1 = AffinityAttempt("svc", "ctx", "agg", 7, "node-1")
        val a2 = AffinityAttempt("svc", "ctx", "agg", 7, "node-1", fromHeader = false)
        val aNullNode = AffinityAttempt("svc", "ctx", "agg", 7, null)
        (a1 == a1).assert().isTrue()
        (a1.equals("other")).assert().isFalse()
        a1.assert().isEqualTo(a2)
        a1.hashCode().assert().isEqualTo(a2.hashCode())
        aNullNode.hashCode().assert().isNotEqualTo(a1.hashCode())
        a1.toString().contains("serviceId=svc").assert().isTrue()
        a1.assert().isNotEqualTo(AffinityAttempt("svc2", "ctx", "agg", 7, "node-1"))
        a1.assert().isNotEqualTo(AffinityAttempt("svc", "ctx2", "agg", 7, "node-1"))
        a1.assert().isNotEqualTo(AffinityAttempt("svc", "ctx", "agg2", 7, "node-1"))
        a1.assert().isNotEqualTo(AffinityAttempt("svc", "ctx", "agg", 8, "node-1"))
        a1.assert().isNotEqualTo(aNullNode)
        a1.assert().isNotEqualTo(AffinityAttempt("svc", "ctx", "agg", 7, "node-1", fromHeader = true))
    }

    @Test
    fun `extract and parseRawPath handle null inputs, name grammar, segment bounds and namespace edges`() {
        PartitionKeyExtractor.extract(null, "/ctx/agg/id/cmd", HttpHeaders(), route()).assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, null, HttpHeaders(), route()).assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "", HttpHeaders(), route()).assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "/wow", HttpHeaders(), route()).assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "query", HttpHeaders(), route()).assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "/a", HttpHeaders(), route()).assert().isNull()
        PartitionKeyExtractor.extract(HttpMethod.POST, "wow/a/b/c", HttpHeaders(), route()).assert().isNull()

        // Context starting with "wow" followed by non-slash is a normal context, not /wow/ namespace.
        PartitionKeyExtractor.extract(HttpMethod.POST, "/wowx/Agg_1-2/id/cmd", HttpHeaders(), route())
            .assert().isEqualTo(PartitionKey("wowx", "Agg_1-2", "id", isRequestKey = false, fromHeader = false))

        // Unsupported method, missing header separator, invalid names, extra segments, reserved DELETE & control chars.
        PartitionKeyExtractor.parseRawPath(HttpMethod.PUT, "/ctx/agg/id/cmd").assert().isNull()
        PartitionKeyExtractor.parsePartitionKeyHeader("ctx.agg_without_sep").assert().isNull()
        PartitionKeyExtractor.parseRawPath(HttpMethod.DELETE, "/ctx/agg/query").assert().isNull()
        listOf(
            "/",
            "relative/agg/id/cmd",
            "/wow/agg/id/cmd",
            "/1ctx/agg/id/cmd",
            "/ctx/1agg/id/cmd",
            "/ctx/agg\$bad/id/cmd",
            "/ctx/agg/id/cmd/extra",
            "/ctx/agg/id/cmd\u001F",
            "/ctx/agg/id/cmd\u007F",
        ).forEach { path ->
            PartitionKeyExtractor.parseRawPath(HttpMethod.POST, path)
                .assert().describedAs("rejected rawPath: $path").isNull()
        }
    }
}

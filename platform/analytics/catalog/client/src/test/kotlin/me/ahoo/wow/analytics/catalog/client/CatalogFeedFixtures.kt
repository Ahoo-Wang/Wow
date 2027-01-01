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

package me.ahoo.wow.analytics.catalog.client

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.annotation.WowSpi
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

// The analytics catalog's feed as the tests of its subscriber serve it.

internal fun feedJson(
    cursor: Long,
    incremental: Boolean = false,
    datasetsJson: String,
    next: String? = null,
): String {
    val nextJson = next?.let { "\"$it\"" } ?: "null"
    return """{"channel":"stable","cursor":$cursor,"incremental":$incremental,"datasets":[$datasetsJson],"next":$nextJson}"""
}

internal fun descriptorJson(
    name: String = "orders",
    version: Int = 1,
    status: String = "PUBLISHED",
    title: String = "Orders v$version",
    unavailable: String? = null,
): String {
    val phoneField = """"phone":{"kind":"scalar","types":["string"],"nullable":true,""" +
        """"sensitive":{"level":"display","keepPrefix":3,"keepSuffix":0}}"""
    val dateField = """"created_on":{"kind":"scalar","types":["string"],"nullable":false,""" +
        """"semantic":{"type":"TEMPORAL_DATE"}}"""
    val refField = """"member_id":{"kind":"scalar","types":["string"],"nullable":false,""" +
        """"semantic":{"type":"REFERENCE","contextName":"crm","aggregateName":"member"}}"""
    val storageJson = """"storage":{"backend":"clickhouse",""" +
        """"table":"wow_datasets.ds_shop_${name}_v$version","deduplicate":"NONE"}"""
    val unavailableField = unavailable?.let { """"unavailable":"$it",""" }.orEmpty()
    val scopeJson = """"scope":{"tenant":"tenant_id","tenantless":false},""" +
        """"identity":"member_id","eventTime":"created_on""""
    val metaJson = """"accessSources":[],"metrics":[],"catalogVersion":$version,""" +
        """"channel":"stable""""
    return buildString {
        append("""{"name":"shop.$name","context":"shop","dataset":"$name","title":"$title",""")
        append(""""schema":{"fields":{"tenant_id":{"kind":"scalar","types":["string"],"nullable":false},""")
        append("$phoneField,$dateField,$refField}},")
        append("$scopeJson,")
        append("$storageJson,")
        append("$metaJson,")
        append(""""status":"$status",$unavailableField""")
        append(""""tags":["retail"],"updatedAt":${version * 1000L}}""")
    }
}

internal data class SeenFeedRequest(val path: String, val query: String, val ifNoneMatch: String?)

internal fun withCatalogServer(
    responseBody: AtomicReference<String>,
    seenRequests: MutableList<SeenFeedRequest> = mutableListOf(),
    block: suspend (port: Int) -> Unit,
) = withCatalogHandler(seenRequests, { 200 to responseBody.get() }, block)

internal fun withCatalogHandler(
    seenRequests: MutableList<SeenFeedRequest> = mutableListOf(),
    respond: (SeenFeedRequest) -> Pair<Int, String>,
    block: suspend (port: Int) -> Unit,
) = runBlocking {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/analytics-catalog/publications") { exchange ->
            val path = exchange.requestURI.rawPath.orEmpty()
            val query = exchange.requestURI.rawQuery.orEmpty()
            val ifNoneMatch = exchange.requestHeaders.getFirst("If-None-Match")
            val request = SeenFeedRequest(path, query, ifNoneMatch)
            seenRequests += request
            val (status, body) = respond(request)
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("Cache-Control", "private, no-cache")
            if (status == 200) {
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        start()
    }
    try {
        block(server.address.port)
    } finally {
        server.stop(0)
    }
}

internal fun queryParam(query: String, name: String): String? = query.split('&')
    .mapNotNull { part ->
        val idx = part.indexOf('=')
        if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
    }
    .firstOrNull { it.first == name }
    ?.second
    ?.let { java.net.URLDecoder.decode(it, java.nio.charset.StandardCharsets.UTF_8) }

internal fun testOptions(port: Int, lkgPath: Path): DatasetCatalogOptions =
    DatasetCatalogOptions(
        endpoint = "http://127.0.0.1:$port",
        app = "eshop-web",
        contexts = listOf("ordering"),
        tags = listOf("retail"),
        channel = "stable",
        pollInterval = Duration.ofSeconds(30),
        reconcileInterval = Duration.ofMinutes(5),
        requestTimeout = Duration.ofSeconds(5),
        lkgPath = lkgPath,
        precedence = DatasetPrecedence.FILE_FIRST,
    )

private val TEST_CATALOG_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal val testCatalogLaunch: (String, suspend () -> Boolean) -> Job = { _, round ->
    TEST_CATALOG_SCOPE.launch {
        while (isActive && round()) {
            // Next round runs until round returns false or the job is cancelled.
        }
    }
}

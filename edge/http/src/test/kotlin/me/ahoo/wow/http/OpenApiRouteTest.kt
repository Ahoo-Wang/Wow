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

package me.ahoo.wow.http

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.api.wire.WowStreamEvents
import me.ahoo.wow.http.command.CommandHandler
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.query.QueryStreams
import me.ahoo.wow.http.read.StateHandler
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.PublicRoutes
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.ManifestOpenApi
import me.ahoo.wow.openapi.OpenApiSecurityScheme
import me.ahoo.wow.openapi.WowHttpContract
import me.ahoo.wow.runtime.node.ParkedOps
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import tools.jackson.databind.JsonNode

/**
 * `GET /wow/openapi`: the document of the routes the node serves, from the same Manifest; every route
 * it lists is one the node routes, and what the routes answer holds to its schemas.
 */
class OpenApiRouteTest {
    @Test
    fun `the document should list the routes the node serves`() {
        val node = QueryNode()
        val answer = node.http.get(WowPaths.OPENAPI)
        answer.status.assert().isEqualTo(200)
        answer.contentType.assert().isEqualTo("application/json")
        val document = answer.body!!
        document["openapi"].asString().assert().isEqualTo(ManifestOpenApi.OPENAPI_VERSION)
        document["info"]["title"].asString().assert().isEqualTo("shop-service")
        val paths = document["paths"].propertyNames().toList()
        paths.assert().contains(
            WowPaths.MANIFEST,
            WowPaths.OPENAPI,
            "/shop/cart/{id}/open-cart",
            "/shop/cart/open-cart",
            "/shop/cart/{id}",
            "/shop/cart/{id}/state",
            "/shop/cart/{id}/state/trace",
            "/shop/cart/snapshot/query",
            "/shop/cart/events/query",
        )
        // No dataset backend, no dataset routes.
        paths.assert().doesNotContain(WowPaths.DATASETS)
    }

    @Test
    fun `the document should follow the options and the models the node serves`() {
        val manifest = queryManifest().let { manifest ->
            manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map {
                            it.copyWith(
                                queries = it.queries + QueryManifest("custom", QueryRoutes.of(CONTEXT, "cart", "custom"))
                            )
                        },
                    )
                },
            )
        }
        val node = HttpNode(
            manifest = manifest,
            options = WowHttpOptions(manifestEndpoint = false, errorStatuses = mapOf(CART_CLOSED to 409)),
        )
        val document = node.get(WowPaths.OPENAPI).body!!
        val paths = document["paths"].propertyNames().toList()
        paths.assert().doesNotContain(WowPaths.MANIFEST, "/shop/cart/snapshot/query", "/shop/cart/custom/query")
        document["components"]["responses"]["shop.command.409"]["x-wow-error-codes"].values().map { it.asString() }
            .assert().contains(CART_EMPTY)
        HttpNode(options = WowHttpOptions(openApiEndpoint = false)).get(WowPaths.OPENAPI).status.assert().isEqualTo(404)
    }

    @Test
    fun `the document should list what the host adds, its command headers and its filters' codes on every route`() {
        val options = WowHttpOptions(
            requestFacts = setOf("X-Region"),
            requestIdHeaders = listOf(WowHeaders.REQUEST_ID, "CoSec-Request-Id"),
            filterCodes = listOf(FrameworkCodes.REQUEST_RATE_LIMITED, FrameworkCodes.AUTH_UNAVAILABLE),
        )
        val document = HttpNode(options = options).get(WowPaths.OPENAPI).body!!
        val operations = document["paths"].properties().flatMap { (_, path) -> path.properties().map { it.value } }
        val commands = operations.filter { operation -> refs(operation).contains(WowHeaders.REQUEST_ID) }
            .filter { operation -> operation["responses"].has("202") }
        commands.assert().isNotEmpty()
        commands.forEach { command -> refs(command).assert().contains("CoSec-Request-Id", "X-Region") }
        // Wow-Request-Id is the framework's own parameter, not the host's.
        refs(commands.first()).count { it == WowHeaders.REQUEST_ID }.assert().isEqualTo(1)
        document["components"]["parameters"]["X-Region"]["in"].asString().assert().isEqualTo("header")
        operations.forEach { operation ->
            operation["responses"].propertyNames().toList().assert().contains("429", "503")
        }
    }

    @Test
    fun `a host space header should replace Wow-Space in the document, check that header, and refuse Wow-Space`() {
        val options = WowHttpOptions(spaceHeader = "CoSec-Space-Id")
        val node = HttpNode(options = options)
        val document = node.get(WowPaths.OPENAPI).body!!
        document["components"]["parameters"].has("CoSec-Space-Id").assert().isTrue()
        document["components"]["parameters"].has(WowHeaders.SPACE).assert().isFalse()
        val operations = document["paths"].properties().flatMap { (_, path) -> path.properties().map { it.value } }
        operations.assert().isNotEmpty()
        operations.forEach { operation ->
            refs(operation).assert().contains("CoSec-Space-Id").doesNotContain(WowHeaders.SPACE)
        }
        // Sending Wow-Space on a host whose space header is CoSec-Space-Id is refused 400 naming CoSec-Space-Id.
        val refused = node.get(WowPaths.OPENAPI, headers = mapOf(WowHeaders.SPACE to "s1"))
        refused.status.assert().isEqualTo(400)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        refused.body["detail"].asString().assert().contains(WowHeaders.SPACE, "CoSec-Space-Id")
        // Sending CoSec-Space-Id for a space the caller does not hold is refused 403 by the authenticator.
        val forbidden = node.get(WowPaths.OPENAPI, headers = mapOf("CoSec-Space-Id" to "elsewhere"))
        forbidden.status.assert().isEqualTo(403)
        forbidden.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // Blank, whitespace, or other Wow-* space headers are refused by WowHttpOptions.
        listOf("", " ", "X Space", "Wow-Wait").forEach { invalid ->
            assertThrows<IllegalArgumentException> { WowHttpOptions(spaceHeader = invalid) }
        }
    }

    private fun refs(operation: JsonNode): List<String> =
        operation["parameters"]?.values()?.mapNotNull { it["\$ref"]?.asString()?.substringAfterLast('/') }.orEmpty()

    @Test
    fun `a host's header should be listed once ignoring case, and inline when its name is no component key`() {
        // A request fact named as a framework header in another case, and one with token characters no key takes.
        val options = WowHttpOptions(
            requestFacts = setOf("if-match", "cosec-request-id", "X~Region"),
            requestIdHeaders = listOf(WowHeaders.REQUEST_ID, "CoSec-Request-Id"),
        )
        val document = HttpNode(options = options).get(WowPaths.OPENAPI).body!!
        // The Components Object's keys (OpenAPI 3.1): every one of every kind.
        document["components"].properties().flatMap { (_, kind) -> kind.propertyNames() }.forEach { key ->
            COMPONENT_KEY.matches(key).assert().describedAs(key).isTrue()
        }
        val operations = document["paths"].properties().flatMap { (_, path) -> path.properties().map { it.value } }
        val commands = operations.filter { operation -> refs(operation).contains(WowHeaders.REQUEST_ID) }
        commands.assert().isNotEmpty()
        commands.forEach { command ->
            val headers = command["parameters"].values().map { parameter ->
                val resolved = parameter["\$ref"]?.asString()?.substringAfterLast('/')
                    ?.let { document["components"]["parameters"][it] } ?: parameter
                resolved["name"].asString().lowercase()
            }
            // Each header once (OpenAPI 3.1, Operation Object): If-Match and CoSec-Request-Id not a second time.
            headers.groupBy { it }.filterValues { it.size > 1 }.keys.assert().isEmpty()
            headers.assert().contains("cosec-request-id", "x~region")
            // A built-in aggregate's command, the rebuild's or a job's, takes no If-Match (#8636).
            val builtIn = command["operationId"].asString().let { "wow.snapshot." in it || "wow.schedule." in it }
            ("if-match" in headers).assert().describedAs(command["operationId"].asString()).isEqualTo(!builtIn)
            command["parameters"].values().first { it["name"]?.asString() == "X~Region" }["in"].asString().assert()
                .isEqualTo("header")
        }
    }

    @Test
    fun `the document should list the route without an id of an unaddressed command`() {
        val manifest = cartManifest(unaddressed = setOf("Checkout"))
        val document = HttpNode(manifest = manifest).get(WowPaths.OPENAPI).body!!
        document["paths"]["/shop/cart/checkout"]["post"]["operationId"].asString()
            .assert().isEqualTo("shop.cart.Checkout.withoutId")
    }

    @Test
    fun `the host's document should be the one the node serves, with the security schemes it is given`() {
        val manifest = cartManifest(unaddressed = setOf("Checkout"))
        val served = HttpNode(manifest = manifest).get(WowPaths.OPENAPI).body!!
        val document = wowOpenApi(manifest)
        HttpJson.mapper.readTree(HttpJson.write(document)).assert().isEqualTo(served)
        val bearer = mapOf("bearer" to OpenApiSecurityScheme.bearer("JWT"))
        val secured = wowOpenApi(manifest, securitySchemes = bearer)
        secured["security"].assert().isEqualTo(listOf(mapOf("bearer" to emptyList<String>())))
        (secured["paths"] as Map<*, *>).keys.assert().contains("/shop/cart/checkout")
    }

    @Test
    fun `the document should be served to an authenticated caller, as JSON`() {
        val node = HttpNode()
        node.get(WowPaths.OPENAPI, user = null).status.assert().isEqualTo(401)
        node.get(WowPaths.OPENAPI, headers = mapOf("Accept" to "text/plain")).status.assert().isEqualTo(406)
    }

    @Test
    fun `every route the document lists should be routed`() {
        val node = QueryNode()
        val document = node.http.get(WowPaths.OPENAPI).body!!
        val operations = document["paths"].properties().flatMap { (path, item) ->
            item.propertyNames().map { method -> method to path }
        }
        operations.assert().hasSizeGreaterThan(10)
        operations.forEach { (method, path) ->
            val uri = path.replace("{id}", "c-1")
            val answer = node.http.client.method(HttpMethod.valueOf(method.uppercase())).uri(uri)
                .header("X-User", "alice")
                .header("Content-Type", "application/json")
                .bodyValue("""{"kind":"count","filter":{"op":"match-all"}}""")
                .exchange().expectBody(String::class.java).returnResult()
            val unrouted = answer.status.value() == 404 && answer.responseBody.orEmpty().contains("No route")
            unrouted.assert().describedAs("$method $path is not routed").isFalse()
        }
    }

    @Test
    fun `the job routes of a context with jobs should be documented and routed`() {
        val report = ScheduleJob("report", ScheduleRule.Cron("0 0 9 * * *"), JobScope.TENANT)
        val node = HttpNode(jobs = listOf(report), authorizer = operatorsOnly)
        val paths = node.get(WowPaths.OPENAPI).body!!["paths"]
        listOf("enable-job", "reschedule-job", "disable-job").forEach { command ->
            val operation = paths["/shop/schedule/{id}/wow.schedule.$command"]["post"]
            operation["tags"][0].asString().assert().isEqualTo("shop.schedule")
            operation["description"].asString().assert().contains("`report`")
        }
        val enabled = node.post(
            "/shop/schedule/report/wow.schedule.enable-job",
            """{"job":"report"}""",
            user = OPERATOR,
            headers = mapOf("X-Tenant-Level" to "true"),
        )
        enabled.status.assert().withFailMessage { enabled.body.toString() }.isEqualTo(200)
        HttpNode().get(
            WowPaths.OPENAPI
        ).body!!["paths"].propertyNames().assert().noneMatch { it.contains("/wow.schedule.") }
    }

    @Test
    fun `the names the document gives should be the edge's`() {
        WowHttpContract.MANIFEST_PATH.assert().isEqualTo(WowPaths.MANIFEST)
        WowHttpContract.OPENAPI_PATH.assert().isEqualTo(WowPaths.OPENAPI)
        WowHttpContract.DATASETS_PATH.assert().isEqualTo(WowPaths.DATASETS)
        WowHttpContract.OPS_PARKED_PATH.assert().isEqualTo(OpsPaths.PARKED)
        WowHttpContract.OPS_SUBSCRIPTIONS_PATH.assert().isEqualTo(OpsPaths.SUBSCRIPTIONS)
        WowHttpContract.OPS_QUERY_INDEXES_PATH.assert().isEqualTo(OpsPaths.QUERY_INDEXES)
        WowHttpContract.OPS_SCHEDULES_PATH.assert().isEqualTo(OpsPaths.SCHEDULES)
        WowHttpContract.STATE_SEGMENT.assert().isEqualTo(WowPaths.STATE)
        WowHttpContract.TRACE_SEGMENT.assert().isEqualTo(WowPaths.TRACE)
        WowHttpContract.VERSION_PARAMETER.assert().isEqualTo(WowPaths.VERSION)
        WowHttpContract.AT_PARAMETER.assert().isEqualTo(WowPaths.AT)
        WowHttpContract.MIN_VERSION_PARAMETER.assert().isEqualTo(WowPaths.MIN_VERSION)
        WowHttpContract.FROM_PARAMETER.assert().isEqualTo(WowPaths.FROM)
        WowHttpContract.TO_PARAMETER.assert().isEqualTo(WowPaths.TO)
        WowHttpContract.LIMIT_PARAMETER.assert().isEqualTo(WowPaths.LIMIT)
        WowHttpContract.TAG_PARAMETER.assert().isEqualTo(PublicRoutes.TAG_PARAM)
        WowHttpContract.REQUEST_ID_HEADER.assert().isEqualTo(WowHeaders.REQUEST_ID)
        WowHttpContract.WAIT_HEADER.assert().isEqualTo(WowHeaders.WAIT)
        WowHttpContract.WAIT_TIMEOUT_HEADER.assert().isEqualTo(WowHeaders.WAIT_TIMEOUT)
        WowHttpContract.SCOPE_HEADER.assert().isEqualTo(WowHeaders.SCOPE)
        WowHttpContract.SPACE_HEADER.assert().isEqualTo(WowHeaders.SPACE)
        WowHttpContract.IF_MATCH_HEADER.assert().isEqualTo(WowHeaders.IF_MATCH)
        WowHttpContract.IF_NONE_MATCH_HEADER.assert().isEqualTo(WowHeaders.IF_NONE_MATCH)
        WowHttpContract.ETAG_HEADER.assert().isEqualTo(WowHeaders.ETAG)
        WowHttpContract.RETRY_AFTER_HEADER.assert().isEqualTo(WowHeaders.RETRY_AFTER)
        WowHttpContract.CACHE_CONTROL_HEADER.assert().isEqualTo(HttpHeaders.CACHE_CONTROL)
        WowHttpContract.CACHE_CONTROL.assert().isEqualTo(EntityTags.CACHE_CONTROL)
        WowHttpContract.FRESHNESS_HEADER.assert().isEqualTo(WowHeaders.FRESHNESS)
        WowHttpContract.LAST_EVENT_ID_HEADER.assert().isEqualTo(WowHeaders.LAST_EVENT_ID)
        WowHttpContract.TRACEPARENT_HEADER.assert().isEqualTo(CommandHandler.TRACEPARENT)
        WowHttpContract.MAX_TRACE_LIMIT.assert().isEqualTo(StateHandler.MAX_TRACE_LIMIT)
        WowHttpContract.DEFAULT_TRACE_LIMIT.assert().isEqualTo(StateHandler.DEFAULT_TRACE_LIMIT)
        WowHttpContract.MAX_PARKED_LIST_LIMIT.assert().isEqualTo(ParkedOps.MAX_LIMIT)
        WowHttpContract.ROW_EVENT.assert().isEqualTo(WowStreamEvents.ROW)
        WowHttpContract.ERROR_EVENT.assert().isEqualTo(WowStreamEvents.ERROR)
        WowHttpContract.END_EVENT.assert().isEqualTo(QueryStreams.END)
        WowHttpContract.END_REASONS.assert().isEqualTo(
            listOf(
                QueryStreams.COMPLETE,
                QueryStreams.HOLD_EXPIRED,
                QueryStreams.PERMIT_RECLAIMED,
                QueryStreams.NODE_STOPPING,
            ),
        )
    }

    @Test
    fun `what the routes answer should hold to the document's schemas`() {
        val node = QueryNode()
        val document = node.http.get(WowPaths.OPENAPI).body!!
        val opened = node.http.post("/shop/cart/c-1/open-cart", """{"note":"n"}""")
        document.validate("wow.CommandResult", opened.body!!)
        val rejected = node.http.post("/shop/cart/c-1/checkout", """{"note":"closed"}""")
        rejected.status.assert().isEqualTo(422)
        document.validate("wow.Problem", rejected.body!!)
        val state = node.http.get("/shop/cart/c-1/state?version=1")
        state.status.assert().isEqualTo(200)
        document.validate("wow.Snapshot", state.body!!)
        document.validate("wow.StateTrace", node.http.get("/shop/cart/c-1/state/trace").body!!)
        document.validate("wow.StateTrace", node.http.get("/shop/cart/c-1/state/trace?from=2").body!!)
        node.save("c-1")
        val rows = node.query("""{"kind":"list","filter":{"op":"match-all"}}""").body!!
        document.validate("wow.ListResult", rows)
        rows["list"].size().assert().isEqualTo(1)
        rows["limited"].asBoolean().assert().isFalse()
        document.validate("wow.Snapshot", rows["list"][0])
        val streams = node.query(
            """{"kind":"list","filter":{"op":"aggregate-id","value":"c-1"}}""",
            model = QueryRoutes.EVENTS,
        ).body!!
        document.validate("wow.ListResult", streams)
        document.validate("wow.EventStream", streams["list"][0])
        val paged = node.query("""{"kind":"paged","filter":{"op":"match-all"}}""").body!!
        document.validate("wow.PagedList", paged)
        val cursor = node.query("""{"kind":"cursor","filter":{"op":"match-all"}}""").body!!
        document.validate("wow.CursorPage", cursor)
        document.validate("wow.CountResult", node.query("""{"kind":"count","filter":{"op":"match-all"}}""").body!!)
        val aggregated = node.query(
            """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"count","alias":"n"}]}""",
        ).body!!
        document.validate("wow.AggregationResult", aggregated)
        val snapshotDescriptor = node.http.get("/shop/cart/snapshot/query").body!!
        document.validate("wow.QueryDescriptor", snapshotDescriptor)
        val eventsDescriptor = node.http.get("/shop/cart/events/query").body!!
        document.validate("wow.QueryDescriptor", eventsDescriptor)
        listOf(
            """{"kind":"list","filter":{"op":"match-all"}}""",
            """{"kind":"paged","filter":{"op":"match-all"},"pagination":{"index":1,"size":10},"total":"bounded"}""",
            """{"kind":"cursor","filter":{"op":"match-all"},"size":10}""",
            """{"kind":"single","filter":{"op":"aggregate-id","value":"c-1"}}""",
            """{"kind":"count","filter":{"op":"match-all"}}""",
            """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"count","alias":"n"}]}""",
        ).forEach { request -> document.validate("wow.QueryRequest", json.readTree(request)) }
        val datasetList = json.readTree(
            """{"datasets":[{"name":"shop.sales","context":"shop","dataset":"sales","title":"Sales",""" +
                """"path":"/wow/dataset/shop/sales/query"}]}""",
        )
        document.validate("wow.DatasetList", datasetList)
    }

    @Test
    fun `partial snapshot query responses should omit excluded required fields and still validate against OpenAPI`() {
        val requiredStateManifest = queryManifest().let { base ->
            @Suppress("UNCHECKED_CAST")
            val cartDef = (base.defs.getValue("Cart") as Map<String, Any?>) + ("required" to listOf("items", "note"))
            base.copyWith(defs = base.defs + ("Cart" to cartDef))
        }
        val node = QueryNode(manifest = requiredStateManifest)
        val document = node.http.get(WowPaths.OPENAPI).body!!
        node.http.post("/shop/cart/c-1/open-cart", """{"note":"n"}""").status.assert().isEqualTo(200)
        node.save("c-1")
        val kinds = document["paths"]["/shop/cart/snapshot/query"]["post"]["responses"]["200"]["content"][
            "application/json",
        ]["schema"]["anyOf"]
        val state200 = document["paths"]["/shop/cart/{id}/state"]["get"]["responses"]["200"]["content"][
            "application/json",
        ]["schema"]
        listOf(
            3 to """{"kind":"single","filter":{"op":"aggregate-id","value":"c-1"},"projection":{"include":["aggregateId","state.note"]}}""",
            0 to """{"kind":"list","filter":{"op":"match-all"},"projection":{"include":["state.note"]}}""",
            1 to """{"kind":"paged","filter":{"op":"match-all"},"projection":{"exclude":["state.items"]}}""",
            2 to """{"kind":"cursor","filter":{"op":"match-all"},"projection":{"include":["aggregateId","state.note"]}}""",
        ).forEach { (kindIndex, request) ->
            val response = node.query(request)
            response.status.assert().describedAs(request).isEqualTo(200)
            val body = response.body!!
            val record = if (kindIndex == 3) body else body["list"][0]
            record["state"].has("items").assert().describedAs(request).isFalse()
            record["state"]["note"].asString().assert().describedAs(request).isEqualTo("cart c-1")
            document.validateInline(kinds[kindIndex], body, request)
            // The same partial record is rejected by the full-state read schema (GET /state).
            document.inlineErrors(state200, record).assert().describedAs(request).isNotEmpty()
        }
        // Retained field types remain enforced on the snapshot query projection schema.
        document.inlineErrors(kinds[3], json.readTree("""{"aggregateId":"c-1","state":{"note":123}}"""))
            .assert().isNotEmpty()
    }

    private fun JsonNode.validate(name: String, instance: JsonNode) {
        val root = json.createObjectNode()
            .put("\$schema", ManifestOpenApi.JSON_SCHEMA_DIALECT)
            .put("\$ref", "#/components/schemas/$name")
            .set("components", get("components"))
        val errors = REGISTRY.getSchema(json.writeValueAsString(root), InputFormat.JSON)
            .validate(json.writeValueAsString(instance), InputFormat.JSON)
        errors.map { it.toString() }.assert().describedAs("$name: $instance").isEmpty()
    }

    private fun JsonNode.validateInline(schemaNode: JsonNode, instance: JsonNode, label: String) {
        inlineErrors(schemaNode, instance).assert().describedAs("$label: $instance").isEmpty()
    }

    private fun JsonNode.inlineErrors(schemaNode: JsonNode, instance: JsonNode): List<String> {
        val root = json.createObjectNode()
        root.put("\$schema", ManifestOpenApi.JSON_SCHEMA_DIALECT)
        root.set("components", get("components"))
        root.setAll(schemaNode as tools.jackson.databind.node.ObjectNode)
        return REGISTRY.getSchema(json.writeValueAsString(root), InputFormat.JSON)
            .validate(json.writeValueAsString(instance), InputFormat.JSON)
            .map { it.toString() }
    }

    private companion object {
        val REGISTRY: SchemaRegistry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        val COMPONENT_KEY: Regex = Regex("^[a-zA-Z0-9._-]+$")
    }
}

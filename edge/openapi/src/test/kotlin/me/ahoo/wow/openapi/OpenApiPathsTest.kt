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
import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.command
import me.ahoo.wow.openapi.OpenApiFixtures.components
import me.ahoo.wow.openapi.OpenApiFixtures.content
import me.ahoo.wow.openapi.OpenApiFixtures.kinds
import me.ahoo.wow.openapi.OpenApiFixtures.ref
import me.ahoo.wow.openapi.OpenApiFixtures.responses
import me.ahoo.wow.openapi.OpenApiFixtures.schema
import org.junit.jupiter.api.Test

/** The paths and operations of the document ([OpenApiPaths]): each route the edge serves, as it serves it. */
class OpenApiPathsTest {
    /** The document of a host that serves datasets: off by default, as [OpenApiOptions.datasets] says. */
    private val document = ManifestOpenApi.write(MANIFEST, OpenApiOptions.of(datasets = true))

    @Test
    fun `a creation command should have a route with the id and one without`() {
        val byId = operation("post", "/shop/cart/{id}/create-cart")
        byId["operationId"].assert().isEqualTo("shop.cart.CreateCart")
        parameters(byId).assert().containsExactly(
            "id",
            "Wow-Request-Id",
            "Wow-Wait",
            "Wow-Wait-Timeout",
            "Wow-Scope",
            "Wow-Space",
            "traceparent",
            "tracestate",
            "baggage",
            "If-Match",
        )
        schemaOf(byId["requestBody"]).assert().isEqualTo("#/components/schemas/sample.CreateCart")
        byId["description"].toString().assert().contains("Creates the aggregate; one that exists is refused.")
            .contains("Produces `CartCreated`.")
        byId["x-wow-command"].assert().isEqualTo(
            mapOf("type" to "shop.cart.CreateCart", "creation" to "required", "produces" to listOf("CartCreated")),
        )
        val withoutId = operation("post", "/shop/cart/create-cart")
        withoutId["operationId"].assert().isEqualTo("shop.cart.CreateCart.withoutId")
        parameters(withoutId).assert().containsExactly(
            "Wow-Request-Id",
            "Wow-Wait",
            "Wow-Wait-Timeout",
            "Wow-Scope",
            "Wow-Space",
            "traceparent",
            "tracestate",
            "baggage",
            "If-Match",
        )
        withoutId["description"].toString().assert().contains("names no aggregate id")
        // A command that names no id reads If-Match too: `*` on a creation, or a stale tag, is 412.
        responses(withoutId)["412"].assert().isEqualTo(ref("responses", "shop.command.412"))
        responses(byId)["412"].assert().isEqualTo(ref("responses", "shop.command.412"))
        // Its body: one over the codecs' limit is 413, one of another type 415.
        responses(withoutId).keys.assert().contains("413", "415")
    }

    @Test
    fun `commands should describe how they create, what they produce and what they are mounted as`() {
        val put = operation("post", "/shop/cart/{id}/put-item")
        put["description"].toString().assert().contains("Acts on an aggregate that exists.").doesNotContain("Produces")
        put["x-wow-command"].assert().isEqualTo(
            mapOf("type" to "shop.cart.PutItem", "aliases" to listOf("AddItem"), "creation" to "none"),
        )
        paths().containsKey("/shop/cart/put-item").assert().isFalse()
        val open = operation("post", "/shop/cart/open")
        open["description"].toString().assert().contains("Creates the aggregate when it does not exist.")
            .doesNotContain("Produces")
        val import = operation("post", "/shop/cart/import")
        import["description"].toString().assert().contains("A mounted command: a transformer")
        import["x-wow-command"].assert().isEqualTo(
            mapOf(
                "type" to "shop.cart.Import",
                "creation" to "none",
                "mounted" to true,
                "transformsTo" to listOf("shop.cart.PutItem"),
            ),
        )
        operation("post", "/shop/cart/{id}/import")["operationId"].assert().isEqualTo("shop.cart.Import")
    }

    @Test
    fun `a command should answer its result as JSON or as server-sent events, and every error as a problem`() {
        val responses = responses(operation("post", "/shop/cart/{id}/put-item"))
        responses.keys.assert().containsExactly(
            "200", "202", "400", "401", "403", "404", "406", "408", "409", "410", "412", "413", "414", "415", "422",
            "429", "431", "500", "503", "504",
        )
        val ok = response("wow.command.200")
        content(ok).keys.assert().containsExactly("application/json", "text/event-stream")
        content(ok)["text/event-stream"].assert().isEqualTo(
            mapOf(
                "schema" to mapOf("type" to "string", "description" to "Server-sent events."),
                // The stages, each a result, then `end`, which every stream ends with (#7051), a list's end's shape.
                "x-wow-events" to mapOf(
                    "event" to listOf("accepted", "committed", "handled", "end"),
                    "data" to ref("schemas", WowSchemas.COMMAND_RESULT),
                    "end" to mapOf(
                        "type" to "object",
                        "required" to listOf("reason", "resumable"),
                        "properties" to mapOf(
                            "reason" to mapOf("type" to "string", "enum" to WowHttpContract.END_REASONS),
                            "resumable" to mapOf("type" to "boolean"),
                        ),
                    ),
                ),
            ),
        )
        responses["409"].assert().isEqualTo(ref("responses", "shop.command.409"))
        val conflict = response("shop.command.409")
        conflict["x-wow-error-codes"].assert().isEqualTo(
            listOf(
                FrameworkCodes.AGGREGATE_EXISTS,
                FrameworkCodes.AGGREGATE_VERSION_MISMATCH,
                FrameworkCodes.COMMAND_REQUEST_ID_REUSED,
                FrameworkCodes.COMMAND_REQUEST_VOIDED,
                FrameworkCodes.COMMAND_CONTENDED,
                FrameworkCodes.COMMAND_REFUSED,
                "shop.cart.full",
            ),
        )
        conflict["description"].toString().assert().contains("`shop.cart.full`: The cart is full.")
        content(conflict).keys.assert().containsExactly("application/problem+json")
        val rejected = response("shop.command.422")
        rejected["x-wow-error-codes"].assert().isEqualTo(listOf("shop.cart.closed"))
        rejected["description"].toString().assert().startsWith("`shop.cart.closed`\nA rejection by the domain")
        // Retry-After on each response with a code whose catalog retry is not none, as the edge's problem writes it.
        listOf("409", "429", "503", "504").forEach { status ->
            response("shop.command.$status")["headers"].assert().describedAs(status).isEqualTo(
                mapOf("Retry-After" to ref("headers", "Retry-After")),
            )
        }
        listOf("400", "403", "404", "422").forEach { status ->
            response("shop.command.$status").containsKey("headers").assert().describedAs(status).isFalse()
        }
        response("shop.command.406").containsKey("x-wow-error-codes").assert().isFalse()
        response("shop.command.413").containsKey("x-wow-error-codes").assert().isFalse()
    }

    @Test
    fun `lifecycle commands should be routed as the edge routes them, with their own bodies`() {
        val delete = operation("delete", "/shop/cart/{id}")
        delete["operationId"].assert().isEqualTo("shop.cart.wow.lifecycle.DeleteAggregate")
        delete["summary"].assert().isEqualTo("DeleteAggregate")
        schemaOf(delete["requestBody"]).assert().isEqualTo("#/components/schemas/wow.lifecycle.DeleteAggregate")
        val transfer = operation("post", "/shop/cart/{id}/wow.lifecycle.transfer-space")
        schemaOf(transfer["requestBody"]).assert().isEqualTo("#/components/schemas/wow.lifecycle.TransferSpace")
        // A POST takes application/json with no body too (#7331); a DELETE gets a preflight, and takes none.
        (transfer["requestBody"] as Map<*, *>)["required"].assert().isEqualTo(true)
        (delete["requestBody"] as Map<*, *>)["required"].assert().isEqualTo(false)
        responses(transfer)["409"].assert().isEqualTo(ref("responses", "wow.command.409"))
        responses(transfer).keys.assert().doesNotContain("422")
        @Suppress("UNCHECKED_CAST")
        val archive = (operation("post", "/shop/cart/{id}/wow.lifecycle.archive")["requestBody"] as Map<String, Any?>)
        archive["content"].assert().isEqualTo(
            mapOf(
                "application/json" to mapOf("schema" to mapOf("type" to "object", "properties" to emptyMap<String, Any?>()))
            ),
        )
    }

    @Test
    fun `a context with jobs should have the job routes, and the job codes among the errors`() {
        val document = ManifestOpenApi.write(
            MANIFEST.copyWith(
                contexts = MANIFEST.contexts.map {
                    it.copyWith(
                        commands = SystemCommands.jobs("shop"),
                        subscriptions = listOf(
                            SubscriptionManifest(
                                name = "Jobs.report",
                                kind = SubscriptionKind.SAGA,
                                source = SubscriptionSource("shop", listOf("schedule")),
                                function = FunctionManifest(FunctionKind.SAGA, "shop", "Jobs", "report"),
                                job = JobManifest("report", "0 0 9 * * *", scope = JobScope.TENANT),
                            ),
                        ),
                    )
                },
            ),
        )
        OpenApiChecks.check(document)
        @Suppress("UNCHECKED_CAST")
        val paths = document["paths"] as Map<String, Map<String, Map<String, Any?>>>
        val enable = paths.getValue("/shop/schedule/{id}/wow.schedule.enable-job").getValue("post")
        enable["operationId"].assert().isEqualTo("shop.schedule.wow.schedule.EnableJob")
        // A job's instance shows no version a caller could name: no If-Match, no 412 (#8636).
        parameters(enable).assert().doesNotContain("If-Match")
        responses(enable).assert().doesNotContainKey("412")
        schemaOf(enable["requestBody"]).assert().isEqualTo("#/components/schemas/wow.schedule.EnableJob")
        paths.keys.assert().contains(
            "/shop/schedule/{id}/wow.schedule.reschedule-job",
            "/shop/schedule/{id}/wow.schedule.disable-job"
        )
        @Suppress("UNCHECKED_CAST")
        (document["tags"] as List<Map<String, Any?>>).map { it["name"] }.assert().contains("shop.schedule")
        OpenApiChecks.validate(document, "wow.schedule.EnableJob", """{"job":"report","rule":{"misfire":"catch-up"}}""")
            .assert().isEmpty()
        // No public schema exposes partition layout (#8556).
        @Suppress("UNCHECKED_CAST")
        val schemas = document.components("schemas") as Map<String, Map<String, Any?>>
        schemas.forEach { (name, schema) ->
            @Suppress("UNCHECKED_CAST")
            val properties = schema["properties"] as? Map<String, Any?> ?: return@forEach
            properties.keys.assert().describedAs("schema $name").doesNotContain("partition")
        }
        // A job that is not one is a job command's alone (#7317): its 400 is its own, every other status a command's.
        responses(enable).forEach { (status, response) ->
            val name = if (status == "400") "wow.job-command.400" else "wow.command.$status"
            if (!status.startsWith("2")) response.assert().describedAs(status).isEqualTo(ref("responses", name))
        }
        val command = response("wow.command.400")["x-wow-error-codes"] as List<*>
        (document.components("responses")["wow.job-command.400"] as Map<*, *>)["x-wow-error-codes"].assert()
            .isEqualTo(command + FrameworkCodes.SCHEDULE_JOB_INVALID)
        paths().keys.assert().noneMatch { it.contains("/wow.schedule.") }
    }

    @Test
    fun `a built-in aggregate's command should take no If-Match, a lifecycle and a domain command should`() {
        // The version a rebuild's or a job's If-Match would name is the built-in instance's, which no state read shows:
        // the edge refuses it (#8636), so the document lists neither it nor its 412.
        val rebuild = operation("post", "/shop/cart/wow.snapshot.rebuild-snapshot")
        parameters(rebuild).assert().doesNotContain("If-Match").contains("Wow-Request-Id", "Wow-Scope")
        responses(rebuild).assert().doesNotContainKey("412")
        listOf(
            operation("post", "/shop/cart/{id}/put-item"),
            operation("post", "/shop/cart/{id}/wow.lifecycle.transfer-space"),
        ).forEach { versioned ->
            parameters(versioned).assert().contains("If-Match")
            responses(versioned).assert().containsKey("412")
        }
    }

    @Test
    fun `the framework documents should take no Wow-Scope, which they do not read, and the space every route checks`() {
        listOf("/wow/manifest", "/wow/openapi").forEach { path ->
            parameters(operation("get", path)).assert().doesNotContain("Wow-Scope").contains("Wow-Space")
        }
        parameters(operation("get", "/shop/cart/{id}/state")).assert().contains("Wow-Scope", "Wow-Space")
    }

    @Test
    fun `the dataset routes should be documented only for a host that serves them, without x-wow-experimental`() {
        paths("/wow/dataset", ManifestOpenApi.write(MANIFEST)).assert().isEmpty()
        val datasets = listOf(
            operation("get", "/wow/dataset"),
            operation("post", "/wow/dataset/{context}/{dataset}/query"),
            operation("get", "/wow/dataset/{context}/{dataset}/query"),
        )
        datasets.forEach { it.assert().doesNotContainKey("x-wow-experimental") }
        operation("post", "/shop/cart/snapshot/query").assert().doesNotContainKey("x-wow-experimental")
        operation("get", "/shop/cart/{id}/state").assert().doesNotContainKey("x-wow-experimental")
    }

    @Test
    fun `query and dataset descriptor schemas should be stable without x-wow-experimental`() {
        @Suppress("UNCHECKED_CAST")
        val schemas = document.components("schemas") as Map<String, Map<String, Any?>>
        val stable = listOf(
            WowSchemas.QUERY_REQUEST, WowSchemas.LIST_RESULT, WowSchemas.COUNT_RESULT,
            WowSchemas.AGGREGATION_RESULT, QueryRequestSchemas.AGGREGATION_QUERY_REQUEST,
            "wow.QuerySemanticType", "wow.SemanticMetricDescriptor",
            "wow.DatasetJoinMaskDescriptor", "wow.DatasetAccessDescriptor",
        )
        stable.forEach { schemas.getValue(it).assert().describedAs(it).doesNotContainKey("x-wow-experimental") }
        val req = schemas.getValue(WowSchemas.QUERY_REQUEST)
        req["description"].toString().assert().doesNotContain("`aggregate` is experimental")
        val ok = """{"kind":"aggregate","metrics":[{"type":"count","alias":"n"}]}"""
        val bad = """{"kind":"aggregate","groupBy":[{}]}"""
        OpenApiChecks.validate(document, WowSchemas.QUERY_REQUEST, ok).assert().isEmpty()
        OpenApiChecks.validate(document, WowSchemas.QUERY_REQUEST, bad).assert().isNotEmpty()
    }

    @Test
    fun `an aggregate that keeps snapshots should have the snapshot rebuild route`() {
        val rebuild = operation("post", "/shop/cart/wow.snapshot.rebuild-snapshot")
        rebuild["operationId"].assert().isEqualTo("shop.cart.wow.snapshot.RebuildSnapshot")
        schemaOf(rebuild["requestBody"]).assert().isEqualTo("#/components/schemas/wow.snapshot.RebuildSnapshot")
        OpenApiChecks.validate(document, "wow.snapshot.RebuildSnapshot", """{"ids":["c-1"]}""").assert().isEmpty()
        OpenApiChecks.validate(document, "wow.snapshot.RebuildSnapshot", """{"ids":[]}""").assert().isNotEmpty()
        val none = ManifestOpenApi.write(
            MANIFEST.copyWith(
                contexts = MANIFEST.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(
                                snapshot = SnapshotManifest(false),
                                commands = aggregate.commands.filterNot { it.name == SystemCommands.REBUILD_SNAPSHOT },
                            )
                        },
                    )
                },
            ),
        )
        @Suppress("UNCHECKED_CAST")
        (none["paths"] as Map<String, Any?>).keys.assert().noneMatch { it.contains("wow.snapshot.rebuild-snapshot") }
    }

    @Test
    fun `state reads and traces should carry the aggregate's state schema`() {
        val state = operation("get", "/shop/cart/{id}/state")
        state["operationId"].assert().isEqualTo("shop.cart.state")
        parameters(state).assert()
            .containsExactly("readId", "version", "at", "minVersion", "Wow-Scope", "If-None-Match", "Wow-Space")
        @Suppress("UNCHECKED_CAST")
        val ok = responses(state)["200"] as Map<String, Any?>
        schema(ok).assert().isEqualTo(
            mapOf(
                "\$ref" to "#/components/schemas/wow.Snapshot",
                "properties" to mapOf("state" to ref("schemas", "sample.Cart_State")),
            ),
        )
        ok["headers"].assert().isEqualTo(
            mapOf("ETag" to ref("headers", "ETag"), "Cache-Control" to ref("headers", "Cache-Control")),
        )
        responses(
            state
        ).keys.assert()
            .containsExactly(
                "200", "304", "400", "401", "403", "404", "406", "408", "409", "414", "429", "431", "500", "503",
            )
        val trace = operation("get", "/shop/cart/{id}/state/trace")
        parameters(trace).assert().containsExactly("readId", "from", "to", "limit", "Wow-Scope", "Wow-Space")
        // A read takes no body: neither 413 nor 415.
        responses(state).keys.assert().doesNotContain("413", "415")
    }

    @Test
    fun `an id and a version should be bounded as their routes bound them`() {
        val parameters = document.components("parameters").mapValues { (_, it) -> it as Map<*, *> }
        // A command's id, as admission bounds it; a read's, which the read refuses only blank (#7317).
        parameters.getValue(OpenApiParameters.ID)["schema"].assert()
            .isEqualTo(mapOf("type" to "string", "minLength" to 1, "maxLength" to AggregateIdLimits.MAX_LENGTH))
        parameters.getValue(OpenApiParameters.READ_ID).let {
            it["name"].assert().isEqualTo("id")
            it["schema"].assert().isEqualTo(mapOf("type" to "string", "minLength" to 1))
        }
        operation("post", "/shop/cart/{id}/put-item").let(::parameters).assert().contains(OpenApiParameters.ID)
        // A version the read parses as an Int.
        listOf("version", "minVersion", "from", "to").forEach { name ->
            parameters.getValue(name)["schema"].assert().describedAs(name).isEqualTo(
                mapOf("type" to "integer", "format" to "int32", "minimum" to 1, "maximum" to Int.MAX_VALUE),
            )
        }
    }

    @Test
    fun `an aggregate whose id is its owner's should have its routes by no id, of the caller's own`() {
        val owned = ManifestOpenApi.write(OWNED)
        OpenApiChecks.check(owned)
        @Suppress("UNCHECKED_CAST")
        val paths = owned["paths"] as Map<String, Map<String, Map<String, Any?>>>
        val create = paths.getValue("/shop/cart/create-cart").getValue("post")
        create["operationId"].assert().isEqualTo("shop.cart.CreateCart.withoutId")
        parameters(create).assert().doesNotContain("id").contains("If-Match")
        create["description"].toString().assert().contains("the caller's own aggregate")
            .doesNotContain("the server chooses it")
        responses(create).keys.assert().contains("400", "401", "403", "412")
        val put = paths.getValue("/shop/cart/put-item").getValue("post")
        put["description"].toString().assert().contains("Acts on an aggregate that exists.")
            .contains("the caller's own aggregate")
        paths.getValue("/shop/cart/{id}/put-item").getValue("post")["description"].toString().assert()
            .doesNotContain("the caller's own aggregate")
        val delete = paths.getValue("/shop/cart").getValue("delete")
        delete["operationId"].assert().isEqualTo("shop.cart.wow.lifecycle.DeleteAggregate.withoutId")
        delete["description"].toString().assert().contains("the caller's own aggregate")
        parameters(delete).assert().doesNotContain("id")
        paths.getValue("/shop/cart/{id}").getValue("delete")["operationId"].assert()
            .isEqualTo("shop.cart.wow.lifecycle.DeleteAggregate")
        paths.getValue("/shop/cart/wow.lifecycle.archive").getValue("post")["operationId"].assert()
            .isEqualTo("shop.cart.wow.lifecycle.Archive.withoutId")

        val state = paths.getValue("/shop/cart/state").getValue("get")
        state["operationId"].assert().isEqualTo("shop.cart.state.withoutId")
        parameters(state).assert()
            .containsExactly("version", "at", "minVersion", "Wow-Scope", "If-None-Match", "Wow-Space")
        state["description"].toString().assert().contains("the caller's own aggregate").contains("wow.query.malformed")
        responses(state).assert().isEqualTo(responses(paths.getValue("/shop/cart/{id}/state").getValue("get")))
        val trace = paths.getValue("/shop/cart/state/trace").getValue("get")
        trace["operationId"].assert().isEqualTo("shop.cart.state.trace.withoutId")
        parameters(trace).assert().containsExactly("from", "to", "limit", "Wow-Scope", "Wow-Space")

        val operationIds = paths.values.flatMap { it.values }.map { it["operationId"] }
        operationIds.assert().doesNotHaveDuplicates()
        paths().keys.assert().doesNotContain("/shop/cart/state", "/shop/cart")
    }

    @Test
    fun `query routes should be documented for the models the edge serves`() {
        val snapshot = operation("post", "/shop/cart/snapshot/query")
        snapshot["operationId"].assert().isEqualTo("shop.cart.snapshot.query")
        snapshot["description"].toString().assert().contains("`aggregate`")
        @Suppress("UNCHECKED_CAST")
        val kinds = ((schema(responses(snapshot)["200"]) as Map<String, Any?>)["anyOf"] as List<Map<String, Any?>>)
        kinds.assert().hasSize(6)
        kinds[3].assert().isEqualTo(
            mapOf(
                "\$ref" to "#/components/schemas/wow.Snapshot",
                "properties" to mapOf("state" to ref("schemas", "sample.Cart_State")),
            ),
        )
        operation("get", "/shop/cart/snapshot/query")["operationId"].assert().isEqualTo("shop.cart.snapshot.describe")
        // A streamed list is resumable (decision D253): each row's id, the end event, Last-Event-ID.
        parameters(snapshot).assert().containsExactly("Wow-Scope", "Last-Event-ID", "Wow-Space")
        val ok = responses(snapshot)["200"]

        @Suppress("UNCHECKED_CAST")
        val streamed = content(ok as Map<String, Any?>)["text/event-stream"] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val events200 = streamed["x-wow-events"] as Map<String, Any?>
        events200["event"].assert().isEqualTo(listOf("row", "end", "error"))
        events200["id"].toString().assert().contains("Last-Event-ID")
        @Suppress("UNCHECKED_CAST")
        ((events200["end"] as Map<String, Any?>)["required"]).assert().isEqualTo(listOf("reason", "resumable"))
        (document.components("parameters")["Last-Event-ID"] as Map<*, *>)["in"].assert().isEqualTo("header")
        val events = operation("post", "/shop/order/events/query")
        // Every model aggregates on the unified engine (decision D235).
        events["description"].toString().assert().contains("`aggregate` (`{\"rows\"}`)")
        @Suppress("UNCHECKED_CAST")
        ((schema(responses(events)["200"]) as Map<String, Any?>)["anyOf"] as List<Any?>).assert().hasSize(6)
        paths().containsKey("/shop/cart/custom/query").assert().isFalse()
        // 429 is the store's query bulkhead (review R3.4-2); 409 a removed events index (#10433) or unseen table (#10345).
        responses(events).keys.assert().containsExactly(
            "200", "400", "401", "403", "404", "406", "408", "409", "413", "414", "415", "429", "431", "500", "503",
            "504",
        )
    }

    @Test
    fun `every query kind and dataset listing should answer a named object schema`() {
        val snapshot = operation("post", "/shop/cart/snapshot/query")

        @Suppress("UNCHECKED_CAST")
        val kinds = ((schema(responses(snapshot)["200"]) as Map<String, Any?>)["anyOf"] as List<Map<String, Any?>>)
        kinds.map { it["\$ref"] }.assert().containsExactly(
            "#/components/schemas/wow.ListResult",
            "#/components/schemas/wow.PagedList",
            "#/components/schemas/wow.CursorPage",
            "#/components/schemas/wow.Snapshot",
            "#/components/schemas/wow.CountResult",
            "#/components/schemas/wow.AggregationResult",
        )
        kinds[0].assert().isEqualTo(
            mapOf(
                "\$ref" to "#/components/schemas/wow.ListResult",
                "properties" to mapOf(
                    "list" to mapOf(
                        "type" to "array",
                        "items" to mapOf(
                            "\$ref" to "#/components/schemas/wow.Snapshot",
                            "properties" to mapOf("state" to ref("schemas", "sample.Cart_State")),
                        ),
                    ),
                ),
            ),
        )
        kinds[5].assert().isEqualTo(ref("schemas", "wow.AggregationResult"))
        val schemas = document.components("schemas").mapValues { (_, it) -> it as Map<*, *> }
        listOf(
            WowSchemas.LIST_RESULT,
            WowSchemas.PAGED_LIST,
            WowSchemas.CURSOR_PAGE,
            WowSchemas.SNAPSHOT,
            WowSchemas.EVENT_STREAM,
            WowSchemas.COUNT_RESULT,
            WowSchemas.AGGREGATION_RESULT,
            WowSchemas.DATASET_LIST,
        ).forEach { name ->
            schemas.getValue(name)["type"].assert().describedAs(name).isEqualTo("object")
        }
        schemas.getValue(WowSchemas.LIST_RESULT)["required"].assert().isEqualTo(listOf("list", "limited"))
        schemas.getValue(WowSchemas.AGGREGATION_RESULT)["required"].assert().isEqualTo(listOf("rows"))
        schemas.getValue(WowSchemas.DATASET_LIST)["required"].assert().isEqualTo(listOf("datasets"))
        schemaOf(responses(operation("get", "/wow/dataset"))["200"]).assert()
            .isEqualTo("#/components/schemas/wow.DatasetList")
    }

    @Test
    fun `the framework's endpoints should follow the options`() {
        paths().keys.assert().contains(
            "/wow/manifest",
            "/wow/openapi",
            "/wow/dataset",
            "/wow/dataset/{context}/{dataset}/query",
        )
        responses(operation("post", "/wow/dataset/{context}/{dataset}/query"))["404"]
            .assert().isEqualTo(ref("responses", "wow.dataset-query.404"))
        // The host runs a dataset's queries under the datasets' bulkhead: `wow.query.busy`, as a model's.
        responses(operation("post", "/wow/dataset/{context}/{dataset}/query"))["429"]
            .assert().isEqualTo(ref("responses", "wow.dataset-query.429"))
        val none = ManifestOpenApi.write(
            MANIFEST,
            OpenApiOptions(
                datasets = false,
                manifestEndpoint = false,
                openApiEndpoint = false,
                servers = listOf("https://shop.example"),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        (none["paths"] as Map<String, Any?>).keys.filter {
            it.startsWith(
                "/wow"
            )
        }.assert().isEmpty()
        none["servers"].assert().isEqualTo(listOf(mapOf("url" to "https://shop.example")))
    }

    @Test
    fun `every operation should take Wow-Space and list what the public port refuses before its route reads it`() {
        val operations = paths().flatMap { (path, item) ->
            @Suppress("UNCHECKED_CAST")
            (item as Map<String, Map<String, Any?>>).map { (method, operation) -> "$method $path" to operation }
        }
        operations.assert().hasSizeGreaterThan(20)
        operations.forEach { (name, operation) ->
            parameters(operation).assert().describedAs(name).contains("Wow-Space")
            val listed = responses(operation)
            listed.keys.assert().describedAs(name).contains("400", "401", "403", "406", "408", "414", "431")
            val timeoutName = (listed["408"] as Map<*, *>)["\$ref"].toString().substringAfterLast('/')
            response(timeoutName)["description"].toString().assert().describedAs(name)
                .isEqualTo(ErrorResponses.REQUEST_TIMEOUT.second)
                .contains("wow.http.read-timeout")
            codes(listed["400"]).assert().describedAs(name).contains(FrameworkCodes.REQUEST_MALFORMED)
            codes(listed["401"]).assert().describedAs(name).contains(FrameworkCodes.AUTH_UNAUTHENTICATED)
            codes(listed["403"]).assert().describedAs(name).contains(FrameworkCodes.AUTH_FORBIDDEN)
            // A body over the codecs' limit is 413, one of another type than JSON 415: on a route that reads one.
            val body = operation.containsKey("requestBody")
            listed.keys.containsAll(listOf("413", "415")).assert().describedAs(name).isEqualTo(body)
            listed.keys.any { it == "413" || it == "415" }.assert().describedAs(name).isEqualTo(body)
        }
    }

    @Test
    fun `snapshot and dataset answers should declare Wow-Rebuilding, and event answers should not`() {
        val rebuilding = mapOf("Wow-Rebuilding" to ref("headers", "Wow-Rebuilding"))

        @Suppress("UNCHECKED_CAST")
        fun headers(operation: Map<String, Any?>, status: String): Map<String, Any?> =
            (responses(operation)[status] as Map<String, Any?>)["headers"] as Map<String, Any?>? ?: emptyMap()
        val query = operation("post", "/shop/cart/snapshot/query")
        headers(query, "200").assert().isEqualTo(rebuilding)
        val describe = operation("get", "/shop/cart/snapshot/query")
        val tagged = mapOf("ETag" to ref("headers", "ETag"), "Cache-Control" to ref("headers", "Cache-Control"))
        headers(describe, "200").assert().isEqualTo(tagged + rebuilding)
        headers(describe, "304").assert().isEqualTo(tagged + rebuilding)
        // A 304 carries the tag it was answered for, and its Cache-Control, as the 200 does.
        val tags = listOf("ETag", "Cache-Control")
        headers(operation("get", "/shop/cart/{id}/state"), "304").keys.assert().containsExactlyElementsOf(tags)
        headers(operation("post", "/shop/order/events/query"), "200").assert().isEmpty()
        headers(operation("get", "/shop/order/events/query"), "200").keys.assert().containsExactlyElementsOf(tags)
        headers(operation("post", "/wow/dataset/{context}/{dataset}/query"), "200").assert().isEqualTo(rebuilding)
        headers(operation("get", "/wow/dataset/{context}/{dataset}/query"), "200").assert()
            .isEqualTo(tagged + rebuilding)
        headers(operation("get", "/wow/dataset/{context}/{dataset}/query"), "304").assert()
            .isEqualTo(tagged + rebuilding)
        (document.components("headers")["Wow-Rebuilding"] as Map<*, *>)["schema"].assert()
            .isEqualTo(mapOf("type" to "string", "enum" to listOf("true")))
    }

    @Test
    fun `a dataset's descriptor should take the scope its caller reads in, and a model's descriptor should not`() {
        parameters(operation("get", "/wow/dataset/{context}/{dataset}/query")).assert()
            .containsExactly("context", "dataset", "Wow-Scope", "If-None-Match", "Wow-Space")
        // A model's descriptor reads no scope (#8997): only If-None-Match and the space header, like a document.
        parameters(operation("get", "/shop/cart/snapshot/query")).assert().containsExactly("If-None-Match", "Wow-Space")
        parameters(operation("get", "/shop/order/events/query")).assert().containsExactly("If-None-Match", "Wow-Space")
    }

    @Test
    fun `a wait plan should be bounded as the edge bounds it`() {
        val wait = document.components("parameters")["Wow-Wait"] as Map<*, *>
        wait["schema"].assert().isEqualTo(mapOf("type" to "string", "maxLength" to WaitHeader.MAX_LENGTH))
        // The node's own bound, not only the grammar's (#7063): a plan of 17 to 32 hops is refused by default.
        wait["description"].toString().assert()
            .contains("4096 characters", "`wow.wait.max-hops` (16 by default, 32 at most)", "`wow.wait.invalid`")
    }

    @Test
    fun `a command's event stream should say what it answers before and after the command is accepted`() {
        val description = response("wow.command.200")["description"].toString()
        description.assert().contains(
            "a refusal before the command is accepted is the problem it is",
            "once accepted, the answer is 200 and no other status",
            "`: keep-alive`",
            "`wow.wait.timeout`",
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `command and lifecycle routes whose id variable is not spelled id emit a matching path parameter`() {
        val renamed = OWNED.copyWith(
            contexts = OWNED.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { command ->
                                when (command.name) {
                                    "CreateCart" -> command.copyWith(
                                        routes = listOf(
                                            RouteManifest(CommandRoutes.POST, "/shop/cart/{cartId}/create-cart"),
                                            RouteManifest(CommandRoutes.POST, "/shop/cart/create-cart"),
                                        ),
                                    )

                                    SystemCommands.DELETE_AGGREGATE -> command.copyWith(
                                        routes = listOf(
                                            RouteManifest(CommandRoutes.DELETE, "/shop/cart/{cartId}"),
                                            RouteManifest(CommandRoutes.DELETE, "/shop/cart"),
                                        ),
                                    )

                                    else -> command
                                }
                            },
                        )
                    },
                )
            },
        )
        val rendered = ManifestOpenApi.write(renamed)
        OpenApiChecks.check(rendered)
        val renderedPaths = rendered["paths"] as Map<String, Map<String, Any?>>
        val createById = renderedPaths.getValue("/shop/cart/{cartId}/create-cart").getValue("post") as Map<String, Any?>
        createById["operationId"].assert().isEqualTo("shop.cart.CreateCart")
        val createParam = (createById["parameters"] as List<*>).first() as Map<*, *>
        createParam["name"].assert().isEqualTo("cartId")
        createParam["in"].assert().isEqualTo("path")
        createParam["required"].assert().isEqualTo(true)
        val deleteById = renderedPaths.getValue("/shop/cart/{cartId}").getValue("delete") as Map<String, Any?>
        deleteById["operationId"].assert().isEqualTo("shop.cart.wow.lifecycle.DeleteAggregate")
        deleteById["description"].toString().assert().doesNotContain("caller's own aggregate")
        val deleteParam = (deleteById["parameters"] as List<*>).first() as Map<*, *>
        deleteParam["name"].assert().isEqualTo("cartId")
        deleteParam["in"].assert().isEqualTo("path")
        val deleteOwn = renderedPaths.getValue("/shop/cart").getValue("delete") as Map<String, Any?>
        deleteOwn["operationId"].assert().isEqualTo("shop.cart.wow.lifecycle.DeleteAggregate.withoutId")
        deleteOwn["description"].toString().assert().contains("caller's own aggregate")
    }

    /** The codes the component response [reference] lists. */
    @Suppress("UNCHECKED_CAST")
    private fun codes(reference: Any?): List<String> {
        val name = (reference as Map<String, Any?>).getValue("\$ref").toString().substringAfterLast('/')
        return response(name)["x-wow-error-codes"] as List<String>? ?: emptyList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun paths(): Map<String, Map<String, Any?>> = document["paths"] as Map<String, Map<String, Any?>>

    /** The paths of [of] that start with [prefix]. */
    @Suppress("UNCHECKED_CAST")
    private fun paths(prefix: String, of: Map<String, Any?>): List<String> =
        (of["paths"] as Map<String, Any?>).keys.filter { it.startsWith(prefix) }

    @Suppress("UNCHECKED_CAST")
    private fun operation(method: String, path: String): Map<String, Any?> =
        checkNotNull(paths()[path]?.get(method)) { "No $method $path in ${paths().keys}" } as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun response(name: String): Map<String, Any?> = document.components("responses")[name] as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun schemaOf(body: Any?): Any? = (schema(body) as Map<String, Any?>)["\$ref"]

    private fun parameters(operation: Map<String, Any?>): List<String> =
        (operation["parameters"] as List<*>).map { (it as Map<*, *>)["\$ref"].toString().substringAfterLast('/') }

    private companion object {
        /** [MANIFEST] with its cart's id its owner's: every command, lifecycle ones too, also routed by no id. */
        val OWNED = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        if (aggregate.name != "cart") return@map aggregate
                        aggregate.copyWith(
                            idSource = AggregateIdSource.OWNER,
                            commands = aggregate.commands.map { command ->
                                when {
                                    command.name.startsWith("wow.lifecycle.") ->
                                        SystemCommands.lifecycle("shop", "cart", command.name, owned = true)

                                    command.system -> command
                                    else -> command.copyWith(
                                        routes = CommandRoutes.of("shop", "cart", command.name, command.creation, true),
                                    )
                                }
                            },
                        )
                    },
                )
            },
        )
    }
}

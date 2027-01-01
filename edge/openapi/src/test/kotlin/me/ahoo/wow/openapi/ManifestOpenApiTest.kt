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
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import org.junit.jupiter.api.Test

class ManifestOpenApiTest {
    private val document = ManifestOpenApi.write(MANIFEST)

    @Test
    fun `the document should be a well-formed OpenAPI 3_1 document`() {
        OpenApiChecks.check(document)
        document["openapi"].assert().isEqualTo("3.1.0")
        // OpenAPI 3.1's default dialect extends the schemas' 2020-12, and Swagger UI takes no other (UI-63).
        document.containsKey("jsonSchemaDialect").assert().isFalse()
        document.containsKey("servers").assert().isFalse()
    }

    @Test
    fun `info should name the service, or the options' title and no version for a fragment`() {
        info(document).assert().isEqualTo(mapOf("title" to "shop-service", "version" to "1.2.0"))
        val fragment = ManifestOpenApi.write(MANIFEST.copyWith(service = null), OpenApiOptions(title = "Shop"))
        info(fragment).assert().isEqualTo(mapOf("title" to "Shop", "version" to ManifestOpenApi.UNVERSIONED))
        ManifestOpenApi.write(MANIFEST.copyWith(service = ServiceInfo("shop")))
            .let(::info)["version"].assert().isEqualTo(ManifestOpenApi.UNVERSIONED)
    }

    @Test
    fun `tags should be one per aggregate, described by it or by its context, then the framework's`() {
        @Suppress("UNCHECKED_CAST")
        val tags = document["tags"] as List<Map<String, Any?>>
        tags.map { it["name"] }.assert()
            .containsExactly("shop.cart", "shop.order", ManifestOpenApi.FRAMEWORK_TAG)
        tags[0]["description"].assert().isEqualTo("The shop")
        tags[1]["description"].assert().isEqualTo("An order")
    }

    @Test
    fun `a lifecycle body and a command description the Manifest holds should be the document's`() {
        val body = mapOf(
            "type" to "object",
            "properties" to mapOf("spaceId" to mapOf("type" to "string", "minLength" to 1)),
            "required" to listOf("spaceId"),
        )
        val described = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map {
                                if (it.name == "PutItem") {
                                    it.copyWith(description = "Puts an item into the cart.")
                                } else {
                                    it
                                }
                            },
                        )
                    },
                )
            },
            defs = MANIFEST.defs + ("wow.lifecycle.TransferSpace" to body),
        )
        val written = ManifestOpenApi.write(described)
        OpenApiChecks.check(written)
        @Suppress("UNCHECKED_CAST")
        val schemas = (written["components"] as Map<String, Any?>)["schemas"] as Map<String, Any?>
        schemas["wow.lifecycle.TransferSpace"].assert().isEqualTo(body)
        val transfers = schemas.keys.filter { it.startsWith("wow.lifecycle.TransferSpace") }
        transfers.assert().containsExactly("wow.lifecycle.TransferSpace")
        val delete = schemas["wow.lifecycle.DeleteAggregate"]
        delete.assert().isEqualTo(WowSchemas.LIFECYCLE["wow.lifecycle.DeleteAggregate"])
        @Suppress("UNCHECKED_CAST")
        val put = ((written["paths"] as Map<String, Any?>)["/shop/cart/{id}/put-item"] as Map<String, Any?>)["post"]
            as Map<String, Any?>
        put["description"].toString().assert().startsWith("Puts an item into the cart. Sends `shop.cart.PutItem`.")
    }

    @Test
    fun `the security schemes should be the document's components and its global security`() {
        document.containsKey("security").assert().isFalse()
        @Suppress("UNCHECKED_CAST")
        (document["components"] as Map<String, Any?>).containsKey("securitySchemes").assert().isFalse()
        val secured = ManifestOpenApi.write(
            MANIFEST,
            OpenApiOptions().withSecuritySchemes(
                linkedMapOf(
                    "bearer" to OpenApiSecurityScheme.bearer("JWT", "CoSec's access token."),
                    "user" to OpenApiSecurityScheme.header("X-User"),
                ),
            ),
        )
        OpenApiChecks.check(secured)
        // One requirement naming every scheme: a caller presents them together (UI-65).
        secured["security"].assert().isEqualTo(
            listOf(mapOf("bearer" to emptyList<String>(), "user" to emptyList()))
        )
        @Suppress("UNCHECKED_CAST")
        (secured["components"] as Map<String, Any?>)["securitySchemes"].assert().isEqualTo(
            mapOf(
                "bearer" to mapOf(
                    "type" to "http",
                    "description" to "CoSec's access token.",
                    "scheme" to "bearer",
                    "bearerFormat" to "JWT",
                ),
                "user" to mapOf("type" to "apiKey", "name" to "X-User", "in" to "header"),
            ),
        )
    }

    @Test
    fun `the checks should catch a schema that is not JSON Schema and a dangling reference`() {
        val broken = ManifestOpenApi.write(
            MANIFEST.copyWith(
                defs = MANIFEST.defs + ("sample.Item" to mapOf("type" to 5, "items" to mapOf("\$ref" to "#/\$defs/x"))),
            ),
        )
        OpenApiChecks.problems(broken).assert().anyMatch { it.startsWith("schema sample.Item:") }
            .anyMatch { it == "\$ref #/components/schemas/x resolves to nothing" }
    }

    @Test
    fun `ops routes should be omitted by default and documented as valid OpenAPI 3_1 when ops is enabled`() {
        @Suppress("UNCHECKED_CAST")
        val defaultPaths = (document["paths"] as Map<String, Any?>).keys
        defaultPaths.filter { it.startsWith("/wow/ops/") }.assert().isEmpty()

        val withOps = ManifestOpenApi.write(
            MANIFEST,
            OpenApiOptions.of(ops = true).withSecuritySchemes(
                mapOf("bearer" to OpenApiSecurityScheme.bearer("JWT")),
            ),
        )
        OpenApiChecks.check(withOps)
        @Suppress("UNCHECKED_CAST")
        val tags = (withOps["tags"] as List<Map<String, Any?>>).map { it["name"] }
        tags.assert().contains(ManifestOpenApi.OPS_TAG)

        @Suppress("UNCHECKED_CAST")
        val paths = withOps["paths"] as Map<String, Map<String, Map<String, Any?>>>
        paths.keys.assert().contains(
            "/wow/ops/schedules/run-job",
            "/wow/ops/schedules/fire-timer",
            "/wow/ops/parked/list",
            "/wow/ops/parked/entry",
            "/wow/ops/parked/retry",
            "/wow/ops/parked/skip",
            "/wow/ops/parked/mark-recoverable",
            "/wow/ops/parked/apply-retry-spec",
            "/wow/ops/subscriptions",
            "/wow/ops/query-indexes/drop-unplanned",
        )
        val runJob = paths.getValue("/wow/ops/schedules/run-job").getValue("post")
        runJob["operationId"].assert().isEqualTo("wow.ops.schedules.runJob")
        runJob["tags"].assert().isEqualTo(listOf(ManifestOpenApi.OPS_TAG))
        runJob[Json.EXPERIMENTAL].assert().isEqualTo(true)

        @Suppress("UNCHECKED_CAST")
        val runJobOk = (runJob["responses"] as Map<String, Map<String, Any?>>).getValue("200")

        @Suppress("UNCHECKED_CAST")
        val runJobContent = runJobOk["content"] as Map<String, Map<String, Any?>>

        @Suppress("UNCHECKED_CAST")
        val runJobSchema = runJobContent.getValue("application/json")["schema"] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val statusSchema = (runJobSchema["properties"] as Map<String, Map<String, Any?>>).getValue("status")
        statusSchema["enum"].assert().isEqualTo(
            listOf("executed", "dispatched", "no-work", "disabled", "in-progress", "failed"),
        )
        assertOpsStatuses(withOps, paths)
        assertOpsBodiesClosed(paths)
    }

    @Test
    fun `parked list request schema should bound limit to ParkedOps MAX_LIMIT`() {
        val withOps = ManifestOpenApi.write(MANIFEST, OpenApiOptions.of(ops = true))

        @Suppress("UNCHECKED_CAST")
        val paths = withOps["paths"] as Map<String, Map<String, Map<String, Any?>>>

        @Suppress("UNCHECKED_CAST")
        val parkedListBody = paths.getValue("/wow/ops/parked/list").getValue("post")["requestBody"]
            as Map<String, Map<String, Map<String, Any?>>>

        @Suppress("UNCHECKED_CAST")
        val parkedListSchema = parkedListBody.getValue("content").getValue("application/json")["schema"]
            as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val parkedLimit = (parkedListSchema["properties"] as Map<String, Map<String, Any?>>).getValue("limit")
        parkedLimit["minimum"].assert().isEqualTo(1)
        parkedLimit["maximum"].assert().isEqualTo(WowHttpContract.MAX_PARKED_LIST_LIMIT)
        @Suppress("UNCHECKED_CAST")
        val components = withOps["components"] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val schemas = components["schemas"] as Map<String, Any?>
        val wrapped = withOps + (
            "components" to (components + ("schemas" to (schemas + ("__parked_list__" to parkedListSchema))))
            )
        OpenApiChecks.validate(wrapped, "__parked_list__", """{"limit":1000}""").assert().isEmpty()
        OpenApiChecks.validate(wrapped, "__parked_list__", """{"limit":1001}""").assert().isNotEmpty()
    }

    @Test
    fun `an action on a parked entry should name its parking by parkingId, required to skip and never blank`() {
        val withOps = ManifestOpenApi.write(MANIFEST, OpenApiOptions.of(ops = true))
        val entry = """"subscription":"shop.S.on","context":"shop","aggregate":"cart","tenantId":"t","id":"c-1""""
        val actions = mapOf(
            "retry" to "",
            "skip" to "",
            "mark-recoverable" to ""","recoverable":"unrecoverable"""",
            "apply-retry-spec" to ""","maxRetries":1""",
        )
        actions.forEach { (action, members) ->
            val schema = requestSchemaOf(withOps, "/wow/ops/parked/$action")
            fun problemsOf(more: String) = problemsOf(withOps, schema, "{$entry$members$more}")
            problemsOf(""","parkingId":"park-1"""").assert().describedAs(action).isEmpty()
            problemsOf("").isEmpty().assert().describedAs("$action without a parking").isEqualTo(action != "skip")
            problemsOf(""","parkingId":""""").assert().describedAs(action).isNotEmpty()
            problemsOf(""","parkingId":"  """").assert().describedAs(action).isNotEmpty()
            problemsOf(""","parkingId":1""").assert().describedAs(action).isNotEmpty()
            // The time a parking was named by before is no member of a body any more.
            problemsOf(""","parkingId":"park-1","failedAt":1""").assert().describedAs(action).isNotEmpty()
        }
    }

    @Test
    fun `a parked entry's response should hold its parkingId, but where its caller may not read it`() {
        val withOps = ManifestOpenApi.write(MANIFEST, OpenApiOptions.of(ops = true))
        val named = """"subscription":"shop.S.on","aggregate":""" +
            """{"context":"shop","name":"cart","tenantId":"t","id":"c-1"}"""
        val unnamed = """{$named,"service":"shop-service","group":"shop","fromVersion":1,"fromPosition":null,""" +
            """"reason":"down","failedAt":1,"retries":0,"lastRetryAt":null,"retrySpec":""" +
            """{"maxRetries":3,"initialBackoff":"PT1M","claimTtl":"PT2M","applied":false},"recoverable":"unknown",""" +
            """"request":null,"status":"scheduled","nextRetryAt":2}"""
        val entry = unnamed.dropLast(1) + ""","parkingId":"park-1"}"""
        mapOf<String, (String) -> String>(
            "list" to { """{"entries":[$it],"next":null}""" },
            "entry" to { it },
            "retry" to { """{"outcome":"parked","entry":$it}""" },
            "skip" to { """{"outcome":"requested","entry":$it}""" },
        ).forEach { (route, answerOf) ->
            val schema = responseSchemaOf(withOps, "/wow/ops/parked/$route")
            problemsOf(withOps, schema, answerOf(entry)).assert().describedAs(route).isEmpty()
            problemsOf(withOps, schema, answerOf(unnamed)).assert().describedAs(route).isNotEmpty()
        }
        listOf("retry", "skip").forEach { route ->
            val schema = responseSchemaOf(withOps, "/wow/ops/parked/$route")
            problemsOf(withOps, schema, """{"outcome":"resolved"}""").assert().describedAs(route).isEmpty()
        }
        // A caller that may change the entry and not read it is answered what it named alone.
        listOf("mark-recoverable", "apply-retry-spec").forEach { route ->
            val schema = responseSchemaOf(withOps, "/wow/ops/parked/$route")
            problemsOf(withOps, schema, entry).assert().describedAs(route).isEmpty()
            problemsOf(withOps, schema, "{$named}").assert().describedAs(route).isEmpty()
            @Suppress("UNCHECKED_CAST")
            (schema["properties"] as Map<String, Any?>).keys.assert().describedAs(route).contains("parkingId")
        }
    }

    /** What [instance] breaks of [schema], an inline one of [document]'s. */
    private fun problemsOf(document: Map<String, Any?>, schema: Map<String, Any?>, instance: String): List<String> {
        @Suppress("UNCHECKED_CAST")
        val components = document["components"] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val schemas = components["schemas"] as Map<String, Any?>
        val wrapped = document + ("components" to (components + ("schemas" to (schemas + ("__inline__" to schema)))))
        return OpenApiChecks.validate(wrapped, "__inline__", instance)
    }

    private fun requestSchemaOf(document: Map<String, Any?>, path: String): Map<String, Any?> =
        jsonSchemaOf(operationOf(document, path)["requestBody"])

    private fun responseSchemaOf(document: Map<String, Any?>, path: String): Map<String, Any?> =
        jsonSchemaOf((operationOf(document, path)["responses"] as Map<*, *>)["200"])

    @Suppress("UNCHECKED_CAST")
    private fun operationOf(document: Map<String, Any?>, path: String): Map<String, Any?> =
        (document["paths"] as Map<String, Map<String, Map<String, Any?>>>).getValue(path).getValue("post")

    @Suppress("UNCHECKED_CAST")
    private fun jsonSchemaOf(body: Any?): Map<String, Any?> =
        (body as Map<String, Map<String, Map<String, Any?>>>).getValue("content").getValue("application/json")
            .getValue("schema") as Map<String, Any?>

    /** An operator's route refuses a body member it does not take (#10441), and its request schema says so. */
    private fun assertOpsBodiesClosed(paths: Map<String, Map<String, Map<String, Any?>>>) {
        OPS_STATUSES.keys.filter { (_, method) -> method == "post" }.forEach { (path, method) ->
            val operation = paths.getValue(path).getValue(method)

            @Suppress("UNCHECKED_CAST")
            val body = operation["requestBody"] as Map<String, Map<String, Map<String, Any?>>>

            @Suppress("UNCHECKED_CAST")
            val schema = body.getValue("content").getValue("application/json")["schema"] as Map<String, Any?>
            schema["additionalProperties"].assert().describedAs(path).isEqualTo(false)
        }
    }

    private fun assertOpsStatuses(
        document: Map<String, Any?>,
        paths: Map<String, Map<String, Map<String, Any?>>>,
    ) {
        @Suppress("UNCHECKED_CAST")
        val responseComponents = (document["components"] as Map<String, Map<String, Map<String, Any?>>>)
            .getValue("responses")
        OPS_STATUSES.forEach { (route, statuses) ->
            val (path, method) = route
            val responses = responsesOf(paths, path, method)
            responses.keys.assert().describedAs("${method.uppercase()} $path").containsExactlyElementsOf(statuses)
            val unexpectedRef = responses.getValue("500").getValue("\$ref").toString().substringAfterLast('/')
            val unexpected = responseComponents.getValue(unexpectedRef)
            unexpected["description"].assert().describedAs(unexpectedRef).isEqualTo(ErrorResponses.UNEXPECTED.second)
            unexpected.assert().describedAs(unexpectedRef).doesNotContainKey("x-wow-error-codes")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun responsesOf(
        paths: Map<String, Map<String, Map<String, Any?>>>,
        path: String,
        method: String,
    ): Map<String, Map<String, Any?>> =
        paths.getValue(path).getValue(method)["responses"] as Map<String, Map<String, Any?>>

    private fun info(document: Map<String, Any?>): Map<String, Any?> =
        (document["info"] as Map<*, *>).filterKeys { it != "description" }.mapKeys { it.key.toString() }

    private companion object {
        val OPS_BODY_FOUND = listOf(
            "200", "400", "401", "403", "404", "406", "408", "413", "414", "415", "431", "500", "503",
        )
        val OPS_BODY_CONFLICT = listOf(
            "200", "400", "401", "403", "404", "406", "408", "409", "413", "414", "415", "431", "500", "503",
        )
        val OPS_PARKED_ASYNC = listOf(
            "200", "202", "400", "401", "403", "404", "406", "408", "409", "413", "414", "415", "431", "500", "503",
        )
        val OPS_STATUSES = mapOf(
            ("/wow/ops/schedules/run-job" to "post") to OPS_BODY_FOUND,
            ("/wow/ops/schedules/fire-timer" to "post") to OPS_BODY_FOUND,
            ("/wow/ops/parked/list" to "post") to listOf(
                "200", "400", "401", "403", "406", "408", "413", "414", "415", "431", "500", "503",
            ),
            ("/wow/ops/parked/entry" to "post") to OPS_BODY_FOUND,
            ("/wow/ops/parked/retry" to "post") to OPS_PARKED_ASYNC,
            ("/wow/ops/parked/skip" to "post") to OPS_PARKED_ASYNC,
            ("/wow/ops/parked/mark-recoverable" to "post") to OPS_BODY_CONFLICT,
            ("/wow/ops/parked/apply-retry-spec" to "post") to OPS_BODY_CONFLICT,
            ("/wow/ops/subscriptions" to "get") to listOf(
                "200", "400", "401", "403", "406", "408", "414", "431", "500", "503",
            ),
            ("/wow/ops/query-indexes/drop-unplanned" to "post") to OPS_BODY_CONFLICT,
        )
    }
}

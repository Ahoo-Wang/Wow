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
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.components
import me.ahoo.wow.openapi.OpenApiFixtures.ref
import me.ahoo.wow.openapi.OpenApiFixtures.responses
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The error responses of the document ([ErrorResponses]): their statuses, and one registration per name. */
class ErrorResponsesTest {
    private val document = ManifestOpenApi.write(MANIFEST)

    @Test
    fun `the host's error statuses should win over the tables`() {
        val document = ManifestOpenApi.write(
            MANIFEST,
            OpenApiOptions(
                errorStatuses = mapOf(FrameworkCodes.AGGREGATE_VERSION_MISMATCH to 409, "shop.cart.full" to 400),
            ),
        )

        @Suppress("UNCHECKED_CAST")
        val responses = (document["components"] as Map<String, Any?>)["responses"] as Map<String, Map<String, Any?>>
        responses.keys.assert().doesNotContain("shop.command.412")
        (responses.getValue("shop.command.400")["x-wow-error-codes"] as List<*>).assert().contains("shop.cart.full")
        OpenApiChecks.check(document)
    }

    @Test
    fun `each operation should list what its route answers, and no code of another route's`() {
        // A service route's, a job's, a filter's and a timer's codes are no command route's (#7317).
        ErrorResponses.COMMAND.assert().doesNotContain(
            FrameworkCodes.ROUTE_MALFORMED,
            FrameworkCodes.SCHEDULE_JOB_INVALID,
            FrameworkCodes.SCHEDULE_NOT_DUE,
            FrameworkCodes.REQUEST_RATE_LIMITED,
            FrameworkCodes.AUTH_UNAVAILABLE,
        )
        ErrorResponses.JOB_COMMAND.assert().isEqualTo(ErrorResponses.COMMAND + FrameworkCodes.SCHEDULE_JOB_INVALID)
        // A streamed list while the node stops; a model's table the store cannot answer from now: a snapshot table or
        // events index removed (#10433), and either model's that the store's query-data-source does not see (#10345).
        codes(component("wow.query.503")).assert().contains(FrameworkCodes.NODE_CLOSING)
        listOf("/shop/cart/snapshot/query", "/shop/order/events/query").forEach { path ->
            responses(operation("post", path))["409"].assert().describedAs(path)
                .isEqualTo(ref("responses", "wow.query.409"))
        }
        codes(component("wow.query.409")).assert().containsExactly(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        // A dataset not served is a dataset query's alone; undecided read-authorizer outages are shared by every read.
        ErrorResponses.QUERY.assert().doesNotContain(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
        listOf(
            ErrorResponses.STATE,
            ErrorResponses.STATE_READ,
            ErrorResponses.QUERY,
            ErrorResponses.DESCRIPTOR,
            ErrorResponses.DATASET_QUERY,
            ErrorResponses.DATASET_DESCRIPTOR,
            ErrorResponses.DATASET_LIST,
        ).forEach { readCodes ->
            readCodes.assert().contains(
                FrameworkCodes.QUERY_FAILED,
                FrameworkCodes.QUERY_BUSY,
                FrameworkCodes.QUERY_TIMEOUT,
                FrameworkCodes.STORAGE_UNAVAILABLE,
                FrameworkCodes.REQUEST_RATE_LIMITED,
                FrameworkCodes.AUTH_UNAVAILABLE,
                FrameworkCodes.PEER_UNAVAILABLE,
            )
        }
        // Descriptors answer decided malformed-caller denials; the dataset catalog omits refused datasets instead.
        ErrorResponses.DESCRIPTOR.assert().contains(FrameworkCodes.QUERY_MALFORMED)
        ErrorResponses.DATASET_DESCRIPTOR.assert().contains(FrameworkCodes.QUERY_MALFORMED)
        ErrorResponses.DATASET_LIST.assert().doesNotContain(FrameworkCodes.QUERY_MALFORMED)
        ErrorResponses.DATASET_QUERY.assert().isEqualTo(ErrorResponses.QUERY + FrameworkCodes.QUERY_DATASET_NOT_FOUND)
        ErrorResponses.DATASET_DESCRIPTOR.assert().isEqualTo(
            ErrorResponses.DESCRIPTOR +
                FrameworkCodes.QUERY_DATASET_UNAVAILABLE +
                FrameworkCodes.QUERY_DATASET_NOT_FOUND,
        )
        listOf("wow.command.500", "wow.query.500", "wow.descriptor.500").forEach { name ->
            component(name)["description"].toString().assert().describedAs(name)
                .contains(ErrorResponses.UNEXPECTED.second)
        }
    }

    @Test
    fun `state and descriptor responses should carry authorizer failure codes and read-route wording`() {
        listOf("wow.state.503", "wow.query.503", "wow.descriptor.503").forEach { name ->
            component(name)["description"].toString().assert().describedAs(name)
                .doesNotContain("governed dataset source", "Only CoSec's refusals carry it")
        }
        listOf("wow.state.403", "wow.query.403", "wow.descriptor.403").forEach { name ->
            component(name)["description"].toString().assert().describedAs(name)
                .contains("A read authorizer may refuse with another code instead")
        }
        component("wow.descriptor.400")["description"].toString().assert()
            .contains(FrameworkCodes.QUERY_MALFORMED)
            .doesNotContain("query body")
        // Broken history (`wow.aggregate.history-incomplete`), authorizer/schema query failures, and timeouts.
        listOf("/shop/cart/{id}/state", "/shop/cart/{id}/state/trace").forEach { path ->
            responses(operation("get", path))["500"].assert().isEqualTo(ref("responses", "wow.state.500"))
            responses(operation("get", path))["504"].assert().isEqualTo(ref("responses", "wow.state.504"))
        }
        component("wow.state.500").let {
            it["description"].toString().assert().contains(ErrorResponses.UNEXPECTED.second)
            codes(it).assert().containsExactly(
                FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
                FrameworkCodes.QUERY_FAILED,
            )
        }
        listOf("wow.state.504", "wow.descriptor.504").forEach { name ->
            val timeout = component(name)
            codes(timeout).assert().describedAs(name).containsExactly(FrameworkCodes.QUERY_TIMEOUT)
            timeout["description"].toString().assert().describedAs(name).doesNotContain("narrow it")
            timeout.containsKey("headers").assert().describedAs(name).isFalse()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun operation(method: String, path: String): Map<String, Any?> =
        ((document["paths"] as Map<String, Map<String, Any?>>).getValue(path)).getValue(method) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun component(name: String): Map<String, Any?> =
        document.components("responses").getValue(name) as Map<String, Any?>

    private fun codes(response: Map<String, Any?>): List<*> = response["x-wow-error-codes"] as List<*>

    /**
     * [MANIFEST] with what it lacks for the routes that differ at some statuses alone: the job commands of a context
     * with a job, and service routes without a body (a `GET`), with an empty one (a `POST`) and with a body (a `PUT`).
     */
    private val routed = MANIFEST.copyWith(
        contexts = MANIFEST.contexts.map { context ->
            context.copyWith(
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
                routes = listOf(
                    ServiceRouteManifest("read", RouteManifest("GET", "/shop/marks")),
                    ServiceRouteManifest("mark", RouteManifest("POST", "/shop/marks")),
                    ServiceRouteManifest(
                        "put",
                        RouteManifest("PUT", "/shop/marks"),
                        request = mapOf("type" to "object"),
                    ),
                ),
            )
        },
    )

    /** The codes each operation of [document] lists, by status: `<METHOD> <path>` to status to codes. */
    @Suppress("UNCHECKED_CAST")
    private fun listings(document: Map<String, Any?>): Map<String, Map<String, Set<String>>> {
        val components = document.components("responses")
        return (document["paths"] as Map<String, Map<String, Any?>>).flatMap { (path, item) ->
            item.filterValues { it is Map<*, *> && "responses" in it }.map { (method, operation) ->
                val byStatus = responses(operation as Map<String, Any?>).mapNotNull { (status, response) ->
                    val ref = (response as Map<String, Any?>)["\$ref"] as? String ?: return@mapNotNull null
                    val component = components.getValue(ref.substringAfterLast('/')) as Map<String, Any?>
                    status to (component["x-wow-error-codes"] as? List<String>).orEmpty().toSet()
                }.toMap()
                "${method.uppercase()} $path" to byStatus
            }
        }.toMap()
    }

    @Test
    fun `a code moved to any status by a host's override is listed by each operation that lists it, there (#9829)`() {
        // Routes of one kind differ at some statuses alone: the state read and the trace, the job command and the
        // command, the lifecycle commands (If-Match) and the snapshot rebuild, and the service routes with and without
        // a body (413, 415). A host may move any code to any status.
        val filters = listOf(FrameworkCodes.REQUEST_RATE_LIMITED)
        val options = OpenApiOptions(filterCodes = filters)
        val defaults = ManifestOpenApi.write(routed, options)
        OpenApiChecks.check(defaults)
        // The tables' statuses keep the plain names: no list is named by its content.
        defaults.components("responses").keys.filter { Regex("\\.[0-9a-f]{8}$").containsMatchIn(it) }.assert()
            .isEmpty()
        val listed = listings(defaults)
        listed.keys.assert().contains("GET /shop/marks", "POST /shop/marks", "PUT /shop/marks")
        listed.keys.filter { "/schedule/" in it }.assert().isNotEmpty()
        val codes = (
            ErrorResponses.ROUTE + ErrorResponses.PUBLIC + ErrorResponses.STATE_READ + ErrorResponses.QUERY +
                FrameworkCodes.SCHEDULE_JOB_INVALID + FrameworkCodes.AGGREGATE_VERSION_MISMATCH + filters
            ).distinct()
        val statuses = (FrameworkErrors.ALL.map { it.status } + listOf(412, 413, 415)).distinct().sorted()
        val overrides = codes.flatMap { code -> statuses.map { mapOf(code to it) } } +
            // Two at once: one code to a status a body route alone lists, another to a status only a read lists.
            listOf(mapOf(FrameworkCodes.ROUTE_MALFORMED to 413, FrameworkCodes.QUERY_MALFORMED to 409))
        overrides.forEach { override ->
            val moved = ManifestOpenApi.write(routed, OpenApiOptions(errorStatuses = override, filterCodes = filters))
            OpenApiChecks.check(moved)
            val now = listings(moved)
            listed.forEach { (operation, byStatus) ->
                val before = byStatus.values.flatten().toSet()
                // No operation loses or gains a code; each it lists that moved is listed at the status it moved to.
                now.getValue(operation).values.flatten().toSet().assert().describedAs("$operation, $override")
                    .isEqualTo(before)
                override.filterKeys { it in before }.forEach { (code, status) ->
                    now.getValue(operation)[status.toString()].orEmpty().assert()
                        .describedAs("$operation, $override").contains(code)
                }
            }
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `dataset query, descriptor, and catalog responses should align 503, 429, and 500 codes without host filters`() {
        val datasetPath = "/wow/dataset/{context}/{dataset}/query"
        val doc = ManifestOpenApi.write(MANIFEST, OpenApiOptions.of(datasets = true))
        OpenApiChecks.check(doc)

        val query503 = responseOf(doc, "post", datasetPath, "503")!!
        codes(query503).assert().containsExactly(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.NODE_CLOSING,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )
        query503["description"].toString().assert().contains("governed dataset source")
            .doesNotContain("Only CoSec's refusals carry it")
        (query503["headers"] as Map<String, Any?>).assert().containsKey(WowHttpContract.RETRY_AFTER_HEADER)
        codes(responseOf(doc, "post", datasetPath, "429")!!).assert().containsExactly(
            FrameworkCodes.QUERY_BUSY,
            FrameworkCodes.REQUEST_RATE_LIMITED,
        )

        // GET dataset descriptor documents dataset-level authorizer/policy 503/429/504 with narrow attribution.
        val describe503 = responseOf(doc, "get", datasetPath, "503")!!
        codes(describe503).assert().containsExactly(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )
        describe503["description"].toString().assert()
            .contains("describe this dataset")
            .doesNotContain("governed dataset source", "Only CoSec's refusals carry it")
        val describe429 = responseOf(doc, "get", datasetPath, "429")!!
        codes(describe429).assert().containsExactly(FrameworkCodes.QUERY_BUSY, FrameworkCodes.REQUEST_RATE_LIMITED)
        describe429["description"].toString().assert()
            .contains("dataset descriptor")
            .doesNotContain("governed source", "CoSec refused the request")
        val describe400 = responseOf(doc, "get", datasetPath, "400")!!
        codes(describe400).assert().contains(FrameworkCodes.QUERY_MALFORMED)
        describe400["description"].toString().assert().doesNotContain("query body")
        responseOf(doc, "get", datasetPath, "403")!!["description"].toString().assert()
            .contains("A read authorizer may refuse with another code instead")
        val describe504 = responseOf(doc, "get", datasetPath, "504")!!
        codes(describe504).assert().containsExactly(FrameworkCodes.QUERY_TIMEOUT)
        describe504["description"].toString().assert().doesNotContain("narrow it")
        describe504.containsKey("headers").assert().isFalse()

        assertCatalogResponses(doc)
    }

    @Suppress("UNCHECKED_CAST")
    private fun assertCatalogResponses(doc: Map<String, Any?>) {
        // GET /wow/dataset documents undecided 503/429/504 and unexpected 500 catalog failures (#11752), never
        // decided malformed-caller refusals (which omit datasets from the 200 list instead).
        codes(responseOf(doc, "get", "/wow/dataset", "400")!!).assert()
            .doesNotContain(FrameworkCodes.QUERY_MALFORMED)
        responseOf(doc, "get", "/wow/dataset", "403")!!["description"].toString().assert()
            .doesNotContain("A read authorizer may refuse with another code instead")
        val catalog503 = responseOf(doc, "get", "/wow/dataset", "503")!!
        codes(catalog503).assert().containsExactly(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )
        catalog503["description"].toString().assert().doesNotContain("Only CoSec's refusals carry it")
        (catalog503["headers"] as Map<String, Any?>).assert().containsKey(WowHttpContract.RETRY_AFTER_HEADER)
        val catalog429 = responseOf(doc, "get", "/wow/dataset", "429")!!
        codes(catalog429).assert().containsExactly(FrameworkCodes.QUERY_BUSY, FrameworkCodes.REQUEST_RATE_LIMITED)
        catalog429["description"].toString().assert().doesNotContain("CoSec refused the request")
        (catalog429["headers"] as Map<String, Any?>).assert().containsKey(WowHttpContract.RETRY_AFTER_HEADER)
        val catalog504 = responseOf(doc, "get", "/wow/dataset", "504")!!
        codes(catalog504).assert().containsExactly(FrameworkCodes.QUERY_TIMEOUT)
        catalog504["description"].toString().assert().doesNotContain("narrow it")
        catalog504.containsKey("headers").assert().isFalse()
        val catalog500 = responseOf(doc, "get", "/wow/dataset", "500")!!
        codes(catalog500).assert().containsExactly(FrameworkCodes.QUERY_FAILED)
        catalog500["description"].toString().assert().contains(ErrorResponses.UNEXPECTED.second)
    }

    @Test
    fun `dataset responses should deduplicate host filterCodes and keep narrow descriptor attribution`() {
        val datasetPath = "/wow/dataset/{context}/{dataset}/query"
        val doc = ManifestOpenApi.write(
            MANIFEST,
            OpenApiOptions.of(
                datasets = true,
                filterCodes = listOf(FrameworkCodes.REQUEST_RATE_LIMITED, FrameworkCodes.AUTH_UNAVAILABLE),
            ),
        )
        OpenApiChecks.check(doc)
        codes(responseOf(doc, "post", datasetPath, "503")!!).assert().containsExactly(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.NODE_CLOSING,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )
        codes(responseOf(doc, "post", datasetPath, "429")!!).assert().containsExactly(
            FrameworkCodes.QUERY_BUSY,
            FrameworkCodes.REQUEST_RATE_LIMITED,
        )
        codes(responseOf(doc, "get", datasetPath, "503")!!).assert().containsExactly(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )
        codes(responseOf(doc, "get", datasetPath, "429")!!).assert().containsExactly(
            FrameworkCodes.QUERY_BUSY,
            FrameworkCodes.REQUEST_RATE_LIMITED,
        )
        codes(responseOf(doc, "get", "/wow/dataset", "503")!!).assert().containsExactly(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            FrameworkCodes.AUTH_UNAVAILABLE,
            FrameworkCodes.PEER_UNAVAILABLE,
        )
        codes(responseOf(doc, "get", "/wow/dataset", "429")!!).assert().containsExactly(
            FrameworkCodes.QUERY_BUSY,
            FrameworkCodes.REQUEST_RATE_LIMITED,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun responseOf(doc: Map<String, Any?>, method: String, path: String, status: String): Map<String, Any?>? {
        val paths = doc["paths"] as Map<String, Map<String, Any?>>
        val op = paths.getValue(path).getValue(method) as Map<String, Any?>
        val ref = (responses(op)[status] as? Map<String, Any?>)?.get("\$ref") as? String ?: return null
        return doc.components("responses").getValue(ref.substringAfterLast('/')) as Map<String, Any?>
    }

    @Test
    fun `a response registered twice with another content should fail`() {
        val responses = ErrorResponses(MANIFEST, emptyMap())
        responses.register("x", mapOf("description" to "one"))
        responses.register("x", mapOf("description" to "one")).assert().isEqualTo(ref("responses", "x"))
        assertThrows<IllegalStateException> { responses.register("x", mapOf("description" to "two")) }
        assertThrows<IllegalStateException> { responses.of("command", emptyList(), domain = true) }
    }
}

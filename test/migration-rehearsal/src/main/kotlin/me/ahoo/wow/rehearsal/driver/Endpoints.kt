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

package me.ahoo.wow.rehearsal.driver

import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

/**
 * The answer of a command: whether it was applied, the aggregate's version after it, why not, and the aggregate's id
 * when the version chose it (a 9.x view's create).
 */
data class Outcome(val ok: Boolean, val version: Int?, val error: String?, val id: String? = null)

/**
 * One version's routes for the example's order and cart: the 9.x example-server's (wow-webflux, the paths its OpenAPI
 * lists) or the rehearsal host's (wow-http). Both answer a command once its events are stored.
 */
sealed class Endpoints(val base: URI) {
    protected val client: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    abstract fun createOrder(order: OrderRef, body: String): Outcome

    abstract fun changeAddress(order: OrderRef, body: String): Outcome

    abstract fun payOrder(order: OrderRef, body: String): Outcome

    abstract fun shipOrder(order: OrderRef): Outcome

    abstract fun receiptOrder(order: OrderRef): Outcome

    abstract fun addCartItem(customer: String, body: String): Outcome

    /** Tags the order with [region] (none when null) and [teams], replacing its tags, as 9.x's tags command does. */
    abstract fun tagOrder(order: OrderRef, region: String?, teams: List<String>): Outcome

    /** The order's state and version; null when it does not exist. */
    abstract fun orderState(order: OrderRef): Pair<Int, JsonNode>?

    protected fun send(request: HttpRequest.Builder, body: String?, method: String): HttpResponse<String> = client.send(
        request.timeout(REQUEST_TIMEOUT)
            .header("Content-Type", JSON)
            .header("Accept", JSON)
            .method(
                method,
                body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
            )
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    /** The 9.x example-server: `/tenant/{tenant}/owner/{owner}/sales-order…`, `CommandResult` answers. */
    class NineX(base: URI) : Endpoints(base) {
        override fun createOrder(order: OrderRef, body: String): Outcome =
            command("/tenant/${order.tenant}/owner/${order.owner}/sales-order", body, "POST", order.id)

        override fun changeAddress(order: OrderRef, body: String): Outcome =
            command("/tenant/${order.tenant}/owner/${order.owner}/sales-order/${order.id}/address", body, "PUT")

        override fun payOrder(order: OrderRef, body: String): Outcome =
            command("/tenant/${order.tenant}/sales-order/${order.id}/pay", body, "POST")

        override fun shipOrder(order: OrderRef): Outcome =
            command("/tenant/${order.tenant}/sales-order/${order.id}/package", "{}", "POST")

        override fun receiptOrder(order: OrderRef): Outcome =
            command("/tenant/${order.tenant}/owner/${order.owner}/sales-order/${order.id}/package", "{}", "PATCH")

        override fun addCartItem(customer: String, body: String): Outcome =
            command("/owner/$customer/cart/add_cart_item", body, "POST")

        /** 9.x's `DefaultApplyResourceTags`, `PUT …/{id}/tags`: its tags, a key without values left out. */
        override fun tagOrder(order: OrderRef, region: String?, teams: List<String>): Outcome {
            val tags = MAPPER.createObjectNode()
            region?.let { tags.putArray(REGION_TAG).add(it) }
            if (teams.isNotEmpty()) tags.putArray(TEAM_TAG).apply { teams.forEach(::add) }
            val body = MAPPER.createObjectNode().set("tags", tags)
            return command(
                "/tenant/${order.tenant}/owner/${order.owner}/sales-order/${order.id}/tags",
                MAPPER.writeValueAsString(body),
                "PUT",
            )
        }

        override fun orderState(order: OrderRef): Pair<Int, JsonNode>? {
            val response = send(
                HttpRequest.newBuilder(
                    base.resolve("/tenant/${order.tenant}/owner/${order.owner}/sales-order/${order.id}/state")
                ),
                null,
                "GET",
            )
            if (response.statusCode() != OK) {
                return null
            }
            val state = MAPPER.readTree(response.body())
            // 9.x's state read answers the state alone; its version is its last stream's, which the driver tracks.
            return -1 to state
        }

        private fun command(path: String, body: String, method: String, aggregateId: String? = null): Outcome {
            val request = HttpRequest.newBuilder(base.resolve(path))
                .header("Command-Wait-Stage", "PROCESSED")
                .header("Command-Wait-Timeout", WAIT_MILLIS.toString())
            aggregateId?.let { request.header("Command-Aggregate-Id", it) }
            val response = send(request, body, method)
            val node = runCatching { MAPPER.readTree(response.body()) }.getOrNull()
            val code = node?.get("errorCode")?.asString()
            return if (response.statusCode() == OK && code == "Ok") {
                Outcome(true, node.get("aggregateVersion")?.asInt(), null)
            } else {
                Outcome(
                    false,
                    null,
                    "http-${response.statusCode()} ${code ?: ""} ${node?.get("errorMsg")?.asString() ?: ""}"
                )
            }
        }
    }

    /** The rehearsal host: `/example/order/{id}/<command>`, the driver's tenant and owner in its headers. */
    class V10(base: URI) : Endpoints(base) {
        override fun createOrder(order: OrderRef, body: String): Outcome = command(
            order,
            "create-order",
            body,
            owner = order.owner
        )

        override fun changeAddress(order: OrderRef, body: String): Outcome = command(order, "change-address", body)

        override fun payOrder(order: OrderRef, body: String): Outcome = command(order, "pay-order", body)

        override fun shipOrder(order: OrderRef): Outcome = command(order, "ship-order", "{}")

        override fun receiptOrder(order: OrderRef): Outcome = command(order, "receipt-order", "{}")

        override fun addCartItem(customer: String, body: String): Outcome {
            val request = HttpRequest.newBuilder(base.resolve("/example/cart/$customer/add-cart-item"))
                .header("Wow-Wait", "committed")
                .header(OWNER, customer)
            return outcome(send(request, body, "POST"))
        }

        override fun tagOrder(order: OrderRef, region: String?, teams: List<String>): Outcome {
            val body = MAPPER.createObjectNode().put("region", region)
            body.putArray("teams").apply { teams.forEach(::add) }
            return command(order, "tag-order", MAPPER.writeValueAsString(body))
        }

        /**
         * The order's state and version, without its access attributes ([ACCESS_FIELDS]): the 9.x state holds none,
         * migrate-data compare checks them against 9.x's tags, and `driver access` reads them ([accessState]).
         */
        override fun orderState(order: OrderRef): Pair<Int, JsonNode>? = accessState(order)?.let { (version, state) ->
            version to (state.deepCopy() as ObjectNode).apply { ACCESS_FIELDS.forEach(::remove) }
        }

        /** The order's version and state, its access attributes included, read by a caller of the tenant. */
        fun accessState(order: OrderRef): Pair<Int, JsonNode>? {
            val response = read(null, "GET") { stateRequest(order, null) }
            if (response.statusCode() != OK) {
                return null
            }
            val node = MAPPER.readTree(response.body())
            return node.get("version").asInt() to node.get("state")
        }

        /** The status of a state read of [order] by a caller of [region]: 200 when the policy lets it read it, else 404. */
        fun stateStatus(order: OrderRef, region: String): Int =
            read(null, "GET") { stateRequest(order, region) }.statusCode()

        /** How many of [order]'s streams an events query by a caller of [region] finds. */
        fun streams(order: OrderRef, region: String): Long {
            val filter = MAPPER.createObjectNode().put("op", "eq").put("field", "aggregateId").put("value", order.id)
            val body = MAPPER.createObjectNode().put("kind", "count").set("filter", filter)
            val response = read(MAPPER.writeValueAsString(body), "POST") { eventsRequest(order.tenant, region) }
            check(response.statusCode() == OK) {
                "The events count of ${order.id}: http-${response.statusCode()} ${response.body()}"
            }
            return MAPPER.readTree(response.body()).get("count").asLong()
        }

        /** The aggregate ids of the first [limit] streams of [tenant] an events query by a caller of [region] finds. */
        fun streamOrders(tenant: String, region: String, limit: Int): List<String> {
            val body = MAPPER.createObjectNode().put("kind", "list").put("limit", limit)
            body.putObject("filter").put("op", "match-all")
            body.putObject("projection").putArray("include").add("aggregateId")
            val response = read(MAPPER.writeValueAsString(body), "POST") { eventsRequest(tenant, region) }
            check(response.statusCode() == OK) {
                "The events list of $tenant: http-${response.statusCode()} ${response.body()}"
            }
            val list = MAPPER.readTree(response.body()).get("list")
            return buildList { list.forEach { add(it.get("aggregateId").asString()) } }
        }

        /**
         * Sends a read, and again after the answer's `Retry-After` while it is a 429: the host's store already runs as
         * many queries as it allows, and the driver asks more at once than a host's callers do. Each waits up to
         * [RETRY_JITTER_MILLIS] longer, so the reads refused together do not come back together; a `Retry-After` of 0
         * is not waited for.
         */
        private fun read(body: String?, method: String, request: () -> HttpRequest.Builder): HttpResponse<String> {
            var response = send(request(), body, method)
            repeat(BUSY_RETRIES) {
                if (response.statusCode() != BUSY) return response
                val retryAfterSeconds = response.headers().firstValueAsLong("Retry-After").orElse(1)
                if (retryAfterSeconds > 0) {
                    val jitter = ThreadLocalRandom.current().nextLong(RETRY_JITTER_MILLIS)
                    val wait = Duration.ofSeconds(retryAfterSeconds.coerceAtMost(MAX_RETRY_AFTER_SECONDS))
                        .plusMillis(jitter)
                    Thread.sleep(wait)
                }
                response = send(request(), body, method)
            }
            return response
        }

        private fun stateRequest(order: OrderRef, region: String?): HttpRequest.Builder =
            HttpRequest.newBuilder(base.resolve("/example/order/${order.id}/state")).header(TENANT, order.tenant)
                .also { request -> region?.let { request.header(REGION, it) } }

        private fun eventsRequest(tenant: String, region: String): HttpRequest.Builder =
            HttpRequest.newBuilder(base.resolve("/example/order/events/query")).header(TENANT, tenant)
                .header(REGION, region)

        private fun command(order: OrderRef, name: String, body: String, owner: String? = null): Outcome {
            val request = HttpRequest.newBuilder(base.resolve("/example/order/${order.id}/$name"))
                .header("Wow-Wait", "committed")
                .header(TENANT, order.tenant)
            owner?.let { request.header(OWNER, it) }
            return outcome(send(request, body, "POST"))
        }

        private fun outcome(response: HttpResponse<String>): Outcome {
            val node = runCatching { MAPPER.readTree(response.body()) }.getOrNull()
            val result = node?.get("result") ?: node
            return if (response.statusCode() == OK && result?.get("status")?.asString() == "succeeded") {
                Outcome(true, result.get("version")?.asInt(), null)
            } else {
                Outcome(false, null, "http-${response.statusCode()} ${node?.get("code")?.asString() ?: ""}")
            }
        }

        private companion object {
            const val TENANT = "X-Rehearsal-Tenant"
            const val OWNER = "X-Rehearsal-Owner"
            const val REGION = "X-Rehearsal-Region"
            const val BUSY = 429
            const val BUSY_RETRIES = 60
            const val RETRY_JITTER_MILLIS = 250L
            const val MAX_RETRY_AFTER_SECONDS = 60L

            /** The order's access attributes: fields of the V10 state, which 9.x kept as tags. */
            val ACCESS_FIELDS = listOf("region", "teams", "country", "province")
        }
    }

    companion object {
        const val OK = 200
        const val NOT_FOUND = 404

        /** The 9.x tag keys the driver applies: a single one, and one of several values. */
        const val REGION_TAG = "region"
        const val TEAM_TAG = "team"
        const val WAIT_MILLIS = 10_000
        private const val JSON = "application/json"
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)

        /** It reads a decimal with every digit and its scale, so a comparison sees what each version answered. */
        val MAPPER: JsonMapper = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build()

        /** The instances a states file leaves out, 9.x's snapshot of each behind its booked version (ViewsDriver). */
        const val STALE = "\$stale"

        fun of(version: String, base: String): Endpoints = when (version) {
            "9x" -> NineX(URI.create(base))
            "v10" -> V10(URI.create(base))
            else -> throw IllegalArgumentException("Unknown version '$version': 9x or v10.")
        }
    }
}

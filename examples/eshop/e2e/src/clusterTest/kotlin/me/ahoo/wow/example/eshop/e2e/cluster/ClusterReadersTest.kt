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

package me.ahoo.wow.example.eshop.e2e.cluster

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.example.eshop.basket.api.basket.EshopBasketContract
import me.ahoo.wow.example.eshop.catalog.api.product.ProductStatus
import me.ahoo.wow.example.eshop.e2e.Answer
import me.ahoo.wow.example.eshop.ordering.api.order.EshopOrderingContract
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStatus
import me.ahoo.wow.example.eshop.payment.api.payment.EshopPaymentContract
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentStatus
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies the cluster suite's typed HTTP readers ([SearchStore], [OpsDesk], [ShopFlows], [ClusterResponses]) against
 * Wow's wire response shapes over a local loopback HTTP server, with no cluster or containers (#8655).
 */
@Suppress("FunctionNaming") // detekt names test functions so only under src/test; this is src/clusterTest.
class ClusterReadersTest {
    private val secret = "cluster-readers-test-secret-0123456789"

    private fun withServer(
        handler: (String, String, String, Map<String, List<String>>) -> Pair<Int, String>,
        block: (Shop) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            val path = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" }.orEmpty())
            val body = exchange.requestBody.readAllBytes().decodeToString()
            val (status, response) = handler(exchange.requestMethod, path, body, exchange.requestHeaders)
            val bytes = response.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val gateway = "http://127.0.0.1:${server.address.port}"
            block(Shop(gateway, Tokens(secret)))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `SearchStore reads typed ProductStateView snapshots and EventStreams and rejects bare arrays`() {
        var bareArray = false
        var down = false
        withServer({ _, path, _, headers ->
            headers["Authorization"]?.firstOrNull().assert().startsWith("Bearer ")
            if (down) {
                return@withServer 503 to
                    """{"type":"urn:wow:error:wow.storage.unavailable","status":503,"code":"wow.storage.unavailable","detail":"ES down"}"""
            }
            when (path) {
                "/eshop-catalog/product/snapshot/query" -> {
                    val record = productSnapshot("mug", "8.50", "PUBLISHED")
                    200 to if (bareArray) "[$record]" else """{"list":[$record],"limited":false}"""
                }
                "/eshop-catalog/product/events/query" -> 200 to """{"list":[${productEventStream("mug")}],"limited":false}"""
                else -> 404 to NOT_FOUND_JSON
            }
        }) { shop ->
            val flows = ShopFlows(shop)
            val kube = Kube {}
            val report = ClusterReport(File("build/tmp/cluster-readers-test"), "mongo")
            val search = SearchStore(kube, PodNetwork(kube, report), flows, report)

            val snapshots = search.snapshots(listQuery { limit(100) })
            snapshots.single().ref.id.assert().isEqualTo("mug")
            snapshots.single().state.status.assert().isEqualTo(ProductStatus.PUBLISHED)
            snapshots.single().state.price.assert().isEqualByComparingTo("8.50")

            val events = search.events("mug")
            events.single().ref.id.assert().isEqualTo("mug")
            events.single().events.single().name.assert().isEqualTo("eshop-catalog.product.ProductCreated")

            search.found("mug").assert().isTrue()

            // #8655 regression guard: a bare array instead of {"list": [...]} is rejected by HttpQueryApi.
            bareArray = true
            assertThrownBy<IllegalStateException> { search.snapshots(listQuery { limit(100) }) }
                .hasMessageContaining("list")
            bareArray = false

            // Outage answers non-200 problem: found() returns false instead of throwing.
            down = true
            search.found("mug").assert().isFalse()
        }
    }

    @Test
    fun `OpsDesk reads typed ParkedStateView queries and single-entry states`() {
        val seenBodies = CopyOnWriteArrayList<String>()
        withServer({ method, path, body, _ ->
            if (method == "POST") seenBodies += body
            when (path) {
                "/ops/parked/snapshot/query" -> {
                    val parked = parkedSnapshot("parked-1", "exhausted", 1_700_000_000L)
                    200 to """{"list":[$parked],"limited":false}"""
                }
                "/ops/parked/parked-1/state" -> 200 to parkedSnapshot("parked-1", "resolved", 1_700_000_000L)
                "/ops/parked/missing/state" -> 404 to NOT_FOUND_JSON
                else -> 404 to NOT_FOUND_JSON
            }
        }) { shop ->
            val kube = Kube {}
            val report = ClusterReport(File("build/tmp/cluster-readers-test"), "postgres")
            val ops = OpsDesk(kube, report, shop)

            ops.exhausted(1_699_999_000L).assert().containsExactly("parked-1")
            seenBodies.single().assert()
                .contains("\"state.context\"")
                .contains("\"eshop-payment\"")
                .contains("\"state.status\"")
                .contains("\"exhausted\"")
                .contains("\"state.failedAt\"")

            val entry = checkNotNull(ops.entry("parked-1"))
            entry.status.assert().isEqualTo("resolved")
            entry.failedAt.assert().isEqualTo(1_700_000_000L)
            entry.parkingId.assert().isEqualTo("park-parked-1")
            ops.entry("missing").assert().isNull()
        }
    }

    @Test
    fun `ShopFlows reads typed aggregate states, cursor-paged orders and paginated state traces`() {
        withServer({ _, path, body, _ ->
            when {
                path == "/eshop-catalog/product/mug/state" -> 200 to productSnapshot("mug", "8.50", "PUBLISHED")
                path == "/eshop-ordering/order/SO-261215-1/state" -> 200 to orderSnapshot("SO-261215-1", "PAID")
                path == "/eshop-payment/payment/SO-261215-1/state" -> 200 to paymentSnapshot("SO-261215-1", "SUCCEEDED", "17.00")
                path == "/eshop-inventory/stock/mug/state" -> 200 to stockSnapshot("mug", onHand = 10, available = 8, reserved = 2)
                path == "/eshop-ordering/order/snapshot/query" -> {
                    if ("\"cursor\":\"c-1\"" in body) {
                        200 to """{"list":[${orderSnapshot("SO-261215-2", "SHIPPED")}],"nextCursor":null}"""
                    } else {
                        200 to """{"list":[${orderSnapshot("SO-261215-1", "PAID")}],"nextCursor":"c-1"}"""
                    }
                }
                path.startsWith("/eshop-ordering/order/SO-261215-1/state/trace?from=1") ->
                    200 to tracePageJson("SO-261215-1", version = 1, requestId = "req-1", event = "eshop-ordering.order.OrderSubmitted", next = 2)
                path.startsWith("/eshop-ordering/order/SO-261215-1/state/trace?from=2") ->
                    200 to tracePageJson("SO-261215-1", version = 2, requestId = "req-2", event = "eshop-ordering.order.OrderPaid", next = null)
                path.startsWith("/eshop-ordering/order/missing/state/trace") -> 404 to NOT_FOUND_JSON
                else -> 404 to NOT_FOUND_JSON
            }
        }) { shop ->
            val flows = ShopFlows(shop)

            flows.price("mug").assert().isEqualTo("8.50")

            val order = checkNotNull(flows.order("SO-261215-1"))
            flows.orderStatus("SO-261215-1").assert().isEqualTo(OrderStatus.PAID)
            ShopFlows.total(order).assert().isEqualByComparingTo("17.00")

            val payment = checkNotNull(flows.payment("SO-261215-1"))
            payment.status.assert().isEqualTo(PaymentStatus.SUCCEEDED)
            payment.amount.assert().isEqualByComparingTo("17.00")

            val stock = flows.stock("mug")
            stock.onHand.assert().isEqualTo(10)
            stock.available.assert().isEqualTo(8)
            stock.reservations.assert().isEqualTo(mapOf("SO-261215-1" to 2))

            flows.orders().assert().containsExactly("SO-261215-1", "SO-261215-2")

            val commits = flows.trace("/eshop-ordering/order/SO-261215-1")
            commits.assert().containsExactly(
                ShopFlows.TracedCommit(1, "req-1", listOf("OrderSubmitted")),
                ShopFlows.TracedCommit(2, "req-2", listOf("OrderPaid")),
            )
            flows.trace("/eshop-ordering/order/missing").assert().isEmpty()
        }
    }

    @Test
    fun `ClusterResponses and ShopFlows decode typed CommandResults and ignore non-result bodies`() {
        val orderRef = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "SO-261215-42")
        val orderResult = CommandResult.succeeded(
            commandId = "cmd-1",
            requestId = "req-1",
            correlationId = "corr-1",
            ref = orderRef,
            hop = Hop.committed("eshop-ordering"),
            function = FunctionInfo.of(FunctionKind.COMMAND, "eshop-ordering", "order", "PayOrder"),
            version = 4,
            signalTime = 1_700_000_000L,
        )
        val orderJson = WowJson.mapper.writeValueAsString(orderResult)
        val decoded = ClusterResponses.commandResult(orderJson)
        decoded.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        decoded.hop.stage.assert().isEqualTo(Stage.COMMITTED)
        decoded.hop.context.assert().isEqualTo("eshop-ordering")
        decoded.function.name.assert().isEqualTo("PayOrder")
        decoded.requestId.assert().isEqualTo("req-1")
        decoded.commandId.assert().isEqualTo("cmd-1")

        val paymentRef = EshopPaymentContract.Payment.ref(Caller.DEFAULT_TENANT, "SO-261215-43")
        val paymentResult = CommandResult.succeeded(
            commandId = "cmd-2",
            requestId = "req-2",
            correlationId = "corr-2",
            ref = paymentRef,
            hop = Hop.handled("OrderPaymentSaga.onPaymentSucceeded", "eshop-payment"),
            function = FunctionInfo.of(FunctionKind.SAGA, "eshop-payment", "OrderPaymentSaga", "onPaymentSucceeded"),
            version = 2,
            signalTime = 1_700_000_001L,
        )
        val paymentJson = WowJson.mapper.writeValueAsString(paymentResult)

        val basketRef = EshopBasketContract.Basket.ref(Caller.DEFAULT_TENANT, "alice")
        val basketResult = CommandResult.succeeded(
            commandId = "cmd-3",
            requestId = "req-3",
            correlationId = "corr-3",
            ref = basketRef,
            hop = Hop.committed("eshop-basket"),
            function = FunctionInfo.of(FunctionKind.COMMAND, "eshop-basket", "basket", "CheckoutBasket"),
            version = 1,
            signalTime = 1_700_000_002L,
        )
        val basketJson = WowJson.mapper.writeValueAsString(basketResult)

        val flows = ShopFlows(Shop("http://127.0.0.1:1", Tokens(secret)))
        flows.numberOf(decoded).assert().isEqualTo("SO-261215-42")
        flows.numberOf(Answer(200, orderJson)).assert().isEqualTo("SO-261215-42")
        flows.numberOf(Answer(200, paymentJson)).assert().isEqualTo("SO-261215-43")
        flows.numberOf(Answer(200, basketJson)).assert().isNull()
        flows.numberOf(Answer(502, "<html>bad gateway</html>")).assert().isNull()

        ClusterResponses.commandResultOrNull("<html>bad gateway</html>").assert().isNull()
        val wrongFormat = orderJson.replace("\"format\":1", "\"format\":99")
        ClusterResponses.commandResultOrNull(wrongFormat).assert().isNull()
        assertThrownBy<IllegalArgumentException> { ClusterResponses.commandResult(wrongFormat) }
            .hasMessageContaining("format 99")
    }

    private fun productSnapshot(id: String, price: String, status: String): String = """
        {
          "aggregateId": "$id",
          "tenantId": "(0)",
          "version": 2,
          "deleted": false,
          "firstEventTime": 1700000000000,
          "lastEventTime": 1700000001000,
          "state": {
            "brandId": "wow",
            "categoryId": "goods",
            "description": "Mug",
            "name": "Wow $id",
            "price": $price,
            "status": "$status"
          }
        }
    """.trimIndent()

    private fun productEventStream(id: String): String = """
        {
          "aggregateId": "$id",
          "tenantId": "(0)",
          "version": 1,
          "commitTime": 1700000000000,
          "commandId": "cmd-1",
          "requestId": "req-1",
          "commandType": "eshop-catalog.product.CreateProduct",
          "events": [
            {
              "name": "eshop-catalog.product.ProductCreated",
              "revision": 1,
              "body": {"name":"Wow $id","description":"Mug","price":8.50,"brandId":"wow","categoryId":"goods"}
            }
          ]
        }
    """.trimIndent()

    private fun orderSnapshot(id: String, status: String): String = """
        {
          "aggregateId": "$id",
          "tenantId": "(0)",
          "version": 3,
          "deleted": false,
          "firstEventTime": 1700000000000,
          "lastEventTime": 1700000002000,
          "state": {
            "items": [{"productId": "mug", "unitPrice": 8.50, "quantity": 2}],
            "status": "$status",
            "totalAmount": 17.00
          }
        }
    """.trimIndent()

    private fun paymentSnapshot(id: String, status: String, amount: String): String = """
        {
          "aggregateId": "$id",
          "tenantId": "(0)",
          "version": 2,
          "deleted": false,
          "firstEventTime": 1700000000000,
          "lastEventTime": 1700000002000,
          "state": {
            "amount": $amount,
            "orderId": "$id",
            "status": "$status"
          }
        }
    """.trimIndent()

    private fun stockSnapshot(id: String, onHand: Int, available: Int, reserved: Int): String = """
        {
          "aggregateId": "$id",
          "tenantId": "(0)",
          "version": 2,
          "deleted": false,
          "firstEventTime": 1700000000000,
          "lastEventTime": 1700000002000,
          "state": {
            "available": $available,
            "onHand": $onHand,
            "reservations": {"SO-261215-1": $reserved}
          }
        }
    """.trimIndent()

    private fun parkedSnapshot(id: String, status: String, failedAt: Long): String = """
        {
          "aggregateId": "$id",
          "tenantId": "(platform)",
          "version": 1,
          "deleted": false,
          "firstEventTime": 1700000000000,
          "lastEventTime": 1700000001000,
          "state": {
            "aggregate": {"context": "eshop-payment", "name": "payment", "tenantId": "(0)", "id": "SO-261215-1"},
            "context": "eshop-payment",
            "errorType": "IllegalStateException",
            "failedAt": $failedAt,
            "fromVersion": 1,
            "parkingId": "park-$id",
            "reason": "gateway down",
            "recordedAt": $failedAt,
            "recoverable": "recoverable",
            "resolved": ${status == "resolved"},
            "resolvedParkingIds": [],
            "retries": 3,
            "retrySpec": {"claimTtl": "PT1M", "initialBackoff": "PT5S", "maxRetries": 5},
            "revision": 1,
            "service": "eshop-payment-service",
            "skipOnly": false,
            "status": "$status",
            "subscription": "PaymentGatewaySaga.onPaymentRequested"
          }
        }
    """.trimIndent()

    private fun tracePageJson(
        id: String,
        version: Int,
        requestId: String,
        event: String,
        next: Int?,
    ): String = """
        {
          "ref": {"type": {"context": "eshop-ordering", "name": "order"}, "tenantId": "(0)", "id": "$id"},
          "commits": [
            {
              "aggregateId": "$id",
              "tenantId": "(0)",
              "version": $version,
              "requestId": "$requestId",
              "events": [{"name": "$event", "revision": 1, "body": {}}],
              "deleted": false,
              "state": {}
            }
          ],
          "next": $next
        }
    """.trimIndent()

    private companion object {
        const val NOT_FOUND_JSON =
            """{"type":"urn:wow:error:wow.aggregate.not-found","status":404,"code":"wow.aggregate.not-found","detail":"missing"}"""
    }
}

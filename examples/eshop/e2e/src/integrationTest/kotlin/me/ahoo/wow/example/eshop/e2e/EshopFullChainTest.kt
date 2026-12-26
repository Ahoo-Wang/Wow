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

package me.ahoo.wow.example.eshop.e2e

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * The whole eShop end to end (work package E.6): [EshopStack]'s five services on PostgreSQL, Kafka and ClickHouse,
 * the ordering on two nodes sharing its database, so a saga's commands are routed to their partitions' owners (#4390).
 *
 * - **Full chain.** Products created and published in the catalog, stock received, a basket checked out with one
 *   `Wow-Wait` chain that follows the order through the ordering, the inventory and the payment until the order's
 *   `PayOrder` is committed, then shipped, and its reservations committed.
 * - **Declined payment** (decision D212, #4487). The gateway declines a payment over its limit, so the payment saga's
 *   `onPaymentSucceeded` sends nothing: the wait ends at that hop, marked as the chain's end, naming the order's
 *   commit as the hop that will not come, answered at once and as server-sent events alike.
 * - **Rejection.** A stock too short cancels the order (the receipt's `@OnRejected`), and no payment is requested.
 * - **Sales.** The sales dataset over the ClickHouse view of the order stream: the revenue by status and by day.
 * - **Node killed.** The ordering node owning the order's partition is killed (`SIGKILL`) as soon as the checkout
 *   answers the order's number, mid-way through the order process, and a node of another id started in its place;
 *   the order completes with every effect once. The test logs how long the order's partition took no command, the
 *   lease's TTL included.
 * - **Numbers.** Orders submitted without an id through both ordering nodes at once, which reserve ranges of the
 *   numbers' one sequence from the database they share, never share a number.
 *
 * The orders are read back from the ordering's state routes, which serve the snapshots: they trail the commits, so
 * every read of a state the flow is still changing is awaited.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class EshopFullChainTest {
    private val stack = EshopStack(orderingNodes = 2)

    /** The number of each buyer's order, as its checkout answered it: the ordering numbers the orders. */
    private val numbers = mutableMapOf<String, String>()

    @AfterAll
    fun close() {
        stack.close()
    }

    @Test
    @Order(1)
    fun `a checkout should go from the catalog to a shipped order, its payment and its stock committed`() {
        product("mug", "Wow mug", "8.50")
        product("cap", "Wow cap", "12.00")
        receive("mug", 10)
        receive("cap", 5)
        // The storefront reads the prices from the catalog's published products.
        addItem("alice", "mug", price("mug"), 2)
        addItem("alice", "cap", price("cap"), 1)

        val checkedOut = checkout("alice", mapOf(WAIT to FULL_CHAIN, WAIT_TIMEOUT to "30s"))
        // The wait ends where the payment saga's PayOrder is committed in the ordering context.
        checkedOut["status"].asString().assert().describedAs(checkedOut.toString()).isEqualTo("succeeded")
        checkedOut["hop"]["stage"].asString().assert().isEqualTo("committed")
        checkedOut["hop"]["context"].asString().assert().isEqualTo("eshop-ordering")
        checkedOut["function"]["name"].asString().assert().isEqualTo("PayOrder")
        // The ordering numbered the order: the number is the order's id.
        val number = checkedOut["ref"]["id"].asString()
        number.assert().matches(ORDER_NUMBER.toPattern())
        numbers["alice"] = number
        basketItems("alice").assert().isEmpty()

        stack.eventually("$number paid") { stack.orderStatus(number) == "PAID" }
        // The order and its payment belong to the buyer (decision D189): each saga's command carried the scope on.
        stack.ownerOf(stack.anyOrdering, "/eshop-ordering/order/$number/state").assert().isEqualTo("alice")
        stack.ownerOf(stack.payment, "/eshop-payment/payment/$number/state").assert().isEqualTo("alice")
        // The stock belongs to the tenant: the reservations made for alice took no owner.
        stack.ownerOf(stack.inventory, "/eshop-inventory/stock/mug/state").assert().isNull()
        val paid = checkNotNull(stack.payment(number))
        paid["status"].asString().assert().isEqualTo("SUCCEEDED")
        paid["amount"].decimalValue().assert().isEqualByComparingTo("29.00")
        ship(number)
        stack.eventually("the reservations of $number committed") {
            stack.stock("mug")["reservations"][number] == null && stack.stock("cap")["reservations"][number] == null
        }
        stack.stock("mug")["onHand"].asInt().assert().isEqualTo(8)
        stack.stock("cap")["onHand"].asInt().assert().isEqualTo(4)
        orderEvents(number).assert().containsExactly(
            "OrderSubmitted",
            "OrderAwaitingValidation",
            "OrderStockItemConfirmed",
            "OrderStockItemConfirmed",
            "OrderStockConfirmed",
            "ScheduleSet",
            "OrderPaid",
            "ScheduleCancelled",
            "OrderShipped",
        )
    }

    @Test
    @Order(2)
    fun `a declined payment should end the wait early, saying which hops will not come (D212)`() {
        product("tv", "Wow TV", "1500.00")
        receive("tv", 2)
        addItem("erin", "tv", price("tv"), 1)
        addItem("frank", "tv", price("tv"), 1)

        // Over the gateway's limit: the payment fails, onPaymentSucceeded sends nothing, onPaymentFailed cancels.
        val ended = checkout("erin", mapOf(WAIT to FULL_CHAIN, WAIT_TIMEOUT to "30s"))
        ended.assertEndedAtThePaymentSaga()
        // The payment saga's hop names the payment, whose id is its order's number.
        val number = ended["ref"]["id"].asString()
        number.assert().matches(ORDER_NUMBER.toPattern())
        stack.eventually("$number cancelled") { stack.orderStatus(number) == "CANCELLED" }
        checkNotNull(stack.payment(number))["status"].asString().assert().isEqualTo("FAILED")

        // As server-sent events: one per hop reached, the last of them the chain's end, then `end`, which says the
        // stream is whole (#6808), and the stream closes.
        val streamed = stack.basket.post(
            "/eshop-basket/basket/checkout-basket",
            "{}",
            mapOf(WAIT to FULL_CHAIN, WAIT_TIMEOUT to "30s", "Accept" to "text/event-stream") +
                EshopStack.buyer("frank"),
        )
        streamed.status.assert().describedAs(streamed.body).isEqualTo(OK)
        val data = streamed.body.lineSequence().filter { it.startsWith("data:") }
            .map { json.readTree(it.removePrefix("data:")) }.toList()
        streamed.body.trimEnd().lineSequence().filter { it.startsWith("event:") }.last()
            .assert().describedAs(streamed.body).isEqualTo("event:end")
        data.last()["reason"].asString().assert().isEqualTo("complete")
        val events = data.dropLast(1)
        events.assert().describedAs(streamed.body).hasSize(FULL_CHAIN_HOPS - 1)
        events.dropLast(1).map { it["chainEnded"].asBoolean() }.assert().doesNotContain(true)
        events.last().assertEndedAtThePaymentSaga()
        // The order's commit in the ordering context names it by its number.
        val submitted = events.single {
            it["hop"]["context"].asString() == "eshop-ordering" && it["function"]["name"].asString() == "SubmitOrder"
        }
        val frank = submitted["ref"]["id"].asString()
        frank.assert().matches(ORDER_NUMBER.toPattern()).isNotEqualTo(number)
        stack.eventually("$frank cancelled") { stack.orderStatus(frank) == "CANCELLED" }
    }

    @Test
    @Order(7)
    fun `the same owner id in two tenants should have two baskets, each reading its own`() {
        val home = EshopStack.buyer("grace")
        val globex = home + (TENANT to "globex")
        addItem(home, "mug", "8.50", 1)
        addItem(globex, "cap", "12.00", 3)
        // A basket's id is its owner's; the tenant is part of its identity, so each tenant has a basket of grace's.
        for ((headers, product, quantity) in listOf(Triple(home, "mug", 1), Triple(globex, "cap", 3))) {
            val own = checkNotNull(stack.state(stack.basket, "/eshop-basket/basket/state", headers))
            val named = checkNotNull(stack.state(stack.basket, "/eshop-basket/basket/grace/state", headers))
            for (basket in listOf(own, named)) {
                val items = basket["items"].values().toList()
                items.map { it["productId"].asString() }.assert().describedAs(basket.toString())
                    .containsExactly(product)
                items.single()["quantity"].asInt().assert().isEqualTo(quantity)
            }
        }
    }

    /**
     * This final result is the payment saga's hop that sent nothing for a declined payment (decision D212): reached,
     * as it was, and marked as the chain's end, with the order's `PayOrder` commit as the hop that will not come.
     */
    private fun JsonNode.assertEndedAtThePaymentSaga() {
        this["status"].asString().assert().describedAs(toString()).isEqualTo("succeeded")
        this["hop"]["stage"].asString().assert().isEqualTo("handled")
        this["hop"]["context"].asString().assert().isEqualTo("eshop-payment")
        this["hop"]["subscription"].asString().assert().isEqualTo("OrderPaymentSaga.onPaymentSucceeded")
        this["derived"].values().toList().assert().isEmpty()
        this["chainEnded"].asBoolean().assert().isTrue()
        val pending = this["pending"].values().toList()
        pending.map { it["stage"].asString() to it["context"].asString() }
            .assert().containsExactly("committed" to "eshop-ordering")
    }

    @Test
    @Order(3)
    fun `a stock too short should cancel the order and request no payment`() {
        product("pen", "Wow pen", "2.00")
        receive("pen", 1)
        addItem("bob", "pen", price("pen"), 3)
        val number = checkout("bob", mapOf(WAIT to TO_ORDERING, WAIT_TIMEOUT to "30s"))["ref"]["id"].asString()
        numbers["bob"] = number

        stack.eventually("$number cancelled") { stack.orderStatus(number) == "CANCELLED" }
        checkNotNull(stack.order(number))["cancelReason"].asString().assert().contains("pen")
        stack.stock("pen")["available"].asInt().assert().isEqualTo(1)
        stack.payment(number).assert().isNull()
    }

    @Test
    @Order(4)
    fun `the sales dataset should sum the revenue of the orders by status and by day`() {
        val orders = listOf("alice", "bob").joinToString(",") { "\"${numbers.getValue(it)}\"" }
        val byStatus = """{"kind":"aggregate","filter":{"op":"in","field":"aggregate_id","values":[$orders]},""" +
            """"groupBy":[{"type":"terms","field":"status","alias":"status"}],""" +
            """"metrics":[{"type":"count","alias":"orders"},$REVENUE],"sort":[{"field":"status","direction":"asc"}]}"""
        // The Sink writes behind the commits: wait until both orders are in their last state.
        val rows = awaitSales(
            byStatus
        ) { rows -> rows.map { it["status"].asString() } == listOf("CANCELLED", "SHIPPED") }
        rows.map {
            Triple(
                it["status"].asString(),
                it["orders"].asLong(),
                it["revenue"].decimalValue().stripTrailingZeros()
            )
        }
            .assert().containsExactly(
                Triple("CANCELLED", 1L, "6".toBigDecimal()),
                Triple("SHIPPED", 1L, "29".toBigDecimal()),
            )

        val byDay = """{"kind":"aggregate","filter":{"op":"eq","field":"status","value":"SHIPPED"},""" +
            """"groupBy":[{"type":"date-histogram","field":"commit_time","alias":"day","unit":"day"}],""" +
            """"metrics":[$REVENUE]}"""
        val days = sales(byDay)
        days.assert().describedAs(days.toString()).hasSize(1)
        days.single()["revenue"].decimalValue().assert().isEqualByComparingTo("29.00")
    }

    @Test
    @Suppress("LongMethod") // One flow across a node's kill and its replacement: steps that hold only together.
    @Order(5)
    fun `an ordering node killed mid-flow should lose no effect and repeat none once replaced`() {
        product("kite", "Wow kite", "20.00")
        receive("kite", 10)
        addItem("carol", "kite", price("kite"), 2)
        awaitOrderProcessCheckpoints()

        val checkedOut = checkout("carol", mapOf(WAIT to TO_ORDERING, WAIT_TIMEOUT to "30s"))
        checkedOut["status"].asString().assert().describedAs(checkedOut.toString()).isEqualTo("succeeded")
        val number = checkedOut["ref"]["id"].asString()
        val partition = stack.orderPartition(number)
        val owner = awaitOwner(partition)
        val probe = probesOn(partition).first()
        // Killed as soon as the checkout answered, while the order process goes on.
        val killed = checkNotNull(stack.ordering.remove(owner))
        killed.kill()
        val killedAt = System.nanoTime()

        // On the killed node's internal port: the basket calls the ordering there (decision D193).
        val replacement = stack.startOrdering(REPLACEMENT, killed.internalPort)
        stack.ordering[REPLACEMENT] = replacement
        val started = since(killedAt)
        // A node that does not hold a partition's lease runs its commands itself (D71), so the partition takes a
        // command again as soon as a node serves; its subscriptions, the order process's, wait for the lease.
        val answers = mutableListOf<String>()
        stack.eventually(
            "a command of partition $partition taken",
            TAKEOVER_BOUND,
            { "Answers: ${answers.distinct()}" }
        ) {
            submitProbe(replacement, probe, answers)
        }
        val commands = since(killedAt)
        var successor: String? = null
        stack.eventually("the lease of partition $partition taken over", TAKEOVER_BOUND) {
            successor = stack.orderingOwnerOf(partition)
            successor != null && successor != owner
        }
        val lease = since(killedAt)
        stack.eventually("$number paid after the kill", TAKEOVER_BOUND, { "$number: ${stack.order(number)}" }) {
            stack.orderStatus(number) == "PAID"
        }
        val paid = since(killedAt)
        println(
            "[eshop-e2e] $owner killed: $REPLACEMENT served after ${started.toMillis()} ms, partition $partition took a " +
                "command after ${commands.toMillis()} ms, its lease ($successor) after ${lease.toMillis()} ms, and " +
                "$number was paid after ${paid.toMillis()} ms.",
        )
        lease.assert().isLessThan(TAKEOVER_BOUND)

        ship(number)
        stack.eventually("the reservation of $number committed") {
            stack.stock("kite")["reservations"][number] == null
        }
        // One order, one payment, the stock reserved and taken once.
        stack.stock("kite")["onHand"].asInt().assert().isEqualTo(8)
        stack.stock("kite")["available"].asInt().assert().isEqualTo(8)
        stack.events(stack.inventory, "/eshop-inventory/stock/kite").map(::simpleName)
            .assert().containsExactly("StockReceived", "StockReserved", "ReservationCommitted")
        orderEvents(number).assert().containsExactly(
            "OrderSubmitted",
            "OrderAwaitingValidation",
            "OrderStockItemConfirmed",
            "OrderStockConfirmed",
            "ScheduleSet",
            "OrderPaid",
            "ScheduleCancelled",
            "OrderShipped",
        )
        stack.events(stack.payment, "/eshop-payment/payment/$number").map(::simpleName)
            .assert().containsExactly("PaymentRequested", "PaymentSucceeded")
        checkNotNull(stack.payment(number))["amount"].decimalValue().assert().isEqualByComparingTo("40.00")
        // The probe is cancelled as well: its product has no stock.
        stack.eventually("the probe $probe cancelled") { stack.orderStatus(probe) == "CANCELLED" }
    }

    @Test
    @Order(6)
    fun `the ordering's nodes should never give one order number twice`() {
        val nodes = stack.ordering.values.toList()
        nodes.assert().hasSize(2)
        val pool = Executors.newFixedThreadPool(nodes.size * 2)
        val numbers = try {
            pool.invokeAll((0 until ORDERS_ACROSS_NODES).map { n -> Callable { submitNew(nodes[n % nodes.size]) } })
                .map { it.get() }
        } finally {
            pool.shutdown()
        }
        numbers.forEach { it.assert().matches(ORDER_NUMBER.toPattern()) }
        numbers.toSet().assert().describedAs(numbers.toString()).hasSize(ORDERS_ACROSS_NODES)
    }

    /**
     * Submits to [node] an order that names no id, as the basket's checkout does, of a product the inventory has no
     * stock of: the number the node gave it.
     */
    private fun submitNew(node: EshopService): String {
        val submitted = node.post(
            "/eshop-ordering/order/submit-order",
            """{"items":[{"productId":"none","unitPrice":1.00,"quantity":1}]}""",
            mapOf(WAIT to "committed") + EshopStack.buyer("dora"),
        )
        submitted.status.assert().describedAs(submitted.body).isEqualTo(OK)
        return json.readTree(submitted.body)["ref"]["id"].asString()
    }

    /**
     * Submits the order [id] of a product the inventory has no stock of, which the order process then cancels;
     * whether [service] committed it. A try that failed late may have committed it, which the next one finds.
     */
    private fun submitProbe(
        service: EshopService,
        id: String,
        answers: MutableList<String> = mutableListOf()
    ): Boolean {
        val submitted = service.post(
            "/eshop-ordering/order/$id/submit-order",
            """{"items":[{"productId":"none","unitPrice":1.00,"quantity":1}]}""",
            // Until it is committed only: the snapshot it would wait for by default is the lease owner's to write.
            mapOf(WAIT to "committed") + EshopStack.EMPLOYEE,
        )
        answers += "${submitted.status} ${submitted.body.take(ANSWER)}"
        return submitted.status == OK || "wow.aggregate.exists" in submitted.body
    }

    private fun since(start: Long): Duration = Duration.ofNanos(System.nanoTime() - start)

    private fun product(id: String, name: String, price: String) {
        // An employee files the catalog. The brand and the category exist after the first product: their second
        // creation is refused, and ignored.
        stack.catalog.post("/eshop-catalog/brand/wow/create-brand", """{"name":"Wow"}""", EshopStack.EMPLOYEE)
        stack.catalog.post("/eshop-catalog/category/goods/create-category", """{"name":"Goods"}""", EshopStack.EMPLOYEE)
        val created = stack.catalog.post(
            "/eshop-catalog/product/$id/create-product",
            """{"name":"$name","price":$price,"brandId":"wow","categoryId":"goods"}""",
            EshopStack.EMPLOYEE,
        )
        created.status.assert().describedAs(created.body).isEqualTo(OK)
        val published = stack.catalog.post("/eshop-catalog/product/$id/publish-product", "{}", EshopStack.EMPLOYEE)
        published.status.assert().describedAs(published.body).isEqualTo(OK)
    }

    /** The price of [product], as a buyer reads it from the catalog: a product belongs to the tenant (D189). */
    private fun price(product: String): String {
        val state = checkNotNull(
            stack.state(stack.catalog, "/eshop-catalog/product/$product/state", EshopStack.buyer("dave"))
        )
        state["status"].asString().assert().isEqualTo("PUBLISHED")
        return state["price"].decimalValue().toPlainString()
    }

    private fun receive(product: String, quantity: Int) {
        val received = stack.inventory.post(
            "/eshop-inventory/stock/$product/receive-stock",
            """{"quantity":$quantity}"""
        )
        received.status.assert().describedAs(received.body).isEqualTo(OK)
    }

    private fun addItem(buyer: String, product: String, price: String, quantity: Int) =
        addItem(EshopStack.buyer(buyer), product, price, quantity)

    private fun addItem(headers: Map<String, String>, product: String, price: String, quantity: Int) {
        val added = stack.basket.post(
            "/eshop-basket/basket/add-basket-item",
            """{"productId":"$product","unitPrice":$price,"quantity":$quantity}""",
            headers,
        )
        added.status.assert().describedAs(added.body).isEqualTo(OK)
    }

    private fun checkout(buyer: String, headers: Map<String, String> = emptyMap()): JsonNode {
        val checkedOut = stack.basket.post(
            "/eshop-basket/basket/checkout-basket",
            "{}",
            headers + EshopStack.buyer(buyer)
        )
        checkedOut.status.assert().describedAs(checkedOut.body).isEqualTo(OK)
        return json.readTree(checkedOut.body)
    }

    private fun ship(order: String) {
        val shipped = stack.anyOrdering.post("/eshop-ordering/order/$order/ship-order", "{}", EshopStack.EMPLOYEE)
        shipped.status.assert().describedAs(shipped.body).isEqualTo(OK)
    }

    private fun basketItems(buyer: String): List<JsonNode> =
        checkNotNull(
            stack.state(stack.basket, "/eshop-basket/basket/$buyer/state", EshopStack.buyer(buyer))
        )["items"].values().toList()

    private fun orderEvents(order: String): List<String> =
        stack.events(stack.anyOrdering, "/eshop-ordering/order/$order").map(::simpleName)

    private fun simpleName(event: String): String = event.substringAfterLast('.')

    /**
     * Awaits the order process's starting checkpoints in every partition: its subscriptions save them as they start, 0
     * in a partition without an order yet (#4390), so the next owner of a partition does not start at a later end. An
     * order's partition is known only once the ordering has numbered it, so every partition is awaited.
     */
    private fun awaitOrderProcessCheckpoints() {
        stack.eventually("the order process's checkpoints in every partition") {
            (0 until EshopStack.PARTITIONS).all {
                stack.checkpointed(EshopStack.ORDERING_DATABASE, "OrderProcessSaga.", it) == ORDER_PROCESS_HANDLERS
            }
        }
    }

    /** The node holding [partition]'s lease, once one does. */
    private fun awaitOwner(partition: Int): String {
        var owner: String? = null
        stack.eventually("an owner of partition $partition") {
            owner = stack.orderingOwnerOf(partition)
            owner != null
        }
        return checkNotNull(owner)
    }

    /** Order ids on [partition], `probe-<n>`. */
    private fun probesOn(partition: Int): Sequence<String> =
        generateSequence(0) { it + 1 }.map { "probe-$it" }.filter { stack.orderPartition(it) == partition }

    private fun sales(query: String): List<JsonNode> {
        val answer = stack.anyOrdering.post(SALES, query, EshopStack.EMPLOYEE)
        answer.status.assert().describedAs(answer.body).isEqualTo(OK)
        return json.readTree(answer.body)["rows"].values().toList()
    }

    private fun awaitSales(query: String, condition: (List<JsonNode>) -> Boolean): List<JsonNode> {
        var last: Answer? = null
        var rows: List<JsonNode> = emptyList()
        stack.eventually("the sales dataset matched", detail = { "The last answer: ${last?.status} ${last?.body}" }) {
            // Until the Sink has created the view, the dataset's storage is unavailable.
            val answer = stack.anyOrdering.post(SALES, query, EshopStack.EMPLOYEE)
            last = answer
            answer.status == OK && condition(json.readTree(answer.body)["rows"].values().toList().also { rows = it })
        }
        return rows
    }

    private companion object {
        const val OK = 200

        /** The order process's subscriptions of the order's log: `onOrderSubmitted`, and its stock steps' handler. */
        const val ORDER_PROCESS_HANDLERS = 2
        const val WAIT = "Wow-Wait"
        const val WAIT_TIMEOUT = "Wow-Wait-Timeout"
        const val SALES = "/wow/dataset/eshop-ordering/sales/query"
        const val REVENUE = """{"type":"numeric","function":"sum","expression":{"type":"field","field":"totalAmount"},"alias":"revenue"}"""
        const val REPLACEMENT = "ordering-3"
        const val TO_ORDERING = EshopStack.CHECKOUT_TO_ORDER
        const val FULL_CHAIN = EshopStack.CHECKOUT_TO_PAID
        const val FULL_CHAIN_HOPS = 15
        const val ANSWER = 300
        const val ORDERS_ACROSS_NODES = 40
        val TAKEOVER_BOUND: Duration = Duration.ofSeconds(90)
    }
}

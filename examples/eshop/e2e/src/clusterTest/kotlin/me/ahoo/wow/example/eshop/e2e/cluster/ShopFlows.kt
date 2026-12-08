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

import me.ahoo.wow.example.eshop.e2e.Answer
import me.ahoo.wow.example.eshop.e2e.EshopStack
import me.ahoo.wow.example.eshop.e2e.ORDER_NUMBER
import me.ahoo.wow.example.eshop.e2e.json
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * The eShop's flows as a client drives them through the gateway (the requests of EshopFullChainTest), and what the
 * run did, for the verdict: the stock each product received, every buyer's checkouts, the numbers the ordering gave
 * the orders their answers named, and the orders shipped. With a [ledger], all of that is also kept across the test's
 * runs: read back when the flows are made, and appended as they record it.
 */
class ShopFlows(val shop: Shop, private val ledger: RunLedger? = null) {
    /** Each product's received quantity. */
    val received: MutableMap<String, Int> = ConcurrentHashMap()

    /** Each buyer's checkout attempts. */
    val checkouts: MutableMap<String, AtomicInteger> = ConcurrentHashMap()

    /**
     * The order numbers the checkouts' answers named, one per answered checkout that reached the order's commit: the
     * ordering numbers each order (`SO-<yyMMdd>-<sequence>`), on whichever of its nodes admits it.
     */
    val numbers: MutableCollection<String> = ConcurrentLinkedQueue()

    /** The orders the run shipped. */
    val shipped: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        ledger?.entries()?.forEach { entry ->
            when (entry.kind) {
                RunLedger.RECEIVED -> received.merge(entry.key, entry.quantity, Int::plus)
                RunLedger.CHECKOUT -> checkouts.computeIfAbsent(entry.key) { AtomicInteger() }.incrementAndGet()
                RunLedger.NUMBER -> numbers += entry.key
                RunLedger.SHIPPED -> shipped += entry.key
            }
        }
    }

    fun product(id: String, name: String, price: String) {
        // The brand and the category exist after the first product: their second creation is refused, and ignored.
        shop.post("/eshop-catalog/brand/wow/create-brand", """{"name":"Wow"}""", Who.EMPLOYEE)
        shop.post("/eshop-catalog/category/goods/create-category", """{"name":"Goods"}""", Who.EMPLOYEE)
        shop.post(
            "/eshop-catalog/product/$id/create-product",
            """{"name":"$name","price":$price,"brandId":"wow","categoryId":"goods"}""",
            Who.EMPLOYEE,
        ).require("create the product $id")
        shop.post("/eshop-catalog/product/$id/publish-product", "{}", Who.EMPLOYEE).require("publish $id")
    }

    /** The price of [product], as a buyer reads it from the catalog. */
    fun price(product: String): String {
        val state = checkNotNull(
            state("/eshop-catalog/product/$product/state", Who.buyer("dave"))
        ) { "No product $product." }
        check(state["status"].asString() == "PUBLISHED") { "$product is ${state["status"]}." }
        return state["price"].decimalValue().toPlainString()
    }

    fun receive(product: String, quantity: Int) {
        shop.post("/eshop-inventory/stock/$product/receive-stock", """{"quantity":$quantity}""", Who.EMPLOYEE)
            .require("receive $quantity of $product")
        received.merge(product, quantity, Int::plus)
        ledger?.append(RunLedger.Entry(RunLedger.RECEIVED, product, quantity))
    }

    /** Adds to [buyer]'s own basket, by the route that names none. */
    fun addItem(buyer: String, product: String, price: String, quantity: Int): Answer = shop.post(
        "/eshop-basket/basket/add-basket-item",
        """{"productId":"$product","unitPrice":$price,"quantity":$quantity}""",
        Who.buyer(buyer),
    )

    /**
     * Checks [buyer]'s basket out with [headers] (a Wow-Wait); the answer, whatever it is. An answer that names the
     * order adds its number to [numbers].
     */
    fun checkout(buyer: String, headers: Map<String, String> = emptyMap(), timeout: Duration = Shop.TIMEOUT): Answer {
        checkouts.computeIfAbsent(buyer) { AtomicInteger() }.incrementAndGet()
        ledger?.append(RunLedger.Entry(RunLedger.CHECKOUT, buyer))
        return shop.post("/eshop-basket/basket/checkout-basket", "{}", Who.buyer(buyer), headers, timeout)
            .also { answer ->
                numberOf(answer)?.let { number ->
                    numbers += number
                    ledger?.append(RunLedger.Entry(RunLedger.NUMBER, number))
                }
            }
    }

    /**
     * The number of the order a checkout's [answer] names: its result's aggregate when that is the order, or the
     * order's payment, whose id is its order's; null for an answer that names neither (the basket's commit alone, a
     * wait that timed out, a failure).
     */
    private fun numberOf(answer: Answer): String? {
        if (answer.status != OK) return null
        val ref = runCatching { json.readTree(answer.body)["ref"] }.getOrNull() ?: return null
        val type = ref["type"]?.let { it["context"].asString() to it["name"].asString() }
        return ref["id"].asString().takeIf { type in NUMBERED }
    }

    /** The number of the order a checkout's final [result] names, which must be an order's number. */
    fun numberOf(result: JsonNode): String {
        val number = result["ref"]["id"].asString()
        check(ORDER_NUMBER.matches(number)) { "No order number in $result" }
        return number
    }

    /** Checks out with the wait [chain] and its [waitTimeout]: the final result, failing unless it was answered 200. */
    fun checkoutWaiting(buyer: String, chain: String, waitTimeout: String = "30s"): JsonNode {
        val answer = checkout(
            buyer,
            mapOf(WAIT to chain, WAIT_TIMEOUT to waitTimeout)
        ).require("check $buyer's basket out")
        return json.readTree(answer.body)
    }

    fun ship(order: String) {
        command("/eshop-ordering/order/$order/ship-order", "{}", Who.EMPLOYEE).committed("ship $order")
        shipped += order
        ledger?.append(RunLedger.Entry(RunLedger.SHIPPED, order))
    }

    /**
     * Sends a command as a client should: with a request id of its own, sent again with the same id when the gateway
     * could not deliver it (no answer, or a 502, 503 or the 500 it gives for a connection a crashed pod reset), so a
     * command that did land is not executed twice (Wow deduplicates by request id). Each resend goes to [onLate].
     */
    fun command(path: String, body: String, who: Who): Answer {
        val headers = mapOf(REQUEST_ID to UUID.randomUUID().toString())
        var answer = shop.post(path, body, who, headers)
        var attempt = 1
        while (answer.undelivered() && attempt < RESENDS) {
            onLate("$path not delivered (${answer.status} ${answer.body.take(BODY)}); sent again, same request id")
            Thread.sleep(POLL.toMillis())
            answer = shop.post(path, body, who, headers)
            attempt++
        }
        return answer
    }

    private fun Answer.undelivered(): Boolean =
        status == Shop.UNREACHABLE || status in GATEWAY_FAILURES && !body.startsWith("{\"type\":\"urn:wow:")

    /**
     * Accepts this answer as the command committed: 200, or the default wait's 504 that reached `committed` (the
     * snapshot hop did not come in time, the command took effect), which [onLate] records; anything else fails.
     */
    fun Answer.committed(what: String): Answer {
        if (status == GATEWAY_TIMEOUT && "after reaching committed" in body) {
            onLate("$what: committed, but its default wait (the snapshot) timed out: ${body.take(BODY)}")
            return this
        }
        return require(what)
    }

    /** Where a command that committed but whose wait timed out is recorded (the report's notes). */
    var onLate: (String) -> Unit = {}

    /** The state at [path], read by [who] (an employee by default), or null while there is none. */
    fun state(path: String, who: Who = Who.EMPLOYEE): JsonNode? = view(path, who)?.get("state")

    /** The full snapshot view at [path] (state, scope, version), or null while there is none. */
    fun view(path: String, who: Who = Who.EMPLOYEE): JsonNode? {
        val answer = shop.get(path, who)
        if (answer.status == NOT_FOUND) return null
        check(answer.status == OK) { "GET $path answered ${answer.status}: ${answer.body.take(BODY)}" }
        return json.readTree(answer.body)
    }

    fun order(id: String): JsonNode? = state("/eshop-ordering/order/$id/state")

    fun orderStatus(id: String): String? = order(id)?.get("status")?.asString()

    fun payment(id: String): JsonNode? = state("/eshop-payment/payment/$id/state")

    fun stock(product: String): JsonNode =
        checkNotNull(state("/eshop-inventory/stock/$product/state")) { "No stock of $product." }

    /** The commits of the aggregate at [path] (`…/state/trace`): each with its version, request id and event names. */
    fun trace(path: String): List<TracedCommit> {
        val commits = mutableListOf<TracedCommit>()
        var from: Int? = 1
        while (from != null) {
            val answer = shop.get("$path/state/trace?from=$from&limit=$TRACE_PAGE", Who.EMPLOYEE)
            if (from == 1 && answer.status == NOT_FOUND) return commits
            check(answer.status == OK) { "GET $path/state/trace answered ${answer.status}: ${answer.body.take(BODY)}" }
            val body = json.readTree(answer.body)
            val page = body["commits"].values().map { commit ->
                TracedCommit(
                    commit["version"].asInt(),
                    commit["requestId"].asString(),
                    commit["events"].values().map { it["name"].asString().substringAfterLast('.') },
                )
            }
            commits += page
            from = body["next"]?.takeIf { !it.isNull }?.asInt()
        }
        return commits
    }

    /**
     * Every order the ordering holds, by number: the run's, the cluster being the run's own. A checkout whose answer a
     * fault lost names no order, and its number is the ordering's to give, so the orders are read from the ordering
     * itself, [ORDER_PAGE] at a time, by cursor: a paged query refuses a window past 10,000 records, which a drill's
     * orders outgrow.
     */
    fun orders(): List<String> {
        val orders = mutableListOf<String>()
        var cursor: String? = null
        do {
            val after = cursor?.let { ""","cursor":${json.writeValueAsString(it)}""" }.orEmpty()
            val answer = shop.post(
                "/eshop-ordering/order/snapshot/query",
                """{"kind":"cursor","filter":{"op":"match-all"},"sort":[{"field":"aggregateId","direction":"asc"}],""" +
                    """"size":$ORDER_PAGE$after}""",
                Who.EMPLOYEE,
            ).require("list the orders")
            val page = json.readTree(answer.body)
            orders += page["list"].values().map { it["aggregateId"].asString() }
            cursor = page["nextCursor"]?.takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        return orders
    }

    /** [condition], polled until it holds, for at most [deadline]; the failure says [what] and the [detail]. */
    fun eventually(
        what: String,
        deadline: Duration = DEADLINE,
        detail: () -> String = { "" },
        condition: () -> Boolean
    ) {
        val until = System.nanoTime() + deadline.toNanos()
        while (!runCatching(condition).getOrDefault(false)) {
            if (System.nanoTime() > until) throw AssertionError("Not reached in $deadline: $what. ${detail()}")
            Thread.sleep(POLL.toMillis())
        }
    }

    data class TracedCommit(val version: Int, val requestId: String, val events: List<String>)

    companion object {
        const val OK = 200
        const val NOT_FOUND = 404
        const val GATEWAY_TIMEOUT = 504
        const val REQUEST_ID = "Wow-Request-Id"
        const val RESENDS = 3

        /** What the gateway answers itself when it could not reach the service (not a service's problem+json). */
        val GATEWAY_FAILURES = setOf(500, 502, 503)
        const val BODY = 600
        const val TRACE_PAGE = 1000

        /** The orders a page of [orders] lists: the largest page the HTTP API serves (above, `wow.query.invalid`). */
        const val ORDER_PAGE = 100

        /** The aggregates a checkout's answer names its order by: the order, or its payment, whose id is the order's. */
        val NUMBERED = setOf("eshop-ordering" to "order", "eshop-payment" to "payment")
        const val WAIT = "Wow-Wait"
        const val WAIT_TIMEOUT = "Wow-Wait-Timeout"
        const val TO_ORDERING = EshopStack.CHECKOUT_TO_ORDER
        const val FULL_CHAIN = EshopStack.CHECKOUT_TO_PAID
        val DEADLINE: Duration = Duration.ofSeconds(90)
        val POLL: Duration = Duration.ofMillis(500)

        /** The sum of an order's items, unit price times quantity. */
        fun total(order: JsonNode): BigDecimal = order["items"].values().fold(BigDecimal.ZERO) { sum, item ->
            sum + item["unitPrice"].decimalValue() * item["quantity"].decimalValue()
        }

        fun Answer.require(what: String): Answer {
            check(status == OK) { "$what: answered $status ${body.take(BODY)}" }
            return this
        }
    }
}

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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.dsl.cursorQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.example.eshop.catalog.api.product.ProductStateView
import me.ahoo.wow.example.eshop.catalog.api.product.ProductStatus
import me.ahoo.wow.example.eshop.e2e.Answer
import me.ahoo.wow.example.eshop.e2e.EshopStack
import me.ahoo.wow.example.eshop.e2e.ORDER_NUMBER
import me.ahoo.wow.example.eshop.inventory.api.stock.StockStateView
import me.ahoo.wow.example.eshop.ordering.api.order.EshopOrderingContract
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStateView
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStatus
import me.ahoo.wow.example.eshop.payment.api.payment.EshopPaymentContract
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentStateView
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

    /** The product state of [id], read by [who] (an employee by default), or null while there is none. */
    fun productState(id: String, who: Who = Who.EMPLOYEE): ProductStateView? =
        shop.query(who) { snapshots<ProductStateView>().state(id)?.state }

    /** The price of [product], as a buyer reads it from the catalog. */
    fun price(product: String): String {
        val state = checkNotNull(productState(product, Who.buyer("dave"))) { "No product $product." }
        check(state.status == ProductStatus.PUBLISHED) { "$product is ${state.status}." }
        return state.price.toPlainString()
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
    internal fun numberOf(answer: Answer): String? {
        if (answer.status != OK) return null
        val ref = ClusterResponses.commandResultOrNull(answer.body)?.ref ?: return null
        return ref.id.takeIf { ref.type in NUMBERED }
    }

    /** The number of the order a checkout's final [result] names, which must be an order's number. */
    fun numberOf(result: CommandResult): String {
        val number = result.ref.id
        check(ORDER_NUMBER.matches(number)) { "No order number in $result" }
        return number
    }

    /** Checks out with the wait [chain] and its [waitTimeout]: the final result, failing unless it was answered 200. */
    fun checkoutWaiting(buyer: String, chain: String, waitTimeout: String = "30s"): CommandResult {
        val answer = checkout(
            buyer,
            mapOf(WAIT to chain, WAIT_TIMEOUT to waitTimeout),
        ).require("check $buyer's basket out")
        return ClusterResponses.commandResult(answer.body)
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

    fun order(id: String): OrderStateView? =
        shop.query(Who.EMPLOYEE) { snapshots<OrderStateView>().state(id)?.state }

    fun orderStatus(id: String): OrderStatus? = order(id)?.status

    fun payment(id: String): PaymentStateView? =
        shop.query(Who.EMPLOYEE) { snapshots<PaymentStateView>().state(id)?.state }

    fun stock(product: String): StockStateView = checkNotNull(
        shop.query(Who.EMPLOYEE) { snapshots<StockStateView>().state(product)?.state },
    ) { "No stock of $product." }

    /** The commits of the aggregate at [path] (`…/state/trace`): each with its version, request id and event names. */
    fun trace(path: String): List<TracedCommit> {
        val commits = mutableListOf<TracedCommit>()
        var from: Int? = 1
        while (from != null) {
            val answer = shop.get("$path/state/trace?from=$from&limit=$TRACE_PAGE", Who.EMPLOYEE)
            if (from == 1 && answer.status == NOT_FOUND) return commits
            check(answer.status == OK) { "GET $path/state/trace answered ${answer.status}: ${answer.body.take(BODY)}" }
            val page = ClusterResponses.tracePage(answer.body)
            commits += page.commits.map { commit ->
                TracedCommit(commit.version, commit.requestId, commit.events.map { it.simpleName })
            }
            from = page.next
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
            val page = shop.query(Who.EMPLOYEE) {
                snapshots<OrderStateView>().cursor(
                    cursorQuery {
                        sort { EshopOrderingContract.Order.AGGREGATE_ID.asc() }
                        size(ORDER_PAGE)
                        cursor(cursor)
                    },
                )
            }
            orders += page.list.map { it.ref.id }
            cursor = page.nextCursor
        } while (cursor != null)
        return orders
    }

    /** [condition], polled until it holds, for at most [deadline]; the failure says [what] and the [detail]. */
    fun eventually(
        what: String,
        deadline: Duration = DEADLINE,
        detail: () -> String = { "" },
        condition: () -> Boolean,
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
        val NUMBERED: Set<AggregateType> = setOf(
            EshopOrderingContract.Order.TYPE,
            EshopPaymentContract.Payment.TYPE,
        )
        const val WAIT = "Wow-Wait"
        const val WAIT_TIMEOUT = "Wow-Wait-Timeout"
        const val TO_ORDERING = EshopStack.CHECKOUT_TO_ORDER
        const val FULL_CHAIN = EshopStack.CHECKOUT_TO_PAID
        val DEADLINE: Duration = Duration.ofSeconds(90)
        val POLL: Duration = Duration.ofMillis(500)

        /** The sum of an order's items, unit price times quantity. */
        fun total(order: OrderStateView): BigDecimal = order.items.fold(BigDecimal.ZERO) { sum, item ->
            sum + item.unitPrice * item.quantity.toBigDecimal()
        }

        fun Answer.require(what: String): Answer {
            check(status == OK) { "$what: answered $status ${body.take(BODY)}" }
            return this
        }
    }
}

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

package me.ahoo.wow.example.eshop.e2e.soak

import me.ahoo.wow.example.eshop.e2e.EshopStack
import me.ahoo.wow.example.eshop.e2e.json
import tools.jackson.databind.JsonNode
import kotlin.random.Random

/**
 * The soak's end-of-run invariant verification, streamed aggregate by aggregate and commit by commit through JDBC
 * cursors so heap stays bounded regardless of run length (#7188).
 */
internal class SoakFinalChecks(
    private val stack: SoakStack,
    private val config: SoakConfig,
    private val invariants: Invariants,
    private val faultAround: (Long) -> String?,
) {
    fun run(orders: List<SoakOrder>, tablesByContext: Map<String, Map<String, String>>) {
        checkWaits(orders)
        checkExactlyOnce(orders, tablesByContext)
        checkFlows(orders, tablesByContext)
        checkReplays(tablesByContext)
    }

    private fun checkWaits(orders: List<SoakOrder>) {
        orders.flatMap { order -> order.requests.toList() }.forEach { request ->
            request.attempts.toList().forEach { attempt ->
                invariants.waitsAnswered.check()
                val hung = attempt.outcome == Outcome.HUNG
                if (hung || (attempt.outcome == Outcome.TIMEOUT && attempt.hop == null)) {
                    invariants.waitsAnswered.violate(
                        linkedMapOf(
                            "requestId" to request.requestId,
                            "outcome" to attempt.outcome.name,
                            "node" to attempt.node,
                            "at" to attempt.at,
                            "millis" to attempt.millis,
                            "detail" to attempt.detail,
                            "fault" to faultAround(attempt.at),
                        ),
                    )
                }
            }
        }
    }

    /** Commands committed exactly once by request id; the log holds no request id of the soak no client sent. */
    private fun checkExactlyOnce(orders: List<SoakOrder>, tablesByContext: Map<String, Map<String, String>>) {
        val logged = mapOf(
            "basket" to requestCounts("basket", tablesByContext.getValue("basket").values),
            "ordering" to requestCounts("ordering", tablesByContext.getValue("ordering").values),
        )
        val sent = mutableSetOf<String>()
        orders.flatMap { it.requests.toList() }.forEach { request ->
            sent += request.requestId
            val count = logged[request.context]?.get(request.requestId) ?: 0
            invariants.exactlyOnce.check()
            val answeredCommitted = request.committed
            if (count > 1 || (answeredCommitted && count != 1)) {
                invariants.exactlyOnce.violate(
                    linkedMapOf(
                        "requestId" to request.requestId,
                        "context" to request.context,
                        "inLog" to count,
                        "answers" to request.attempts.map { "${it.outcome}${it.code?.let { code -> " $code" } ?: ""}" },
                    ),
                )
            }
        }
        logged.forEach { (context, counts) ->
            counts.keys.filter { it.startsWith("c") && ':' in it && it !in sent }.forEach { requestId ->
                invariants.exactlyOnce.violate(
                    linkedMapOf("requestId" to requestId, "context" to context, "sent" to false)
                )
            }
        }
    }

    private fun requestCounts(context: String, tables: Collection<String>): Map<String, Int> =
        stack.connect(SoakStack.DATABASES.getValue(context)).use { connection ->
            val database = SoakDatabase(connection, context)
            val counts = HashMap<String, Int>()
            tables.forEach { table ->
                database.requestCounts(table).forEach { (requestId, count) ->
                    counts.merge(requestId, count, Int::plus)
                }
            }
            counts
        }

    /** Each order's events, its payment's and its stock's, as its scenario calls for; the stock adds up. */
    private fun checkFlows(orders: List<SoakOrder>, tablesByContext: Map<String, Map<String, String>>) {
        val ordersByBuyer = orders.associateBy { it.buyer }
        val ordersById = orders.filter { !it.orderId.isNullOrEmpty() }.associateBy { it.orderId!! }
        orders.forEach { invariants.noDuplicateEffects.check() }

        val checkedOutBuyers = checkBaskets(tablesByContext.getValue("basket")["basket"], ordersByBuyer)
        val (stockByOrder, stockStates) = readStock(tablesByContext.getValue("inventory")["stock"])
        val shippedA = checkOrders(
            tablesByContext.getValue("ordering")["order"],
            tablesByContext.getValue("payment")["payment"],
            orders,
            ordersById,
            checkedOutBuyers,
            stockByOrder,
        )
        checkPayments(tablesByContext.getValue("payment")["payment"], ordersById, checkedOutBuyers)
        orders.forEach { order ->
            if (order.buyer in checkedOutBuyers) {
                expect(order, "stock", stockByOrder[order.orderId.orEmpty()].orEmpty(), expected(order).third)
            }
        }
        checkStock(stockStates, shippedA)
    }

    private fun checkBaskets(table: String?, ordersByBuyer: Map<String, SoakOrder>): Set<String> {
        if (table == null) return emptySet()
        val checkedOutBuyers = HashSet<String>()
        stack.connect(SoakStack.DATABASES.getValue("basket")).use { connection ->
            SoakDatabase(connection, "basket").forEachAggregateCommits(table) { buyer, commits ->
                val checkedOut = commits.any { commit -> commit.events.any { it.name == "BasketCheckedOut" } }
                if (checkedOut) checkedOutBuyers += buyer
                val order = ordersByBuyer[buyer] ?: return@forEachAggregateCommits
                val expectedBasket = listOf("BasketItemAdded") +
                    if (checkedOut) listOf("BasketCheckedOut") else emptyList()
                expect(order, "basket", names(commits), expectedBasket)
            }
        }
        return checkedOutBuyers
    }

    private fun readStock(table: String?): Pair<Map<String, List<String>>, Map<String, JsonNode>> {
        if (table == null) return emptyMap<String, List<String>>() to emptyMap()
        val byOrder = HashMap<String, MutableList<String>>()
        val labels = HashMap<String, String>()
        val states = stack.connect(SoakStack.DATABASES.getValue("inventory")).use { connection ->
            val database = SoakDatabase(connection, "inventory")
            database.forEachCommit(table) { commit ->
                commit.events.forEach { event ->
                    val orderId = event.payload["orderId"]?.asString() ?: return@forEach
                    val label = labels.getOrPut("${commit.aggregateId}:${event.name}") {
                        "${commit.aggregateId}:${event.name}"
                    }
                    byOrder.getOrPut(orderId) { ArrayList(2) }.add(label)
                }
            }
            database.snapshotStates(table)
        }
        return byOrder to states
    }

    private fun checkOrders(
        orderTable: String?,
        paymentTable: String?,
        orders: List<SoakOrder>,
        ordersById: Map<String, SoakOrder>,
        checkedOutBuyers: Set<String>,
        stockByOrder: Map<String, List<String>>,
    ): Int {
        var shippedA = 0
        val seenOrderIds = HashSet<String>()
        val orderStatuses = if (orderTable != null) {
            stack.connect(SoakStack.DATABASES.getValue("ordering")).use { connection ->
                val database = SoakDatabase(connection, "ordering")
                val statuses = database.snapshotStatuses(orderTable)
                database.forEachAggregateCommits(orderTable) { id, commits ->
                    seenOrderIds += id
                    val order = ordersById[id] ?: return@forEachAggregateCommits
                    val events = names(commits)
                    if (order.buyer !in checkedOutBuyers) {
                        expect(order, "order", events, emptyList())
                        return@forEachAggregateCommits
                    }
                    shippedA += verifyCheckedOutOrder(order, commits, events, statuses[id], paymentTable, stockByOrder)
                }
                statuses
            }
        } else {
            emptyMap()
        }
        orders.forEach { order ->
            if (order.buyer !in checkedOutBuyers) return@forEach
            val id = order.orderId.orEmpty()
            if (id in seenOrderIds) return@forEach
            verifyCheckedOutOrder(order, emptyList(), emptyList(), orderStatuses[id], paymentTable, stockByOrder)
        }
        return shippedA
    }

    private fun verifyCheckedOutOrder(
        order: SoakOrder,
        commits: List<SoakDatabase.Commit>,
        events: List<String>,
        status: String?,
        paymentTable: String?,
        stockByOrder: Map<String, List<String>>,
    ): Int {
        invariants.flowsComplete.check()
        val id = order.orderId.orEmpty()
        val expectedOrder = expected(order).first
        if (status != expectedOrder.second) {
            val payment = if (paymentTable != null && id.isNotEmpty()) {
                stack.connect(SoakStack.DATABASES.getValue("payment")).use { connection ->
                    names(SoakDatabase(connection, "payment").commitsOfAggregate(paymentTable, id))
                }
            } else {
                emptyList()
            }
            invariants.flowsComplete.violate(
                linkedMapOf(
                    "order" to order.orderId,
                    "scenario" to order.scenario.name,
                    "status" to status,
                    "expected" to expectedOrder.second,
                    "events" to events,
                    "payment" to payment,
                    "stock" to stockByOrder[id].orEmpty(),
                ),
            )
        }
        expect(order, "order", events, expectedOrder.first)
        // A settled order leaves no schedule behind: paying or cancelling it cancels its grace period.
        val pending = pendingSchedules(commits)
        if (status == expectedOrder.second && pending.isNotEmpty()) {
            invariants.flowsComplete.violate(
                linkedMapOf("order" to order.orderId, "status" to status, "pendingSchedules" to pending),
            )
        }
        return if (order.scenario == Scenario.PAID && "OrderShipped" in events) order.quantity else 0
    }

    private fun checkPayments(
        table: String?,
        ordersById: Map<String, SoakOrder>,
        checkedOutBuyers: Set<String>,
    ) {
        if (table == null) return
        stack.connect(SoakStack.DATABASES.getValue("payment")).use { connection ->
            SoakDatabase(connection, "payment").forEachAggregateCommits(table) { id, commits ->
                val order = ordersById[id] ?: return@forEachAggregateCommits
                if (order.buyer !in checkedOutBuyers) return@forEachAggregateCommits
                expect(order, "payment", names(commits), expected(order).second)
            }
        }
    }

    private fun expected(order: SoakOrder): Triple<Pair<List<String>, String>, List<String>, List<String>> {
        val validated = listOf("OrderSubmitted", "OrderAwaitingValidation")
        val confirmed = validated + listOf("OrderStockItemConfirmed", "OrderStockConfirmed")
        val product = order.scenario.product
        return when (order.scenario) {
            Scenario.PAID -> Triple(
                confirmed + listOf("OrderPaid", "OrderShipped") to "SHIPPED",
                listOf("PaymentRequested", "PaymentSucceeded"),
                listOf("$product:StockReserved", "$product:ReservationCommitted"),
            )

            Scenario.SHORT_STOCK -> Triple(validated + "OrderCancelled" to "CANCELLED", emptyList(), emptyList())
            Scenario.DECLINED -> Triple(
                confirmed + "OrderCancelled" to "CANCELLED",
                listOf("PaymentRequested", "PaymentFailed"),
                listOf("$product:StockReserved", "$product:ReservationReleased"),
            )
        }
    }

    private fun expect(order: SoakOrder, what: String, actual: List<String>, expected: List<String>) {
        if (actual == expected) return
        val repeated = actual.size > expected.size && actual.toSet() == expected.toSet()
        // A flow that did not settle shows as a prefix: flows.complete reports it; anything else is a wrong effect.
        val prefix = actual.size < expected.size && expected.take(actual.size) == actual
        if (prefix) return
        invariants.noDuplicateEffects.violate(
            linkedMapOf(
                "order" to order.orderId,
                "scenario" to order.scenario.name,
                "aggregate" to what,
                "events" to actual,
                "expected" to expected,
                "repeated" to repeated,
                "requests" to order.requests.map { request ->
                    "${request.requestId}: ${request.attempts.joinToString { "${it.outcome}@${it.at}" }}"
                },
            ),
        )
    }

    private fun checkStock(states: Map<String, JsonNode>, shippedA: Int) {
        val expectations = mapOf(
            SoakLoad.PRODUCT_A to SoakChecks.SEED_STOCK - shippedA,
            SoakLoad.PRODUCT_B to SoakChecks.SEED_STOCK,
            SoakLoad.PRODUCT_SHORT to SoakChecks.SHORT_STOCK,
        )
        expectations.forEach { (product, onHand) ->
            invariants.flowsComplete.check()
            val state = states[product]
            val actualOnHand = state?.get("onHand")?.asInt()
            val available = state?.get("available")?.asInt()
            val reservations = state?.get("reservations")?.size() ?: 0
            if (actualOnHand != onHand || available != onHand || reservations != 0) {
                invariants.flowsComplete.violate(
                    linkedMapOf(
                        "stock" to product,
                        "onHand" to actualOnHand,
                        "available" to available,
                        "reservations" to state?.get("reservations")?.toString()?.take(MAX_TEXT),
                        "expectedOnHand" to onHand,
                    ),
                )
            }
        }
    }

    /**
     * A sample of each type's snapshots, and every stock, compared with a replay of their log through the trace: the
     * types each context's Manifest declares, the application's. Wow's built-in aggregates (a context's `schedule`)
     * are in its log and snapshots too, but the Manifest declares none of them and no trace route serves them.
     */
    private fun checkReplays(tablesByContext: Map<String, Map<String, String>>) {
        val random = Random(config.seed)
        tablesByContext.forEach { (context, tables) ->
            val declared = declaredAggregates(context) ?: return@forEach
            stack.connect(SoakStack.DATABASES.getValue(context)).use { connection ->
                val database = SoakDatabase(connection, context)
                tables.filterKeys { it in declared }.forEach { (aggregate, table) ->
                    val ids = database.snapshotIds(table).let { all ->
                        if (aggregate == "stock" || all.size <= config.replaySample) {
                            all
                        } else {
                            all.shuffled(random).take(config.replaySample)
                        }
                    }
                    ids.forEach { id ->
                        val snapshot = database.snapshotState(table, id) ?: return@forEach
                        compareReplay(context, aggregate, id, snapshot)
                    }
                }
            }
        }
    }

    /**
     * The aggregate types the Manifest of [context]'s service declares, as a node of it serves the Manifest to the
     * cluster's services on its internal port; null, recorded as a violation, when none answers it.
     */
    private fun declaredAggregates(context: String): Set<String>? {
        val read = stack.nodes(context).firstOrNull()?.let { node -> runCatching { node.service.manifest() } }
        val manifest = read?.getOrNull()
        if (manifest == null) {
            invariants.readModelsConverge.violate(
                linkedMapOf("context" to context, "manifest" to "${read?.exceptionOrNull()?.message?.take(MAX_TEXT)}"),
            )
            return null
        }
        return manifest.contexts.filter { it.name == "eshop-$context" }
            .flatMap { it.aggregates.map { aggregate -> aggregate.name } }
            .toSet()
    }

    private fun compareReplay(context: String, aggregate: String, id: String, snapshot: JsonNode) {
        invariants.readModelsConverge.check()
        val node = stack.nodes(context).firstOrNull() ?: return
        val path = "/eshop-$context/$aggregate/$id/state/trace"
        var from: Int? = 1
        var last: JsonNode? = null
        while (from != null) {
            val answer = runCatching {
                node.service.get("$path?from=$from&limit=$TRACE_PAGE", EshopStack.EMPLOYEE)
            }.getOrNull()
            if (answer == null || answer.status != OK) {
                invariants.readModelsConverge.violate(
                    linkedMapOf(
                        "aggregate" to "$context.$aggregate",
                        "id" to id,
                        "trace" to "${answer?.status} ${answer?.body?.take(MAX_TEXT)}"
                    ),
                )
                return
            }
            val body = json.readTree(answer.body)
            val commits = body["commits"].values().toList()
            last = commits.lastOrNull() ?: last
            from = body["next"]?.takeIf { !it.isNull }?.asInt()
        }
        val replayed = last?.get("state")
        if (replayed != snapshot) {
            invariants.readModelsConverge.violate(
                linkedMapOf(
                    "aggregate" to "$context.$aggregate",
                    "id" to id,
                    "replayedVersion" to last?.get("version")?.asInt(),
                    "replayed" to replayed?.toString()?.take(MAX_TEXT),
                    "snapshot" to snapshot.toString().take(MAX_TEXT),
                ),
            )
        }
    }

    /** The domain events of [commits], in order: the system events (schedules) are checked apart. */
    private fun names(commits: List<SoakDatabase.Commit>): List<String> =
        commits.flatMap { commit -> commit.events.filterNot { it.system }.map { it.name } }

    /** The keys of the schedules [commits] set and did not cancel (`wow.schedule.ScheduleSet`, `wow.schedule.ScheduleCancelled`). */
    private fun pendingSchedules(commits: List<SoakDatabase.Commit>): List<String> {
        val last = LinkedHashMap<String, String>()
        commits.flatMap { it.events }.filter { it.system }.forEach { event ->
            event.payload["key"]?.asString()?.let { key -> last[key] = event.name }
        }
        return last.filterValues { it == "ScheduleSet" }.keys.toList()
    }

    private companion object {
        const val MAX_TEXT = 2000
        const val TRACE_PAGE = 1000
        const val OK = 200
    }
}

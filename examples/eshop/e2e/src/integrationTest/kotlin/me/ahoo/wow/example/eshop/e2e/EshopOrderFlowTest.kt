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
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.kafka.ConfluentKafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import java.time.Duration
import kotlin.time.toKotlinDuration
import me.ahoo.wow.test.server.eventually as eventuallyWithin

/**
 * The basket, ordering and inventory services end to end (work packages E.2 to E.4), each in a JVM of its own as its
 * `application.yaml` configures it with the `postgres` and `kafka` profiles, each on a PostgreSQL database of its own,
 * talking over Kafka:
 *
 * - **Checkout.** The basket's checkout saga calls the ordering's command gateway with `eshop-ordering.order.SubmitOrder`
 *   synchronously (decision D193), on the ordering's internal port, naming the basket service, for the buyer.
 * - **Stock.** The ordering's order-process saga sends `eshop-inventory.stock.ReserveStock` to
 *   `wow.eshop-inventory.commands`; the inventory sends the receipt of each reservation it commits to
 *   `wow.eshop-ordering.receipts`, and the saga's `@OnCommitted` confirms the order's product (decision D192).
 * - **Rejection.** A reservation the inventory rejects comes back as a receipt on `wow.eshop-ordering.receipts`, and the
 *   saga's `@OnRejected` cancels the order; the cancelled order releases the other reservations.
 * - **Grace period.** An order whose stock is confirmed cancels itself, by a scheduled command, when it is not paid in
 *   time.
 *
 * The payment service is not here, so the test pays the order itself, and an order it does not pay waits out its
 * grace period; `EshopPaymentFlowTest` runs the payment service.
 *
 * The services do not share the test's class path, as `EshopSharedJvmTest`'s do: each JVM reads its own server's
 * `application.yaml`, as a deployment does, where one class path would give them one.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EshopOrderFlowTest {
    private val kafka = ConfluentKafkaContainer("confluentinc/cp-kafka:7.4.0").also { it.start() }
    private val postgres = PostgreSQLContainer(
        "postgres:17-alpine"
    ).withDatabaseName(BASKET_DATABASE).also { it.start() }

    init {
        listOf(ORDERING_DATABASE, INVENTORY_DATABASE).forEach { database ->
            postgres.execInContainer(
                "psql",
                "-U",
                postgres.username,
                "-d",
                BASKET_DATABASE,
                "-c",
                "CREATE DATABASE $database"
            )
                .exitCode.assert().isEqualTo(0)
        }
        // The node does not create topics; each command topic has as many partitions as its context's log, and each
        // published stream's at least as many (#6783).
        Admin.create(
            mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)
        ).use { admin ->
            admin.createTopics(
                listOf(
                    NewTopic("wow.eshop-ordering.commands", PARTITIONS, 1),
                    NewTopic("wow.eshop-inventory.commands", PARTITIONS, 1),
                    NewTopic("wow.eshop-basket.receipts", PARTITIONS, 1),
                    NewTopic("wow.eshop-ordering.receipts", PARTITIONS, 1),
                    NewTopic("wow.eshop-basket.basket.state", PARTITIONS, 1),
                    NewTopic("wow.eshop-ordering.order.state", PARTITIONS, 1),
                    NewTopic("wow.eshop-inventory.stock.state", PARTITIONS, 1),
                ),
            ).all().get()
        }
    }

    private val basketInternalPort = EshopStack.freeLoopbackPort()
    private val inventory = EshopService.start(
        "inventory",
        INVENTORY_MAIN,
        arguments(INVENTORY_DATABASE) + EshopStack.signalBasket(basketInternalPort),
    )
    private val ordering = EshopService.start(
        "ordering",
        ORDERING_MAIN,
        arguments(ORDERING_DATABASE) + listOf(
            "--eshop.ordering.payment-grace-period=${GRACE.toMillis()}ms",
            "--wow.timers.poll-interval=200ms",
            EshopStack.signalBasket(basketInternalPort),
        ),
    )
    private val basket = EshopService.start(
        "basket",
        BASKET_MAIN,
        arguments(BASKET_DATABASE) + EshopStack.callOrdering(ordering.internalPort),
        internalPort = basketInternalPort,
    )

    @AfterAll
    fun close() {
        listOf(basket, ordering, inventory).forEach { it.close() }
        postgres.stop()
        kafka.stop()
    }

    private fun arguments(database: String): List<String> = backendArguments(postgres, kafka, database, PARTITIONS)

    @Test
    fun `a checkout should become an order, reserved, paid, shipped and taken out of stock`() {
        receive("mug", 10)
        receive("cap", 5)
        addItem("alice", "mug", MUG_PRICE, 2)
        addItem("alice", "cap", CAP_PRICE, 1)

        // The wait follows the checkout into the ordering context: it answers once the order is committed there.
        val checkedOut = checkout("alice")
        checkedOut["status"].asString().assert().describedAs(checkedOut.toString()).isEqualTo("succeeded")
        checkedOut["hop"]["context"].asString().assert().isEqualTo("eshop-ordering")
        checkedOut["hop"]["stage"].asString().assert().isEqualTo("committed")
        // The ordering numbered the order: the number is the order's id.
        val number = checkedOut["ref"]["id"].asString()
        number.assert().matches(ORDER_NUMBER.toPattern())
        basketItems("alice").assert().isEmpty()

        eventually("$number confirmed") { orderStatus(number) == "STOCK_CONFIRMED" }
        // The order belongs to its buyer (decision D189): the checkout saga's call carried the basket's scope.
        val view = json.readTree(ordering.get("/eshop-ordering/order/$number/state", buyer("alice")).body)
        view["ownerId"].asString().assert().isEqualTo("alice")
        // Another buyer does not see it: not found, as an order that does not exist (decision D254 ④).
        val hidden = ordering.get("/eshop-ordering/order/$number/state", buyer("bob"))
        hidden.status.assert().isEqualTo(NOT_FOUND)
        json.readTree(hidden.body)["code"].asString().assert().isEqualTo("wow.aggregate.not-found")
        stock("mug")["reservations"][number].asInt().assert().isEqualTo(2)
        stock("cap")["reservations"][number].asInt().assert().isEqualTo(1)

        val paid = pay(number, "29.00")
        paid.status.assert().describedAs(paid.body).isEqualTo(OK)
        ordering.post("/eshop-ordering/order/$number/ship-order", "{}", EshopStack.EMPLOYEE)
            .status.assert().isEqualTo(OK)
        orderStatus(number).assert().isEqualTo("SHIPPED")

        eventually("the reservations of $number committed") {
            stock("mug")["reservations"][number] == null && stock("cap")["reservations"][number] == null
        }
        stock("mug")["onHand"].asInt().assert().isEqualTo(8)
        stock("cap")["onHand"].asInt().assert().isEqualTo(4)
        // Long past its grace period, the paid order is still shipped: paying it cancelled the scheduled cancellation.
        Thread.sleep(GRACE.plusSeconds(2).toMillis())
        orderStatus(number).assert().isEqualTo("SHIPPED")
    }

    @Test
    fun `a stock too short should cancel the order through the receipt and release its other reservations`() {
        receive("pen", 1)
        receive("pad", 10)
        addItem("bob", "pad", PAD_PRICE, 1)
        addItem("bob", "pen", PEN_PRICE, 3)
        val number = orderOf("bob")

        eventually("$number cancelled") { orderStatus(number) == "CANCELLED" }
        order(number)["cancelReason"].asString().assert().contains("pen").contains("are available")
        // Whether the pad was reserved before the cancellation or not, the order holds none of it in the end.
        eventually("the pad of $number released") { stock("pad")["reservations"][number] == null }
        stock("pad")["available"].asInt().assert().isEqualTo(10)
        stock("pen")["available"].asInt().assert().isEqualTo(1)
    }

    @Test
    fun `an order not paid within its grace period should cancel itself and release its stock`() {
        receive("hat", 4)
        addItem("carol", "hat", HAT_PRICE, 2)
        val number = orderOf("carol")
        eventually("$number confirmed") { orderStatus(number) == "STOCK_CONFIRMED" }
        stock("hat")["available"].asInt().assert().isEqualTo(2)

        eventually("$number cancelled for want of payment") { orderStatus(number) == "CANCELLED" }
        order(number)["cancelReason"].asString().assert().contains("payment grace period")
        eventually("the hats of $number released") { stock("hat")["available"].asInt() == 4 }
        val late = pay(number, "30.00")
        late.status.assert().isEqualTo(CONFLICT)
        json.readTree(late.body)["code"].asString().assert().isEqualTo("eshop-ordering.order.wrong-status")
    }

    private fun receive(product: String, quantity: Int) {
        val received = inventory.post("/eshop-inventory/stock/$product/receive-stock", """{"quantity":$quantity}""")
        received.status.assert().describedAs(received.body).isEqualTo(OK)
    }

    private fun addItem(buyer: String, product: String, price: String, quantity: Int) {
        val added = basket.post(
            "/eshop-basket/basket/add-basket-item",
            """{"productId":"$product","unitPrice":$price,"quantity":$quantity}""",
            buyer(buyer),
        )
        added.status.assert().describedAs(added.body).isEqualTo(OK)
    }

    /**
     * Checks [buyer]'s basket out, waiting for the order's commit in the ordering context: the answer is that commit's
     * result, which names the order by its number.
     */
    private fun checkout(buyer: String): JsonNode {
        val checkedOut = basket.post(
            "/eshop-basket/basket/checkout-basket",
            "{}",
            mapOf(WAIT to CHECKOUT_CHAIN, WAIT_TIMEOUT to "30s") + buyer(buyer),
        )
        checkedOut.status.assert().describedAs(checkedOut.body).isEqualTo(OK)
        return json.readTree(checkedOut.body)
    }

    /** Checks [buyer]'s basket out, and answers the number of the order it placed. */
    private fun orderOf(buyer: String): String = checkout(buyer)["ref"]["id"].asString()

    /** The headers of the buyer [id]: the user, and the owner of what it creates. */
    private fun buyer(id: String): Map<String, String> = mapOf(USER to id, OWNER to id)

    private fun pay(order: String, amount: String): Answer = ordering.post(
        "/eshop-ordering/order/$order/pay-order",
        """{"paymentId":"payment-$order","amount":$amount}""",
        EshopStack.EMPLOYEE,
    )

    /** The state of the aggregate [id], or null while it has none. */
    private fun EshopService.state(path: String, headers: Map<String, String> = EshopStack.EMPLOYEE): JsonNode? {
        val answer = get(path, headers)
        if (answer.status == NOT_FOUND) return null
        check(answer.status == OK) { "GET $path answered ${answer.status}: ${answer.body}" }
        return json.readTree(answer.body)["state"]
    }

    private fun basketItems(buyer: String): List<JsonNode> =
        checkNotNull(basket.state("/eshop-basket/basket/$buyer/state", buyer(buyer)))["items"].values().toList()

    private fun order(id: String): JsonNode = checkNotNull(ordering.state("/eshop-ordering/order/$id/state")) {
        "No order $id."
    }

    private fun orderStatus(id: String): String? = ordering.state(
        "/eshop-ordering/order/$id/state"
    )?.get("status")?.asString()

    private fun stock(product: String): JsonNode =
        checkNotNull(inventory.state("/eshop-inventory/stock/$product/state")) { "No stock of $product." }

    /** Waits for [condition], with the services' output on a failure. */
    private fun eventually(what: String, condition: () -> Boolean) = eventuallyWithin(
        what,
        DEADLINE.toKotlinDuration(),
        POLL.toKotlinDuration(),
        detail = {
            "\n--- basket ---\n${basket.output().takeLast(TAIL)}" +
                "\n--- ordering ---\n${ordering.output().takeLast(TAIL)}" +
                "\n--- inventory ---\n${inventory.output().takeLast(TAIL)}"
        },
    ) { condition() }

    private companion object {
        const val OK = 200
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val USER = "Wow-User"
        const val OWNER = "Wow-Owner"
        const val TAIL = 4_000
        const val WAIT = "Wow-Wait"
        const val WAIT_TIMEOUT = "Wow-Wait-Timeout"
        const val BASKET_MAIN = "me.ahoo.wow.example.eshop.basket.server.BasketServerKt"
        const val ORDERING_MAIN = "me.ahoo.wow.example.eshop.ordering.server.OrderingServerKt"
        const val INVENTORY_MAIN = "me.ahoo.wow.example.eshop.inventory.server.InventoryServerKt"
        const val CHECKOUT_CHAIN = "committed > handled(eshop-basket/BasketCheckoutSaga.onBasketCheckedOut) > committed(eshop-ordering)"
        const val PARTITIONS = 4
        const val BASKET_DATABASE = "eshop_basket"
        const val ORDERING_DATABASE = "eshop_ordering"
        const val INVENTORY_DATABASE = "eshop_inventory"
        const val MUG_PRICE = "8.50"
        const val CAP_PRICE = "12.00"
        const val PEN_PRICE = "2.00"
        const val PAD_PRICE = "4.00"
        const val HAT_PRICE = "15.00"
        val GRACE: Duration = Duration.ofSeconds(8)
        val DEADLINE: Duration = Duration.ofSeconds(60)
        val POLL: Duration = Duration.ofMillis(100)
    }
}

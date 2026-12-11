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

package me.ahoo.wow.http.caller

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/** The commands a service may call on the internal port (decision D226, review A3-2). */
class CallPermitsTest {
    private val basket = Caller(subject = "service:basket-service", service = true)
    private val principal = Caller(subject = "basket-principal", service = true)

    private fun CallPermits.allows(caller: Caller, command: String): Boolean =
        refusal(caller, "shop", "cart", command) == null

    @Test
    fun `a service without commands calls the domain commands alone`() {
        val permits = CallPermits(emptyMap())
        permits.allows(basket, "AddItem").assert().isTrue()
        listOf(
            Lifecycle.DELETE_AGGREGATE,
            Lifecycle.RESTORE_AGGREGATE,
            Lifecycle.TRANSFER_OWNER,
            Lifecycle.TRANSFER_SPACE,
            SnapshotRebuilds.REBUILD_SNAPSHOT,
            ScheduleJobs.ENABLE_JOB,
            ScheduleJobs.DISABLE_JOB,
        ).forEach { permits.allows(basket, it).assert().describedAs(it).isFalse() }
        permits.refusal(basket, "shop", "cart", Lifecycle.DELETE_AGGREGATE)!!.assert()
            .contains("shop.cart.wow.lifecycle.DeleteAggregate")
            .contains("wow.callers.basket-service.commands")
    }

    @Test
    fun `a system command is opened by an entry naming the system namespace alone`() {
        CallPermits(mapOf("basket-service" to listOf("*", "shop.*"))).allows(basket, Lifecycle.DELETE_AGGREGATE)
            .assert().isFalse()
        val exact = CallPermits(mapOf("basket-service" to listOf("wow.lifecycle.DeleteAggregate")))
        exact.allows(basket, Lifecycle.DELETE_AGGREGATE).assert().isTrue()
        exact.allows(basket, Lifecycle.RESTORE_AGGREGATE).assert().isFalse()
        exact.allows(basket, "AddItem").assert().isTrue()
        val all = CallPermits(mapOf("basket-service" to listOf(" wow.lifecycle.* ")))
        all.allows(basket, Lifecycle.TRANSFER_OWNER).assert().isTrue()
        all.allows(basket, SnapshotRebuilds.REBUILD_SNAPSHOT).assert().isFalse()
        val qualified = CallPermits(mapOf("basket-service" to listOf("shop.cart.wow.lifecycle.TransferSpace")))
        qualified.allows(basket, Lifecycle.TRANSFER_SPACE).assert().isTrue()
        qualified.refusal(basket, "shop", "order", Lifecycle.TRANSFER_SPACE).assert().isNotNull()
        val namespace = CallPermits(mapOf("basket-service" to listOf("*.wow.*")))
        namespace.allows(basket, ScheduleJobs.ENABLE_JOB).assert().isTrue()
    }

    @Test
    fun `a domain entry narrows the domain commands to those listed`() {
        val permits = CallPermits(mapOf("basket-service" to listOf("Checkout", "shop.cart.Open*")))
        permits.allows(basket, "Checkout").assert().isTrue()
        permits.allows(basket, "OpenCart").assert().isTrue()
        permits.allows(basket, "AddItem").assert().isFalse()
        permits.refusal(basket, "shop", "order", "OpenOrder").assert().isNotNull()
        permits.allows(basket, Lifecycle.DELETE_AGGREGATE).assert().isFalse()
        // Another service is not narrowed by this one's list.
        permits.allows(Caller(subject = "service:ordering-service", service = true), "AddItem").assert().isTrue()
    }

    @Test
    fun `a CoSec service principal is named by its id`() {
        val permits = CallPermits(mapOf("basket-principal" to listOf("wow.lifecycle.DeleteAggregate", "AddItem")))
        permits.allows(principal, Lifecycle.DELETE_AGGREGATE).assert().isTrue()
        permits.allows(principal, "Checkout").assert().isFalse()
        CallPermits.serviceOf(basket).assert().isEqualTo("basket-service")
        CallPermits.serviceOf(principal).assert().isEqualTo("basket-principal")
    }

    private fun service(name: String) = Caller(subject = "service:$name", service = true)

    /** The WARN lines [CallPermits] logs while [block] runs. */
    private fun warnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(CallPermits::class.java.name) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            block()
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    /**
     * Spring's binding compares an entry's name by its letters, in any case, and its digits, and an environment
     * variable writes no dash or dot: `WOW_CALLERS_BASKETSERVICE_COMMANDS_0` gives the entry `basketservice`, and
     * `basket-service`, with no entry of its own, would call every domain command (#7515).
     */
    @Test
    fun `a service without an entry, whose name has one as Spring's binding compares names, is refused every call`() {
        val permits = CallPermits(
            mapOf("basketservice" to listOf("Checkout", "wow.lifecycle.DeleteAggregate")),
            mapOf("basketservice" to listOf("shop.cart.snapshot")),
        )
        val warned = warnings {
            permits.refusal(basket, "shop", "cart", "AddItem").assert().isNotNull()
                .contains("Service basket-service may not call shop.cart.AddItem", "basketservice")
                .contains("wow.callers.basket-service")
            permits.refusal(basket, "shop", "cart", "Checkout").assert().isNotNull()
            // A system command the other entry lists is refused as the rest, saying why.
            permits.refusal(basket, "shop", "cart", Lifecycle.DELETE_AGGREGATE).assert().isNotNull()
                .contains("basketservice")
            permits.readRefusal(basket, "shop.cart.snapshot").assert().isNotNull()
                .contains("Service basket-service may not read shop.cart.snapshot", "basketservice")
        }
        warned.assert().hasSize(1)
        warned.single().assert().contains("basket-service", "basketservice", "Until then")
        // Each spelling a file or a variable gives, either way round.
        listOf(
            "Basket-Service",
            "basketService",
            "basket_service",
            "basket.service",
            "BASKET-SERVICE"
        ).forEach { name ->
            permits.allows(service(name), "AddItem").assert().describedAs(name).isFalse()
        }
        CallPermits(mapOf("basket-service" to listOf("Checkout"))).allows(service("basketservice"), "AddItem")
            .assert().isFalse()
        // A name with a dot is written in brackets.
        permits.refusal(service("basket.service"), "shop", "cart", "AddItem").assert().isNotNull()
            .contains("wow.callers.[basket.service]")
        // A service so named takes its entry; a service whose name differs otherwise is not narrowed.
        permits.allows(service("basketservice"), "Checkout").assert().isTrue()
        permits.allows(service("ordering-service"), "AddItem").assert().isTrue()
        permits.allows(service("basket-services"), "AddItem").assert().isTrue()
    }

    @Test
    fun `an entry of reads alone is an entry, the other spelling's and the service's own`() {
        CallPermits(emptyMap(), mapOf("basketservice" to listOf("shop.cart.snapshot"))).allows(basket, "AddItem")
            .assert().isFalse()
        val own = CallPermits(
            mapOf("basketservice" to listOf("Checkout")),
            mapOf("basket-service" to listOf("shop.cart.snapshot")),
        )
        own.allows(basket, "AddItem").assert().isTrue()
        own.readRefusal(basket, "shop.cart.snapshot").assert().isNull()
        own.readRefusal(basket, "shop.cart.events").assert().isNotNull()
    }

    @Test
    fun `a service with an entry of its own takes its own, an empty one included, as two services really named so do`() {
        val both = CallPermits(mapOf("basketservice" to listOf("Checkout"), "basket-service" to listOf("AddItem")))
        both.allows(basket, "AddItem").assert().isTrue()
        both.allows(basket, "Checkout").assert().isFalse()
        both.allows(service("basketservice"), "Checkout").assert().isTrue()
        both.allows(service("basketservice"), "AddItem").assert().isFalse()
        val empty = CallPermits(mapOf("basketservice" to listOf("Checkout"), "basket-service" to emptyList()))
        empty.allows(basket, "AddItem").assert().isTrue()
        empty.readRefusal(basket, "shop.cart.snapshot").assert().isNull()
    }

    @Test
    fun `the refusal names every entry so spelt, and each is warned of once, whatever names call`() {
        val permits = CallPermits(mapOf("basketservice" to listOf("Checkout"), "Basket_Service" to listOf("AddItem")))
        val warned = warnings {
            listOf("basket-service", "basket.service", "Basket-Service", "basket-service").forEach { name ->
                permits.refusal(service(name), "shop", "cart", "AddItem").assert().describedAs(name).isNotNull()
                    .contains("basketservice", "Basket_Service")
            }
        }
        warned.assert().hasSize(1)
    }

    @Test
    fun `an entry that lists nothing is no misspelt allow-list`() {
        // WOW_CALLERS_BASKETSERVICE_COMMANDS= restricts no one: basket-service is not shut out by it.
        val empty = CallPermits(mapOf("basketservice" to emptyList()), mapOf("basketservice" to emptyList()))
        warnings {
            empty.allows(basket, "AddItem").assert().isTrue()
            empty.readRefusal(basket, "shop.cart.snapshot").assert().isNull()
        }.assert().isEmpty()
        // An entry that lists reads alone does, or a system command alone; the refusal names the entries that list
        // something.
        CallPermits(mapOf("basketservice" to emptyList()), mapOf("basketservice" to listOf("shop.cart.events")))
            .allows(basket, "AddItem").assert().isFalse()
        CallPermits(mapOf("basketservice" to listOf(Lifecycle.DELETE_AGGREGATE))).allows(basket, "AddItem")
            .assert().isFalse()
        CallPermits(mapOf("basketservice" to emptyList(), "Basket_Service" to listOf("Checkout")))
            .refusal(basket, "shop", "cart", "AddItem").assert().isNotNull()
            .contains("Basket_Service").doesNotContain("basketservice")
    }

    @Test
    fun `a service with commands of its own keeps its reads open beside an entry so spelt that lists reads`() {
        val permits = CallPermits(
            mapOf("basket-service" to listOf("AddItem")),
            mapOf("basketservice" to listOf("shop.cart.events")),
        )
        permits.allows(basket, "AddItem").assert().isTrue()
        permits.readRefusal(basket, "shop.cart.snapshot").assert().isNull()
    }

    @Test
    fun `each group of entries so spelt is warned of once`() {
        val permits = CallPermits(mapOf("basketservice" to listOf("Checkout"), "orderingservice" to listOf("Pay")))
        warnings {
            repeat(2) {
                permits.allows(basket, "AddItem").assert().isFalse()
                permits.allows(service("ordering-service"), "AddItem").assert().isFalse()
            }
        }.assert().hasSize(2)
    }

    @Test
    fun `a caller that names no service is not refused for an entry's spelling`() {
        val permits = CallPermits(mapOf("basketservice" to listOf("Checkout")), mapOf("basketservice" to listOf("x.y")))
        permits.allows(Caller.ANONYMOUS, "AddItem").assert().isTrue()
        permits.readRefusal(Caller.ANONYMOUS, "shop.cart.snapshot").assert().isNull()
        permits.refusal(Caller.ANONYMOUS, "shop", "cart", Lifecycle.DELETE_AGGREGATE).assert().isNotNull()
            .contains("wow.callers.<service>.commands")
    }

    @Test
    fun `a startup warning names entries that share one binding form, and leaves each as a service of its own`() {
        val emptyAndListed = warnings {
            val permits = CallPermits(
                mapOf("ordering-service" to emptyList(), "orderingservice" to listOf("Checkout")),
            )
            permits.allows(service("ordering-service"), "AddItem").assert().isTrue()
            permits.allows(service("orderingservice"), "Checkout").assert().isTrue()
            permits.allows(service("orderingservice"), "AddItem").assert().isFalse()
        }
        emptyAndListed.assert().hasSize(1)
        emptyAndListed.single().assert()
            .contains("[ordering-service, orderingservice]", "service of its own", "unbracketed")

        val bothListed = warnings {
            val permits = CallPermits(
                mapOf("frontend" to listOf("Checkout"), "front-end" to listOf("AddItem")),
            )
            permits.allows(service("front-end"), "AddItem").assert().isTrue()
            permits.allows(service("front-end"), "Checkout").assert().isFalse()
            permits.allows(service("frontend"), "Checkout").assert().isTrue()
            permits.allows(service("frontend"), "AddItem").assert().isFalse()
        }
        bothListed.assert().hasSize(1)
        bothListed.single().assert()
            .contains("[front-end, frontend]", "service of its own", "unbracketed")

        val splitAcrossCommandsAndReads = warnings {
            CallPermits(
                mapOf("basket-service" to listOf("AddItem")),
                mapOf("basketservice" to listOf("shop.cart.events")),
            )
        }
        splitAcrossCommandsAndReads.assert().hasSize(1)
        splitAcrossCommandsAndReads.single().assert().contains("[basket-service, basketservice]")

        val twoGroups = warnings {
            CallPermits(
                mapOf(
                    "ordering-service" to emptyList(),
                    "orderingservice" to listOf("Checkout"),
                    "front-end" to listOf("AddItem"),
                    "frontend" to listOf("Checkout"),
                ),
            )
        }
        twoGroups.assert().hasSize(2)

        warnings {
            CallPermits(
                mapOf("ordering-service" to listOf("Checkout"), "billing-service" to listOf("Pay")),
                mapOf("ordering-service" to listOf("shop.order.snapshot")),
            )
        }.assert().isEmpty()
    }

    @Test
    fun `entries differing only by letter case share one binding form and warn at startup`() {
        val caseOnly = warnings {
            val permits = CallPermits(
                mapOf("Ordering-Service" to listOf("Checkout"), "ordering-service" to listOf("AddItem")),
            )
            permits.allows(service("Ordering-Service"), "Checkout").assert().isTrue()
            permits.allows(service("Ordering-Service"), "AddItem").assert().isFalse()
            permits.allows(service("ordering-service"), "AddItem").assert().isTrue()
            permits.allows(service("ordering-service"), "Checkout").assert().isFalse()
        }
        caseOnly.assert().hasSize(1)
        caseOnly.single().assert().contains("[Ordering-Service, ordering-service]")
    }

    @Test
    fun `a blank entry is refused`() {
        assertThrownBy<IllegalArgumentException> { CallPermits(mapOf("basket-service" to listOf(" "))) }
    }
}

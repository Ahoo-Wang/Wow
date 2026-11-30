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

    /**
     * An environment variable cannot write a dash or a dot: `WOW_CALLERS_BASKETSERVICE_COMMANDS_0` gives the entry
     * `basketservice`, and `basket-service`, with no entry of its own, would call every domain command (#7515).
     */
    @Test
    fun `a service without an entry, whose name without its dashes or dots has one, is refused every call`() {
        val permits = CallPermits(
            mapOf("basketservice" to listOf("Checkout")),
            mapOf("basketservice" to listOf("shop.cart.snapshot")),
        )
        val logger = LoggerFactory.getLogger(CallPermits::class.java.name) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            permits.refusal(basket, "shop", "cart", "AddItem").assert().isNotNull()
                .contains("basket-service", "basketservice", "wow.callers.basket-service")
            permits.refusal(basket, "shop", "cart", "Checkout").assert().isNotNull()
            permits.readRefusal(basket, "shop.cart.snapshot").assert().isNotNull()
                .contains("basket-service", "basketservice")
        } finally {
            logger.detachAppender(lines)
        }
        lines.list.filter { it.level == Level.WARN && it.formattedMessage.contains("basketservice") }
            .assert().hasSize(1)
        // A service so named takes its entry; a service with an entry of its own beside it takes its own, as two
        // services really named so do; a service whose name differs otherwise is not narrowed.
        permits.allows(Caller(subject = "service:basketservice", service = true), "Checkout").assert().isTrue()
        val both = CallPermits(mapOf("basketservice" to listOf("Checkout"), "basket-service" to listOf("AddItem")))
        both.allows(basket, "AddItem").assert().isTrue()
        both.allows(basket, "Checkout").assert().isFalse()
        permits.allows(Caller(subject = "service:ordering-service", service = true), "AddItem").assert().isTrue()
        // A dot is lost as a dash is.
        CallPermits(mapOf("shopbasket" to listOf("Checkout")))
            .allows(Caller(subject = "service:shop.basket", service = true), "AddItem").assert().isFalse()
    }

    @Test
    fun `a blank entry is refused`() {
        assertThrownBy<IllegalArgumentException> { CallPermits(mapOf("basket-service" to listOf(" "))) }
    }
}

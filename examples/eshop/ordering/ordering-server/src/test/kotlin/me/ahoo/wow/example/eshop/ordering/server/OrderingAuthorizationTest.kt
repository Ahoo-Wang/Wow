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

package me.ahoo.wow.example.eshop.ordering.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.example.eshop.ordering.api.order.AwaitStockValidation
import me.ahoo.wow.example.eshop.ordering.api.order.ConfirmOrderStock
import me.ahoo.wow.example.eshop.ordering.api.order.PayOrder
import me.ahoo.wow.example.eshop.ordering.api.order.ShipOrder
import me.ahoo.wow.example.eshop.ordering.api.order.SubmitOrder
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.junit.jupiter.api.Test

/** The ordering's authorizer: who ships an order, and who sends Wow's operational commands. */
class OrderingAuthorizationTest {
    /** The service's authorizers as its node asks them: the operational one, then the domain one. */
    private fun authorizer(development: DevelopmentMode): CommandAuthorizer = OrderingAuthorization().run {
        CommandAuthorizer.allOf(listOf(orderingOperators(), orderingAuthorizer(development)))
    }
    private val type = AggregateType("eshop-ordering", "order")

    /**
     * The callers of the tenant `acme`: a buyer acts in its own scope, the others in the tenant's; the guest is signed
     * in, with no owner and not tenant-level.
     */
    private val callers: Map<String, Caller> = mapOf(
        "buyer" to Caller.owner("alice", "acme"),
        "employee" to Caller.of("acme", subject = "emma", tenantLevel = true),
        "guest" to Caller.of("acme", subject = "gina"),
        "service" to Caller.ofService("eshop-basket", "acme"),
        "anonymous" to Caller.of("acme"),
    )

    /** The commands, by a short name: the domain's, an aggregate's lifecycle and schedule, and the operational ones. */
    private val commands: Map<String, CommandType> = mapOf(
        "submit" to CommandType.of("eshop-ordering.order.SubmitOrder", SubmitOrder::class.java),
        "await-stock-validation" to
            CommandType.of("eshop-ordering.order.AwaitStockValidation", AwaitStockValidation::class.java),
        "confirm-order-stock" to
            CommandType.of("eshop-ordering.order.ConfirmOrderStock", ConfirmOrderStock::class.java),
        "pay" to CommandType.of("eshop-ordering.order.PayOrder", PayOrder::class.java),
        "ship" to CommandType.of("eshop-ordering.order.ShipOrder", ShipOrder::class.java),
        "transfer-owner" to CommandType.of(Lifecycle.TRANSFER_OWNER, TransferOwner::class.java),
        "set-schedule" to CommandType.of(Schedules.SET_SCHEDULE, SetSchedule::class.java),
        "enable-job" to CommandType.of(ScheduleJobs.ENABLE_JOB, EnableJob::class.java),
        "rebuild" to CommandType.of(SnapshotRebuilds.REBUILD_SNAPSHOT, RebuildSnapshot::class.java),
        "ledger-retry" to CommandType.of(Ledger.RETRY_PARKED, RetryParked::class.java),
        "ledger-skip" to CommandType.of(Ledger.SKIP_PARKED, SkipParked::class.java),
        "ledger-read" to CommandType.of(Ledger.READ, Any::class.java),
    )

    /** Who is allowed each command: every caller acting in its own scope, on an aggregate of its tenant. */
    private fun allowed(development: DevelopmentMode = DEVELOPMENT): Map<String, Set<String>> {
        val authorizer = authorizer(development)
        return commands.mapValues { (_, command) ->
            callers.filter { (_, caller) ->
                val action = CommandAction.of(command, type.ref("acme", "a-1"), caller.scope, Creation.NONE)
                runBlocking { authorizer.authorize(caller, action) } is Authorization.Allowed
            }.keys
        }
    }

    @Test
    fun `a buyer is refused the operational commands and keeps its own aggregate's, the rest as before`() {
        allowed().assert().isEqualTo(
            mapOf(
                "submit" to setOf("buyer", "employee", "guest", "service", "anonymous"),
                "await-stock-validation" to setOf("employee", "service", "anonymous"),
                "confirm-order-stock" to setOf("employee", "service", "anonymous"),
                "pay" to setOf("employee", "service", "anonymous"),
                "ship" to setOf("employee", "service", "anonymous"),
                "transfer-owner" to setOf("buyer", "employee", "guest", "service", "anonymous"),
                "set-schedule" to setOf("buyer", "employee", "guest", "service", "anonymous"),
                "enable-job" to setOf("employee", "service"),
                "rebuild" to setOf("employee", "service"),
                "ledger-retry" to setOf("employee", "service"),
                "ledger-skip" to setOf("employee", "service"),
                "ledger-read" to setOf("employee", "service"),
            ),
        )
    }

    /** Behind CoSec, say: a request no credential proved is no caller, and one that reaches the service changes nothing. */
    @Test
    fun `outside development an anonymous caller is refused every command, and everyone else as in development`() {
        allowed(DevelopmentMode(reason = null)).assert().isEqualTo(allowed().mapValues { it.value - "anonymous" })
    }

    private companion object {
        val DEVELOPMENT = DevelopmentMode("the profile dev", listOf("dev"))
    }
}

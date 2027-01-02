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

package me.ahoo.wow.example.eshop.payment.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.example.eshop.payment.api.payment.RecordChargeback
import me.ahoo.wow.example.eshop.payment.api.payment.RefundPayment
import me.ahoo.wow.example.eshop.payment.api.payment.RequestPayment
import me.ahoo.wow.example.eshop.payment.domain.payment.ChargebackNotified
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.junit.jupiter.api.Test

/** The payment service's authorizer: who requests, refunds, posts chargebacks, or runs operational commands. */
class PaymentAuthorizationTest {
    private fun authorizer(development: DevelopmentMode): CommandAuthorizer = PaymentAuthorization().run {
        CommandAuthorizer.allOf(listOf(paymentOperators(), paymentAuthorizer(development)))
    }
    private val type = AggregateType("eshop-payment", "payment")

    /** The callers of the tenant `acme`; the guest is signed in, with no owner and not tenant-level. */
    private val callers: Map<String, Caller> = mapOf(
        "buyer" to Caller.owner("alice", "acme"),
        "employee" to Caller.of("acme", subject = "emma", tenantLevel = true),
        "guest" to Caller.of("acme", subject = "gina"),
        "gateway" to Caller.of(
            "acme",
            subject = "acme-pay",
            roles = listOf(PaymentAuthorization.PAYMENT_GATEWAY),
            tenantLevel = true,
        ),
        "vouched-gateway" to Caller.of(
            "acme",
            subject = "acme-pay",
            roles = null,
            tenantLevel = true,
        ),
        "service" to Caller.ofService("eshop-ordering", "acme"),
        "anonymous" to Caller.of("acme"),
    )

    private val commands: Map<String, CommandType> = mapOf(
        "request" to CommandType.of("eshop-payment.payment.RequestPayment", RequestPayment::class.java),
        "refund" to CommandType.of("eshop-payment.payment.RefundPayment", RefundPayment::class.java),
        "chargeback" to CommandType.of("eshop-payment.payment.ChargebackNotified", ChargebackNotified::class.java),
        "record-chargeback" to
            CommandType.of("eshop-payment.payment.RecordChargeback", RecordChargeback::class.java),
        "delete" to CommandType.of(Lifecycle.DELETE_AGGREGATE, DeleteAggregate::class.java),
        "set-schedule" to CommandType.of(Schedules.SET_SCHEDULE, SetSchedule::class.java),
        "enable-job" to CommandType.of(ScheduleJobs.ENABLE_JOB, EnableJob::class.java),
        "rebuild" to CommandType.of(SnapshotRebuilds.REBUILD_SNAPSHOT, RebuildSnapshot::class.java),
        "ledger-retry" to CommandType.of(Ledger.RETRY_PARKED, RetryParked::class.java),
        "ledger-skip" to CommandType.of(Ledger.SKIP_PARKED, SkipParked::class.java),
        "ledger-read" to CommandType.of(Ledger.READ, Any::class.java),
    )

    private fun allowed(development: DevelopmentMode = DEVELOPMENT): Map<String, Set<String>> {
        val authorizer = authorizer(development)
        return commands.mapValues { (_, command) ->
            callers.filter { (_, caller) ->
                val action = CommandAction.of(command, type.ref("acme", "p-1"), caller.scope, Creation.NONE)
                runBlocking { authorizer.authorize(caller, action) } is Authorization.Allowed
            }.keys
        }
    }

    @Test
    fun `a buyer is refused payment requests, refunds, chargebacks, and operational commands`() {
        allowed().assert().isEqualTo(
            mapOf(
                "request" to setOf("employee", "service", "anonymous"),
                "refund" to setOf("employee", "service", "anonymous"),
                "chargeback" to setOf("gateway", "service", "anonymous"),
                "record-chargeback" to setOf("gateway", "service", "anonymous"),
                "delete" to setOf("employee", "service", "anonymous"),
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

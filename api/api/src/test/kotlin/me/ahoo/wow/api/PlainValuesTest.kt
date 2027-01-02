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

package me.ahoo.wow.api

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.ledger.ApplyParkedRetrySpec
import me.ahoo.wow.api.ledger.MarkParkedRecoverable
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.AggregateRestored
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.OwnerTransferred
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.SpaceTransferred
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobDisabled
import me.ahoo.wow.api.schedule.JobEnabled
import me.ahoo.wow.api.schedule.JobRescheduled
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.api.wire.ScopeHeader
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The frozen types users construct are plain classes (decision D227): built through their factories, they keep a
 * data class's equality, hash and string, and Wow's own copy replaces the fields it is given.
 */
class PlainValuesTest {
    private val ref = AggregateType("sales", "order").ref("tenant", "o-1")
    private val parked = AggregateType("payment", "payment").ref("tenant", "p-1")
    private val cron = ScheduleRule.Cron.of("0 0 3 * * *")

    @Test
    fun `the caller and the operator are values`() {
        val caller = Caller.of(
            tenantId = "tenant",
            scope = Scope(ownerId = "alice"),
            subject = "alice",
            roles = listOf("admin"),
        )
        valueSemantics({ Caller.of(tenantId = "tenant", subject = "alice") }, Caller.of(tenantId = "tenant"))
        caller.toString().assert().isEqualTo(
            "Caller(tenantId=tenant, scope=Scope(ownerId=alice, spaceId=null), subject=alice, crossScope=false, " +
                "attributes=[], service=false, tenantLevel=false, roles=1)",
        )
        // Its attributes by their names and roles by their count, never their values: equal by them still (#8118).
        val claimed = caller.copyWith(attributes = mapOf("email" to listOf("a@b.c")))
        claimed.toString().assert().contains("attributes=[email]", "roles=1")
            .doesNotContain("admin").doesNotContain("a@b.c")
        claimed.assert()
            .isNotEqualTo(claimed.copyWith(attributes = mapOf("email" to listOf())))
            .isNotEqualTo(claimed.copyWith(roles = listOf("auditor")))
            .isNotEqualTo(claimed.copyWith(roles = null))
        Caller.of().assert().isEqualTo(Caller.ANONYMOUS)
        caller.copyWith(tenantId = "other").tenantId.assert().isEqualTo("other")
        valueSemantics({ Operator.of("alice", "tenant") }, Operator.of("alice", "tenant", actedElsewhere = true))
    }

    @Test
    fun `the schedule and job rules and their commands and events are values`() {
        valueSemantics({ ScheduleRule.At.of(1L) }, ScheduleRule.At.of(2L))
        valueSemantics({ ScheduleRule.After.of(1L) }, ScheduleRule.After.of(2L))
        valueSemantics({ ScheduleRule.Cron.of("0 0 3 * * *") }, ScheduleRule.Cron.of("0 0 3 * * *", "Asia/Shanghai"))
        cron.misfire.assert().isEqualTo(Misfire.COALESCE)
        ScheduleRule.Cron.of(cron.expression, misfire = Misfire.CATCH_UP).misfire.assert().isEqualTo(Misfire.CATCH_UP)
        valueSemantics(
            { SetSchedule.of("pay", cron, "sales.order.Pay", commandOf()) },
            SetSchedule.of("pay", cron, "a.b.C", commandOf())
        )
        valueSemantics({ CancelSchedule.of("pay") }, CancelSchedule.of("ship"))
        valueSemantics(
            { ScheduleSet.of("pay", cron, ref, "sales.order.Pay", commandOf()) },
            ScheduleSet.of("ship", cron, ref, "sales.order.Pay", commandOf()),
        )
        valueSemantics({ ScheduleCancelled.of("pay") }, ScheduleCancelled.of("ship"))
        valueSemantics({ ScheduleContext.of("t", "pay", 1, 2) }, ScheduleContext.of("t", "pay", 2, 2, 1))
        valueSemantics({ JobRule.of() }, JobRule.of("0 0 4 * * *"))
        valueSemantics({ EnableJob.of("nightly") }, EnableJob.of("nightly", JobRule.of(timeZone = "UTC")))
        valueSemantics({ RescheduleJob.of() }, RescheduleJob.of(JobRule.of(misfire = Misfire.CATCH_UP)))
        valueSemantics({ JobEnabled.of("nightly", cron) }, JobEnabled.of("nightly", cron, JobRule.of(), 0))
        valueSemantics({ JobRescheduled.of(cron) }, JobRescheduled.of(cron, JobRule.of()))
        valueSemantics({ JobTicked.of("t", 2, 3, 1) }, JobTicked.of("t", 3, 3, 1))
        // A disable says whether it is held; one that does not is the host's (#7361).
        valueSemantics({ JobDisabled() }, JobDisabled(held = true))
        valueSemantics(
            { ScheduleTick.of("tenant", "nightly", 1, due = 9) },
            ScheduleTick.of("tenant", "nightly", 2, 3, 1, 0)
        )
        // A tick says its slot (from 1) and its due time, and skips no slot unless it says so.
        ScheduleTick.of("tenant", "nightly", 1, due = 9).skipped.assert().isEqualTo(0L)
        assertThrownBy<IllegalArgumentException> { ScheduleTick.of("tenant", "nightly", 0, due = 9) }
        assertThrownBy<IllegalArgumentException> { ScheduleTick.of("tenant", "nightly", 1, due = -1) }
        assertThrownBy<IllegalArgumentException> { ScheduleTick.of("tenant", "nightly", 1, skipped = -1, due = 9) }
    }

    @Test
    fun `the system commands and events, decisions and result parts are values`() {
        valueSemantics({ TransferOwner.of("alice") }, TransferOwner.of("bob"))
        valueSemantics({ TransferSpace.of("space") }, TransferSpace.of("other"))
        valueSemantics({ OwnerTransferred.of("alice") }, OwnerTransferred.of("bob"))
        valueSemantics({ SpaceTransferred.of("space") }, SpaceTransferred.of("other"))
        valueSemantics({ RetryParked.of("Saga.on", parked, "park-1") }, RetryParked.of("Saga.other", parked, "park-1"))
        RetryParked.of("Saga.on", parked, "park-1").assert().isNotEqualTo(RetryParked.of("Saga.on", parked, "park-2"))
        valueSemantics({ SkipParked.of("Saga.on", parked, "park-1") }, SkipParked.of("Saga.other", parked, "park-1"))
        valueSemantics(
            { MarkParkedRecoverable.of("Saga.on", parked, "park-1", Recoverable.RECOVERABLE) },
            MarkParkedRecoverable.of("Saga.on", parked, "park-1", Recoverable.UNRECOVERABLE),
        )
        valueSemantics(
            { ApplyParkedRetrySpec.of("Saga.on", parked, "park-1") },
            ApplyParkedRetrySpec.of("Saga.on", parked, "park-1", 3)
        )
        valueSemantics({ Decision.Events.of(listOf("placed")) }, Decision.Events.of(listOf("paid")))
        valueSemantics({ Decision.Rejected.of(Rejection.of("a", "b")) }, Decision.Rejected.of(Rejection.of("c", "d")))
        valueSemantics(
            { FunctionInfo.of(FunctionKind.COMMAND, "sales", "order", "Place") },
            FunctionInfo.of(FunctionKind.SAGA, "sales", "order", "Place"),
        )
        FunctionInfo.of(FunctionKind.COMMAND, "sales", "order", "Pay").name.assert().isEqualTo("Pay")
        valueSemantics({ Violation.of("items", "min", "too few") }, Violation.of("items", "max", "too many"))
    }

    private fun valueSemantics(make: () -> Any, other: Any) {
        val value = make()
        val same = make()
        (value == value).assert().isTrue()
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        (value == value.javaClass.simpleName).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(").isEqualTo(same.toString())
    }

    @Test
    fun `a system type without fields is equal to every other of its kind, and to nothing else`() {
        val kinds: List<() -> Any> = listOf(
            ::DeleteAggregate,
            ::RestoreAggregate,
            ::AggregateDeleted,
            ::AggregateRestored,
            ::DisableJob,
            ::TickJob,
        )
        kinds.forEach { make ->
            val one = make()
            one.assert().isEqualTo(one).isEqualTo(make()).isNotEqualTo(Any()).isNotEqualTo(null)
            one.hashCode().assert().isEqualTo(make().hashCode())
            one.toString().assert().isEqualTo(one.javaClass.simpleName)
        }
        kinds.map { it() }.toSet().assert().hasSize(kinds.size)
    }

    @Test
    fun `a query route's target is a value of its scope and the tenants it reads`() {
        val scope = TargetScope("t", Scope("u"))
        valueSemantics({ ScopeHeader.QueryTarget(scope, null) }, ScopeHeader.QueryTarget(scope, CrossTenant.ALL))
        val crossTenant = TargetScope(scope = Scope("u"))
        valueSemantics(
            { ScopeHeader.QueryTarget(crossTenant, CrossTenant.ALL) },
            ScopeHeader.QueryTarget(TargetScope(scope = Scope("v")), CrossTenant.ALL),
        )
    }
}

private fun commandOf(vararg fields: Pair<String, String>): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply { fields.forEach { (name, value) -> put(name, value) } }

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

package me.ahoo.wow.kernel

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

/**
 * `wow.schedule.CancelSchedule` on a deleted aggregate (#7508): it cancels a schedule the deleted aggregate still keeps
 * and changes nothing otherwise, while missing targets, wrong versions, unauthorized callers and other commands keep
 * their refusals.
 */
class CancelScheduleOnDeletedTest {
    private val type = AggregateType("test", "order")
    private val ref = type.ref("tenant", "o-1")
    private val log = InMemoryEventLog()
    private val codec = EventCodec(WowJson.mapper)
    private val kernel = Kernel(log, clock = { NOW })
    private val owner = Scope(ownerId = "alice", spaceId = "s-1")
    private var seq = 0

    data class Place(val note: String = "")
    data class DeleteWithCleanup(val key: String = "cleanup")
    data class ScheduleWhileDeleted(val key: String = "audit")
    data class Cleanup(val reason: String = "done")
    data class Placed(val note: String)
    data class Order(val id: String)

    private val model = aggregate<Order>("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            schedule("pay-timeout", ScheduleRule.At(NOW + 60_000), Cleanup("timeout"))
            Decision.events(Placed(body.note))
        }
        decide<DeleteWithCleanup> { _, body ->
            schedule(body.key, ScheduleRule.At(NOW + 120_000), Cleanup("after-delete"))
            Decision.events(AggregateDeleted())
        }
        decide<ScheduleWhileDeleted>(onDeleted = true) { _, body ->
            schedule(body.key, ScheduleRule.At(NOW + 180_000), Cleanup("on-deleted"))
            Decision.NoOp
        }
        decide<Cleanup>(onDeleted = true) { _, _ -> Decision.NoOp }
        evolve<Placed> { }
    }

    private fun nextCommand(
        body: Any,
        target: me.ahoo.wow.api.aggregate.AggregateRef = ref,
        scope: Scope = owner,
        expectedVersion: Int? = null,
    ): Command<*> {
        val id = "c-${++seq}"
        return Command(id, "r-$seq", target, body, scope = scope, expectedVersion = expectedVersion)
    }

    private suspend fun send(
        body: Any,
        target: me.ahoo.wow.api.aggregate.AggregateRef = ref,
        scope: Scope = owner,
        expectedVersion: Int? = null,
    ): CommandOutcome = kernel.execute(model, nextCommand(body, target, scope, expectedVersion))

    private fun EventStreamRecord.decoded(): List<Any> = events.map { codec.decode(model, it) }

    private fun commandOf(vararg entries: Pair<String, String>): ObjectNode =
        JsonNodeFactory.instance.objectNode().apply { entries.forEach { (k, v) -> put(k, v) } }

    @Test
    fun `CancelSchedule on a deleted aggregate with no schedule of that key is unchanged and appends nothing`(): Unit =
        runTest {
            send(Place())
            val deleted = send(DeleteAggregate()) as CommandOutcome.Committed
            deleted.deleted.assert().isTrue()
            deleted.schedules.assert().isEmpty()

            val outcome = send(CancelSchedule("pay-timeout"))
            (outcome as CommandOutcome.Unchanged).version.assert().isEqualTo(deleted.stream.version)
            log.read(ref).toList().size.assert().isEqualTo(2)
            kernel.stateAt(model, ref, Instant.ofEpochMilli(NOW))!!.deleted.assert().isTrue()
        }

    @Test
    fun `CancelSchedule cancels a schedule kept on a deleted aggregate and leaves it deleted`(): Unit = runTest {
        send(Place())
        // Deleting decision that schedules a cleanup (#6738): ScheduleSet is appended after AggregateDeleted.
        val deleted = send(DeleteWithCleanup("cleanup")) as CommandOutcome.Committed
        deleted.deleted.assert().isTrue()
        deleted.schedules.keys.assert().containsExactly("cleanup")

        val cancelled = send(CancelSchedule("cleanup")) as CommandOutcome.Committed
        cancelled.deleted.assert().isTrue()
        cancelled.schedules.assert().isEmpty()
        cancelled.stream.decoded().assert().containsExactly(ScheduleCancelled("cleanup"))

        // A second cancel on the same deleted aggregate is a no-op.
        (send(CancelSchedule("cleanup")) as CommandOutcome.Unchanged).version.assert()
            .isEqualTo(cancelled.stream.version)

        // A schedule set by an onDeleted command on the deleted aggregate is cancelled the same way.
        val scheduled = send(ScheduleWhileDeleted("audit")) as CommandOutcome.Committed
        scheduled.deleted.assert().isTrue()
        scheduled.schedules.keys.assert().containsExactly("audit")

        val cancelledAudit = send(CancelSchedule("audit")) as CommandOutcome.Committed
        cancelledAudit.deleted.assert().isTrue()
        cancelledAudit.schedules.assert().isEmpty()
        cancelledAudit.stream.decoded().assert().containsExactly(ScheduleCancelled("audit"))
    }

    @Test
    fun `CancelSchedule on a missing aggregate is still rejected as not found`(): Unit = runTest {
        val outcome = send(CancelSchedule("pay-timeout"), target = type.ref("tenant", "missing"))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `CancelSchedule on a deleted aggregate still checks expectedVersion and caller reach`(): Unit = runTest {
        send(Place())
        send(DeleteAggregate())

        val mismatched = send(CancelSchedule("pay-timeout"), expectedVersion = 1)
        (mismatched as CommandOutcome.Rejected).rejection.code.assert()
            .isEqualTo(FrameworkCodes.AGGREGATE_VERSION_MISMATCH)

        val otherOwner = send(CancelSchedule("pay-timeout"), scope = Scope(ownerId = "bob", spaceId = "s-1"))
        (otherOwner as CommandOutcome.Rejected).rejection.code.assert()
            .isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `DeleteAggregate and CancelSchedule in one batch succeed without rejecting the cancel`(): Unit = runTest {
        send(Place())
        val outcomes = kernel.executeBatch(
            model,
            listOf(
                QueuedCommand(nextCommand(DeleteAggregate())),
                QueuedCommand(nextCommand(CancelSchedule("pay-timeout"))),
            ),
        )
        outcomes.size.assert().isEqualTo(2)
        val first = (outcomes[0] as BatchOutcome.Done).outcome as CommandOutcome.Committed
        first.deleted.assert().isTrue()
        // No-op exits the trial batch and runs alone, returning Unchanged rather than AGGREGATE_DELETED.
        val second = when (val item = outcomes[1]) {
            is BatchOutcome.Done -> item.outcome
            BatchOutcome.Again -> send(CancelSchedule("pay-timeout"))
            is BatchOutcome.Failed -> throw item.failure
        }
        (second as CommandOutcome.Unchanged).version.assert().isEqualTo(first.stream.version)
    }

    @Test
    fun `deleting decision with a schedule and CancelSchedule of that key commit together in one batch`(): Unit =
        runTest {
            val target = type.ref("tenant", "o-batch")
            send(Place(), target = target)
            val outcomes = kernel.executeBatch(
                model,
                listOf(
                    QueuedCommand(nextCommand(DeleteWithCleanup("cleanup"), target = target)),
                    QueuedCommand(nextCommand(CancelSchedule("cleanup"), target = target)),
                ),
            )
            outcomes.size.assert().isEqualTo(2)
            val first = (outcomes[0] as BatchOutcome.Done).outcome as CommandOutcome.Committed
            val second = (outcomes[1] as BatchOutcome.Done).outcome as CommandOutcome.Committed
            first.deleted.assert().isTrue()
            first.schedules.keys.assert().containsExactly("cleanup")
            second.deleted.assert().isTrue()
            second.schedules.assert().isEmpty()
            second.stream.decoded().assert().containsExactly(ScheduleCancelled("cleanup"))
        }

    @Test
    fun `SetSchedule and other lifecycle commands on a deleted aggregate are still rejected as deleted`(): Unit =
        runTest {
            send(Place())
            send(DeleteAggregate())

            val set = SetSchedule("late", ScheduleRule.At(NOW + 60_000), "test.order.Cleanup", commandOf())
            listOf(set, DeleteAggregate(), TransferOwner("bob"), TransferSpace("s-2")).forEach { body ->
                val outcome = send(body)
                (outcome as CommandOutcome.Rejected).rejection.code.assert()
                    .describedAs(body.javaClass.simpleName)
                    .isEqualTo(FrameworkCodes.AGGREGATE_DELETED)
            }
        }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}

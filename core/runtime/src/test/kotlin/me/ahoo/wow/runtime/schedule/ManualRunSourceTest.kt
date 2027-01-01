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

package me.ahoo.wow.runtime.schedule

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.billingContracts
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An operator's run of a job handles no commit of a log: what it sends, in its context, to another one or by a call,
 * names no source commit, and neither does what its receipt hooks send. Its requests are its own, so none is compared.
 */
class ManualRunSourceTest {
    private val invoiceType = AggregateType("billing", "invoice")
    private val called = CopyOnWriteArrayList<Command<*>>()
    private val receipts = CopyOnWriteArrayList<Pair<String, String?>>()
    private val topics = InMemoryTopics()
    private val sent = listOf(ReceiveStock::class.java)

    private fun receive(type: AggregateType, id: String, quantity: Int = 1): CommandRequest<ReceiveStock> =
        ReceiveStock(quantity).toCommandRequest(type.ref(TENANT, id))

    /** Has one command committed, one rejected and one sent to another context, and calls that one, as each hook does. */
    private val handler = ProcessorBinding.schedule(
        "Jobs",
        JOB,
        ScheduleJob(JOB, ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM),
        rejections = listOf(
            RejectionBinding.of(
                "Jobs",
                "onRefused",
                ReceiveStock::class.java,
                derives = sent,
                calls = sent,
            ) { refused, context ->
                receipts += refused.ref.id to refused.sourceAppendId
                context.call(receive(invoiceType, "called-on-refused"))
                listOf(receive(stockType, "on-refused"))
            },
        ),
        commits = listOf(
            CommittedBinding.of(
                "Jobs",
                "onReceived",
                ReceiveStock::class.java,
                derives = sent,
                calls = sent,
            ) { received, context ->
                receipts += received.ref.id to received.sourceAppendId
                context.call(receive(invoiceType, "called-on-received"))
                listOf(receive(stockType, "on-received"))
            },
        ),
        derives = sent,
        calls = sent,
    ) { _, context ->
        context.call(receive(invoiceType, "called"))
        listOf(
            receive(stockType, "received"),
            receive(stockType, "refused", quantity = -1),
            receive(invoiceType, "sent"),
        )
    }

    private val node = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), stockModel()),
        manifest(),
        TimedBackends(),
        LoopbackClusterChannel(),
        // Never at the job's own tick, which would name the commit that ticked.
        clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(handler))),
        contracts = billingContracts(),
        topics = SourceTopics(topics, producer = topics),
        caller = CommandCaller { call ->
            called += call.command
            committed(call.command)
        },
    )

    private fun committed(command: Command<*>): CommandResult {
        val type = command.ref.type
        return CommandResult(
            commandId = command.id,
            requestId = command.requestId,
            correlationId = command.id,
            ref = command.ref,
            hop = Hop.committed(type.context),
            function = FunctionInfo(FunctionKind.COMMAND, type.context, type.name, "ReceiveStock"),
            status = CommandResult.Status.SUCCEEDED,
            version = 1,
            signalTime = 1L,
        )
    }

    @Test
    fun `a manual run's commands, its calls and its receipt hooks' should name no source commit`(): Unit = runBlocking {
        node.start()
        try {
            val answer = node.schedules.runJob(RunJobRequest(SHOP, JOB, tenantId = TENANT))

            answer.commands.map { it.ref.id to it.status }.assert().describedAs("$answer").containsExactly(
                "received" to CommandOutcomeStatus.COMMITTED,
                "refused" to CommandOutcomeStatus.REJECTED,
                "sent" to CommandOutcomeStatus.SENT,
            )
            receipts.assert().containsExactly("received" to null, "refused" to null)
            called.map { it.ref.id to it.sourceAppendId }.assert()
                .containsExactly("called" to null, "called-on-received" to null, "called-on-refused" to null)
            val log = node.context(SHOP).backends.log
            listOf("received", "on-received", "on-refused").forEach { id ->
                log.read(stockType.ref(TENANT, id)).toList().single()
                    .sourceAppendId.assert().describedAs(id).isNull()
            }
            val message = topics.messages("wow.billing.commands").single()
            val wire = CommandMessages.commandOf(EnvelopeCodec.decode(message.value))
            wire.ref.id.assert().isEqualTo("sent")
            wire.sourceAppendId.assert().isNull()
        } finally {
            node.stop()
        }
    }

    private companion object {
        const val JOB = "unsourced"
        const val TENANT = "t1"
    }
}

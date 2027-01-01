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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

/**
 * Frozen table of derived request IDs and invocation keys (#10334):
 * every value is pinned as a literal computed independently from the wire-name and stored-position rules, so any
 * accidental change to the derivation fails this test immediately.
 */
class DerivedRequestIdsGoldenTest {
    class OldCommand

    @Alias("OldCommand")
    class RenamedCommand

    @Alias("OldCommand", "RenamedCommand")
    class ChainedRenamedCommand

    @Alias("shop.cart.OldCommand")
    class DottedAliasCommand

    object MovedPackage {
        @Name("OldCommand")
        class MovedCommand
    }

    class IssueInvoice
    class Restore

    data class OrderState(val id: String)
    data class FirstEvent(val note: String)
    data class SecondEvent(val note: String)

    private val orderType = AggregateType("shop", "order")
    private val cartType = AggregateType("shop", "cart")
    private val invoiceType = AggregateType("billing", "invoice")
    private val tenant = "0"
    private val execution = ExecutionId("shop", "OrderSaga.on", orderType.ref(tenant, "o-1"), 3)
    private val target = cartType.ref(tenant, "c-1")

    @Test
    fun `whole stream, renamed with alias, chained rename, and moved package all derive the same golden id`() {
        val expected = "wow:edd3064e-cbc0-30a8-9943-c9f5f652be1c"
        ExecutionSagaContext.derivedId(execution, target, OldCommand::class.java)
            .assert().isEqualTo(expected)
        ExecutionSagaContext.derivedId(execution, target, RenamedCommand::class.java)
            .assert().isEqualTo(expected)
        ExecutionSagaContext.derivedId(execution, target, ChainedRenamedCommand::class.java)
            .assert().isEqualTo(expected)
        ExecutionSagaContext.derivedId(execution, target, MovedPackage.MovedCommand::class.java)
            .assert().isEqualTo(expected)
        ExecutionSagaContext.derivedId(execution, target, DottedAliasCommand::class.java)
            .assert().isEqualTo(expected)
    }

    @Test
    fun `event index, business keys, unassigned target, peer context, lifecycle, schedule, and compensation match golden ids`() {
        ExecutionSagaContext.derivedId(execution, target, OldCommand::class.java, eventIndex = 0)
            .assert().isEqualTo("wow:24ec2a05-ee1f-3bcd-a521-130190376086")
        ExecutionSagaContext.derivedId(execution, target, OldCommand::class.java, eventIndex = 1)
            .assert().isEqualTo("wow:f1efee50-c3bd-38b8-b4a3-af2d87f2c239")
        ExecutionSagaContext.derivedId(execution, target, OldCommand::class.java, requestId = "sku-1")
            .assert().isEqualTo("wow:479a9cb3-5c13-3f38-9324-5dabe41dca95")
        ExecutionSagaContext.derivedId(execution, target, OldCommand::class.java, requestId = "sku-2")
            .assert().isEqualTo("wow:30fb5a8a-acab-3f07-a3ba-09a3e804281f")
        ExecutionSagaContext.derivedId(execution, target, OldCommand::class.java, requestId = "sku-1", eventIndex = 1)
            .assert().isEqualTo("wow:8f4b67d4-a651-33f1-8998-20f13a01cee1")
        ExecutionSagaContext.derivedId(execution, cartType.unassigned(tenant), OldCommand::class.java)
            .assert().isEqualTo("wow:bc3d3917-465f-36b6-9761-6bf638ba4f30")
        ExecutionSagaContext.derivedId(execution, invoiceType.ref(tenant, "i-1"), IssueInvoice::class.java)
            .assert().isEqualTo("wow:34c9aae0-634a-35d9-8158-55eaed319fd0")
        ExecutionSagaContext.derivedId(execution, target, DeleteAggregate::class.java)
            .assert().isEqualTo("wow:467915a7-f602-3010-a982-f043aa13e96f")
        ExecutionSagaContext.scheduleId(execution, target, SetSchedule::class.java, key = "k", eventIndex = null)
            .assert().isEqualTo("wow:f9d3e9e4-5c75-3e80-849a-033ccce64fc1")
        ExecutionSagaContext.scheduleId(execution, target, CancelSchedule::class.java, key = "k", eventIndex = null)
            .assert().isEqualTo("wow:7b420e68-54fb-328c-a7a8-cc82e6e15579")
        ExecutionSagaContext.scheduleId(execution, target, SetSchedule::class.java, key = "k", eventIndex = 0)
            .assert().isEqualTo("wow:c726fe8c-557b-3144-9ce1-fe4cb6c7f3fe")
        ExecutionSagaContext.scheduleId(execution, target, SetSchedule::class.java, key = "k", eventIndex = 1)
            .assert().isEqualTo("wow:21ddd3e8-17e7-3cd2-9f2b-84c5e6b7763e")
        ExecutionSagaContext.scheduleId(execution, target, CancelSchedule::class.java, key = "k", eventIndex = 1)
            .assert().isEqualTo("wow:fdaca127-9a5f-3bde-b4aa-42bc7938b429")
        val rejectionExecution = ExecutionId("shop", "OrderSaga.onRejected", orderType.ref(tenant, "o-1"), 3)
        ExecutionReceiptContext.compensationId(
            rejectionExecution,
            "wow:edd3064e-cbc0-30a8-9943-c9f5f652be1c",
            target,
            Restore::class.java,
        ).assert().isEqualTo("wow:efe5581e-b07a-317e-acb1-7b21096ea0da")
    }

    @Test
    fun `eachEvent uses stored stream position for derived id and invocationKey when an earlier event is retired`() =
        runTest {
            val modelWithRetirement = aggregate<OrderState>("shop", "order") {
                initial { OrderState(it.id) }
                evolve<SecondEvent> { }
                retired("shop.order.FirstEvent")
            }
            val codec = EventCodec()
            val storedRecords = listOf(
                EventRecord("shop.order.FirstEvent", 1, """{"note":"retired"}"""),
                EventRecord("shop.order.SecondEvent", 1, """{"note":"kept"}"""),
            )
            val decoded = codec.decodeEvents(modelWithRetirement, storedRecords)
            decoded.assert().hasSize(1)
            codec.positionsOf(modelWithRetirement, listOf(EventRecord("shop.order.SecondEvent", 1, """{"note":"k"}""")))
                .assert().isNull()
            val stream = StateEvent.deferred(
                ref = orderType.ref(tenant, "o-1"),
                version = 3,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Act",
                commitTime = 0L,
                events = decoded,
                positions = codec.positionsOf(modelWithRetirement, storedRecords),
            ) { OrderState("o-1") }
            val context = ExecutionSagaContext(execution, stream, IdGenerators.DEFAULT)
            val keys = mutableListOf<String>()
            val returned = eachEvent<OrderState, SecondEvent, SagaContext, CommandRequest<*>>(
                stream,
                SecondEvent::class.java,
                context,
            ) { typed, ctx ->
                typed.eventIndex.assert().isEqualTo(0)
                keys += ctx.invocationKey
                CommandRequest.to(target, RenamedCommand())
            }
            val commands = context.commandsOf(returned)
            commands.single().requestId.assert().isEqualTo("wow:f1efee50-c3bd-38b8-b4a3-af2d87f2c239")
            keys.assert().containsExactly("$execution:1")
        }

    @Test
    fun `schedule command derives the golden id through SagaContext`() {
        val stream = StateEvent(
            ref = orderType.ref(tenant, "o-1"),
            version = 3,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.order.Act",
            commitTime = 0L,
            events = listOf(SecondEvent("kept")),
            state = OrderState("o-1"),
        )
        val context = ExecutionSagaContext(execution, stream, IdGenerators.DEFAULT)
        context.schedule("k", ScheduleRule.after(1.hours), CommandRequest.to(target, OldCommand()))
        context.commandsOf(emptyList()).single().requestId.assert()
            .isEqualTo("wow:f9d3e9e4-5c75-3e80-849a-033ccce64fc1")
    }
}

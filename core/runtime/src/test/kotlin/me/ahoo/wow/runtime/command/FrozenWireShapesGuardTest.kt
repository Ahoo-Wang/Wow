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

package me.ahoo.wow.runtime.command

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for Kafka topic names and shared JSON wire records (#8631):
 * - Topic naming conventions (`SourceTopics.commandsOf`, `receiptsOf`, `topicOf`, `CommandIntake.NAME`,
 *   `Receipts.nameOf`).
 * - Command wire carrying `TargetScope`, `replyTo`, `relayed`, `caller`, and Kafka headers
 *   (`wow-format`, `wow-kind`, `wow-type`).
 * - Committed and rejected receipt payloads and their Kafka headers (`wow-format`, `wow-kind`, `wow-type`).
 * - StateEvent envelope with non-null `access` values & `accessVersion` and `wow-partitions` header.
 * - `Transport` JSON with `wait` and `trace` element names.
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden file after a deliberate format change.
 */
class FrozenWireShapesGuardTest {
    @Test
    fun `topic names, command wire with TargetScope, committed receipt, access envelope, and transport should match golden`() {
        assertGolden(renderPayload(), GOLDEN_DIR.resolve("runtime-wire.json"))
    }

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen runtime wire guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    internal companion object {
        val ACCOUNT = AggregateType("bank", "account")
        val REF = ACCOUNT.ref("t1", "alice")
        val TRANSFER = AggregateType("bank", "transfer").ref("t1", "tr-9")
        val OPERATOR = Operator("u-42", "t1", actedElsewhere = true)
        val CAUSATION = Causation("c-1", "bank.transfer/t1/tr-9@1")
        val EXECUTION = ExecutionId("bank", "TransferSaga.onRequested", TRANSFER, 1)
        val WAIT = WaitContext(
            waitId = "w-7",
            origin = Origin("bank-service", "bank-1"),
            remaining = listOf(Hop.snapshot("bank")),
            deadline = 1_760_950_810_000L,
        )

        /** The commit the sampled commands were sent from: the one that set the schedule, or the one the saga handled. */
        const val SOURCE = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")

        fun sampleTopicNames(): Map<String, String> {
            val unprefixed = SourceTopics(source = mockk(relaxed = true))
            val prefixed = SourceTopics(source = mockk(relaxed = true), prefix = "prod.")
            return linkedMapOf(
                "commands" to unprefixed.commandsOf("bank"),
                "receipts" to unprefixed.receiptsOf("bank"),
                "published" to unprefixed.topicOf("wow.bank.account"),
                "prefixed_commands" to prefixed.commandsOf("bank"),
                "prefixed_receipts" to prefixed.receiptsOf("bank"),
                "prefixed_published" to prefixed.topicOf("wow.bank.account"),
                "intake_subscription" to CommandIntake.NAME,
                "intake_ledger" to CommandIntake.LEDGER_NAME,
                "receipts_subscription" to Receipts.nameOf("bank"),
            )
        }

        fun sampleCommandWire() = ClusterCodec.wire(
            type = "bank.account.Withdraw",
            command = Command(
                id = "c-3",
                requestId = "req-3",
                ref = REF,
                body = linkedMapOf("amount" to 30),
                expectedVersion = 3,
                causation = CAUSATION,
                operator = OPERATOR,
                scope = Scope("u-42", "sp-1"),
                headers = linkedMapOf("app_id" to "teller-app"),
                caller = Caller.of(
                    tenantId = "t1",
                    scope = Scope(null, "sp-1"),
                    subject = "alice",
                    crossScope = true,
                    attributes = linkedMapOf("role" to listOf("teller")),
                    service = true,
                    roles = listOf("teller"),
                    tenantLevel = true,
                ),
                assigned = true,
                decidedAt = 1_760_950_800_123L,
            ),
            replyTo = ReplyTo.of("bank", EXECUTION, partition = 3, committed = true),
            actingTenant = "t1",
            target = TargetScope.of("t2", Scope("u-target", "sp-target")),
            relayed = true,
        )

        fun sampleCommandMessage(): TopicMessage = CommandMessages.command(
            wire = sampleCommandWire(),
            partitions = 8,
            wait = WAIT,
            trace = linkedMapOf("traceparent" to "00-cmd-01"),
        )

        /**
         * The command of a timer to another context's aggregate: it names the commit that set its schedule, and in its
         * headers which time of the schedule it is sent for, by which its reader tells it from any other.
         */
        fun sampleScheduledCommandWire() = ClusterCodec.wire(
            type = "bank.account.Close",
            command = Command(
                id = "wow:a399eccc-2057-35c7-8e94-062ee689cafc",
                requestId = "wow:a399eccc-2057-35c7-8e94-062ee689cafc",
                ref = REF,
                body = linkedMapOf("reason" to "expired"),
                causation = CAUSATION,
                operator = OPERATOR,
                scope = Scope("u-42", "sp-1"),
                headers = linkedMapOf("app_id" to "teller-app") +
                    ScheduleContext("bank.transfer/t1/tr-9#expire@1", "expire", 3, 1_760_950_800_000L, 1).headers(),
                sourceAppendId = SOURCE,
            ),
            actingTenant = "t1",
        )

        fun sampleScheduledCommandMessage(): TopicMessage =
            CommandMessages.command(wire = sampleScheduledCommandWire(), partitions = 8, wait = null)

        fun sampleCommittedReceipt(): CommandReceipt.Committed<Any> = CommandReceipt.Committed(
            commandId = "c-3",
            commandType = "bank.account.Withdraw",
            ref = REF,
            version = 4,
            result = CommandResult.succeeded(
                commandId = "c-3",
                requestId = "req-3",
                correlationId = "c-1",
                ref = REF,
                hop = Hop.committed("bank"),
                function = FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Withdraw"),
                version = 4,
                signalTime = 1_760_950_800_042L,
            ).copyWith(
                duplicate = true,
                results = linkedMapOf("receipt" to "ok"),
                derived = listOf("c-5"),
                transformedFrom = TransformedFrom("bank.account.LegacyWithdraw", "legacy-1"),
                chainEnded = true,
                pending = listOf(Hop.snapshot("bank")),
            ),
            causation = CAUSATION,
            executionId = EXECUTION,
            operator = OPERATOR,
            scope = Scope("u-42", "sp-1"),
            headers = linkedMapOf("app_id" to "teller-app"),
            sourceAppendId = SOURCE,
        )

        fun sampleCommittedReceiptMessage(): TopicMessage = CommandMessages.receipt(
            committed = sampleCommittedReceipt(),
            partition = 3,
            trace = linkedMapOf("traceparent" to "00-rcpt-01"),
            wait = WAIT,
        )

        fun sampleRejectedReceipt(): CommandReceipt.Rejected<Any> = CommandReceipt.Rejected(
            commandId = "c-4",
            commandType = "bank.account.Withdraw",
            ref = REF,
            error = ErrorInfo.of(
                code = "bank.account.insufficient-balance",
                message = "The balance is 20.",
                violations = listOf(Violation.of("amount", "max", "Exceeds balance")),
                extensions = linkedMapOf("balance" to 20),
            ),
            causation = CAUSATION,
            executionId = EXECUTION,
            operator = OPERATOR,
            scope = Scope("u-42", "sp-1"),
            headers = linkedMapOf("app_id" to "teller-app"),
            version = 4,
            sourceAppendId = SOURCE,
        )

        fun sampleRejectedReceiptMessage(): TopicMessage = CommandMessages.receipt(
            rejected = sampleRejectedReceipt(),
            partition = 3,
        )

        fun sampleStateEventRecord(): StateEventRecord = StateEventRecord(
            ref = REF,
            version = 4,
            commandId = "c-3",
            requestId = "req-3",
            commandType = "bank.account.Withdraw",
            commitTime = 1_760_950_800_000L,
            events = listOf(
                StateEventPayload(
                    "bank.account.Withdrawn",
                    1,
                    WowJson.mapper.readTree("""{"amount":30}"""),
                    index = 2,
                ),
            ),
            state = PublishedState(4, "43bfa906ccc015f9", WowJson.mapper.readTree("""{"balance":70}""")),
            scope = Scope("u-42", "sp-1"),
            deleted = true,
            access = linkedMapOf("region" to "eu", "tiers" to listOf("gold", "vip"), "empty" to null),
            causation = CAUSATION,
            headers = linkedMapOf("app_id" to "teller-app"),
            operator = OPERATOR,
            transport = Transport(wait = WAIT, trace = linkedMapOf("traceparent" to "00-se-01")),
            imported = true,
            accessVersion = 4,
            accessEpoch = 2,
            appendId = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07",
        )

        fun sampleStateEventMessage(): TopicMessage = EnvelopeCodec.placed(sampleStateEventRecord(), partitions = 8)

        fun sampleTransport(): Transport = Transport(
            wait = WAIT,
            trace = linkedMapOf("traceparent" to "00-tr-01"),
        )

        fun renderPayload(): String {
            val payload = linkedMapOf<String, Any?>(
                "topic_names" to sampleTopicNames(),
                "command_message" to describeMessage(sampleCommandMessage()),
                "scheduled_command_message" to describeMessage(sampleScheduledCommandMessage()),
                "committed_receipt_message" to describeMessage(sampleCommittedReceiptMessage()),
                "rejected_receipt_message" to describeMessage(sampleRejectedReceiptMessage()),
                "state_event_with_access_message" to describeMessage(sampleStateEventMessage()),
                "transport" to WowJson.mapper.readTree(TransportCodec.encode(sampleTransport())),
            )
            return WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
        }

        private fun describeMessage(message: TopicMessage): Map<String, Any?> = linkedMapOf(
            "key" to message.key,
            "partition" to message.partition,
            "headers" to message.headers.toSortedMap(),
            "value" to WowJson.mapper.readTree(message.value),
        )
    }
}

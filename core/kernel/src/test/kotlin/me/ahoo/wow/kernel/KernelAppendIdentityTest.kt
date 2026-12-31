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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * What the append a commit names ([EventStreamRecord.appendId]) tells apart: two attempts for the same command in the
 * same millisecond, or a snapshot of a lost history that shares the version, time, scope and operator, must never be
 * taken for the same commit.
 */
class KernelAppendIdentityTest {
    private data class Box(var value: String = "")
    private data class SetValue(val tag: String)
    private data class ReadValue(val tag: String)
    private data class ValueSet(val value: String)
    private data class ValueSeen(val seen: String)

    private fun model(emitted: String, onCompensate: (() -> Unit)? = null) = aggregate<Box>("test", "box") {
        initial { Box() }
        decide<SetValue>(Creation.ALLOWED) { _, _ ->
            if (onCompensate != null) {
                onAppendFailure { onCompensate() }
            }
            Decision.events(ValueSet(emitted))
        }
        decide<ReadValue> { state, _ -> Decision.events(ValueSeen(state.value)) }
        evolve<ValueSet> { value = it.value }
        evolve<ValueSeen> { }
    }

    private val type = model("a").type
    private val ref = type.ref("t1", "b-1")

    @Test
    fun `same-ms racing attempt answered with duplicate, conflict, or unknown is settled as AlreadyCommitted`() =
        runTest {
            val command = Command("cmd-1", "req-1", ref, SetValue("go"))
            val answers: List<suspend (EventLog, EventStreamRecord, ByteArray?) -> AppendOutcome> = listOf(
                { log, stream, transport -> log.append(stream, transport) },
                { _, _, _ -> AppendOutcome.Conflict(1) },
                { _, _, _ -> AppendOutcome.Unknown(RuntimeException("timeout")) },
            )
            for (answer in answers) {
                val log = InMemoryEventLog()
                val racing = object : EventLog by log {
                    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                        Kernel(log, clock = { NOW }).execute(model("b"), command)
                        return answer(log, stream, transport)
                    }
                }
                val outcome = Kernel(racing, clock = { NOW }).execute(model("a"), command)
                outcome.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
                val duplicate = outcome as CommandOutcome.AlreadyCommitted
                duplicate.stream.events.single().body.assert().contains("b")
            }
        }

    @Test
    fun `same-ms racing attempt in executeBatch is settled as AlreadyCommitted and compensated`() = runTest {
        val log = InMemoryEventLog()
        val first = Command("cmd-batch-1", "req-batch-1", ref, SetValue("go"))
        val second = Command("cmd-batch-2", "req-batch-2", ref, ReadValue("check"))
        val racing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                Kernel(log, clock = { NOW }).execute(model("b"), first)
                return log.append(stream, transport)
            }

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                Kernel(log, clock = { NOW }).execute(model("b"), first)
                return log.appendAll(streams)
            }
        }
        var compensated = false
        val outcomes = Kernel(racing, clock = { NOW }).executeBatch(
            model("a", onCompensate = { compensated = true }),
            listOf(QueuedCommand(first), QueuedCommand(second)),
        )
        val firstOutcome = (outcomes.first() as BatchOutcome.Done).outcome
        firstOutcome.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
        (firstOutcome as CommandOutcome.AlreadyCommitted).stream.events.single().body.assert().contains("b")
        compensated.assert().isTrue()
    }

    @Test
    fun `snapshot from a lost history with identical version, commitTime, scope, and operator is rejected`() = runTest {
        val scope = Scope("alice", "home")
        val operator = Operator("alice", "t1")
        val lostLog = InMemoryEventLog()
        val snapshots = InMemorySnapshotStore()
        val codec = EventCodec()
        val mLost = model("lost-history")
        val mNew = model("new-history")
        val lostCommit = Kernel(lostLog, codec = codec, clock = { NOW }).execute(
            mLost,
            Command("cmd-1", "req-1", ref, SetValue("go"), scope = scope, operator = operator),
        ) as CommandOutcome.Committed
        snapshots.save(
            codec.snapshotOf(
                mLost,
                ref,
                lostCommit.state as Box,
                lostCommit.stream.version,
                lostCommit.stream.scope,
                lostCommit.stream.commitTime,
                lostCommit.stream.commitTime,
                appendId = lostCommit.stream.appendId,
                operator = lostCommit.stream.operator,
                firstOperator = lostCommit.stream.operator,
            ),
        )
        val restoredLog = InMemoryEventLog()
        Kernel(restoredLog, codec = codec, clock = { NOW }).execute(
            mNew,
            Command("cmd-1", "req-1", ref, SetValue("go"), scope = scope, operator = operator),
        ) as CommandOutcome.Committed

        val read = Kernel(restoredLog, snapshots = snapshots, codec = codec, clock = { NOW }).execute(
            mNew,
            Command("cmd-2", "req-2", ref, ReadValue("check"), scope = scope, operator = operator),
        ) as CommandOutcome.Committed
        read.stream.events.single().body.assert().contains("new-history")
    }

    @Test
    fun `a command decided again after a conflict names a new append, by which its commit is told`() = runTest {
        val log = InMemoryEventLog()
        val tried = ArrayList<String>()
        val racing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                tried += stream.appendId
                if (tried.size == 1) {
                    // Another request takes the version the first attempt was decided for.
                    Kernel(log, clock = { NOW }).execute(model("b"), Command("cmd-0", "req-0", ref, SetValue("go")))
                }
                return log.append(stream, transport)
            }
        }
        val committed = Kernel(racing, clock = { NOW })
            .execute(model("a"), Command("cmd-1", "req-1", ref, SetValue("go"))) as CommandOutcome.Committed
        tried.toSet().assert().hasSize(2)
        committed.stream.version.assert().isEqualTo(2)
        committed.stream.appendId.assert().isEqualTo(tried.last())
        log.appendIdAt(ref, 2).assert().isEqualTo(tried.last())
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}

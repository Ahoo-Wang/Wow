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

package me.ahoo.wow.runtime.state

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.admission.ModelRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * For a type declaring access attributes, a latest state read whose stored snapshot does not fit the current model
 * (another state revision or schema, or undecodable) must replay from the log within `maxReplay` and judge by
 * currently derived access attributes rather than trusting stored attributes; past `maxReplay`, it refuses with
 * [StateReplayLimitException].
 */
class KernelStateReadsUnfittingAccessTest {
    class Document(val id: String) {
        var department: String? = null
    }

    data class Move(val department: String)

    data class Moved(val department: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    private val current = aggregate<Document>("office", "document") {
        stateRevision(2)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val snapshots = InMemorySnapshotStore()
    private val kernel = Kernel(log)
    private val codec = EventCodec()

    private fun reads(maxReplay: Int = KernelStateReads.DEFAULT_MAX_REPLAY) = KernelStateReads(
        ModelRegistry(listOf(current)),
        mapOf("office" to KernelStateReads.ContextReads(kernel, snapshots)),
        maxReplay = maxReplay,
    )

    @Test
    fun `unfitting snapshot on governed type replays and derives current access attributes instead of trusting stored`():
        Unit = runBlocking {
        val ref = current.type.ref("t", "d-1")
        kernel.execute(current, Command("c-1", "r-1", ref, Move("legal"), scope = Scope("alice")))
        val staleRevision = codec.snapshotOf(
            current,
            ref,
            """{"id":"d-1","department":"legal"}""",
            1,
            Scope("alice"),
            1L,
            1L,
            appendId = "append-1",
            access = mapOf("department" to "legal"),
            leftOut = emptySet(),
        ).copyWith(stateRevision = 1)
        snapshots.save(staleRevision)

        reads().latest(ref)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
        reads().latest(ref, minVersion = 1)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
    }

    @Test
    fun `unfitting snapshot past maxReplay throws StateReplayLimitException rather than using stale attributes`():
        Unit = runBlocking {
        val ref = current.type.ref("t", "d-2")
        repeat(3) { index ->
            kernel.execute(current, Command("c-$index", "r-$index", ref, Move("legal"), scope = Scope("alice")))
        }
        val mismatchedSchema = codec.snapshotOf(
            current,
            ref,
            """{"id":"d-2","department":"legal","extra":1}""",
            3,
            Scope("alice"),
            1L,
            3L,
            appendId = "append-3",
            access = mapOf("department" to "legal"),
            leftOut = emptySet(),
        ).copyWith(schemaFingerprint = "earlier-shape")
        snapshots.save(mismatchedSchema)

        assertThrows<StateReplayLimitException> { reads(maxReplay = 2).latest(ref) }
    }
}

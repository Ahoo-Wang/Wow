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
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The declared access attributes a latest state read carries, which its policy is checked on (#7471): what the state
 * derives now under the model, as a command is decided, read from its snapshot; what the snapshot stored when it is of
 * another state revision or holds a value the model's state does not read back. Either way the state is answered as
 * stored. One case per kind of snapshot.
 */
class KernelStateReadsAccessTest {
    /** Counts its instances: a state bound from a snapshot is one. */
    class Document(val id: String) {
        var department: String? = null
        var floor: Int = 0

        init {
            built.incrementAndGet()
        }
    }

    /** A state with no access attribute, counting its instances too. */
    class Note(val id: String) {
        var text: String = ""

        init {
            built.incrementAndGet()
        }
    }

    data class Move(val department: String)

    data class Moved(val department: String)

    data class Write(val text: String)

    data class Written(val text: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    /** The version that derives the department in upper case, which the snapshots below were not written by. */
    private val documents = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
    }

    /** The same aggregate at a raised state revision, which the stored snapshots are older than. */
    private val raised = aggregate<Document>("office", "document") {
        stateRevision(2)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
    }

    private val notes = aggregate<Note>("office", "note") {
        initial { Note(it.id) }
        decide<Write>(Creation.ALLOWED) { _, command -> Decision.events(Written(command.text)) }
        evolve<Written> { text = it.text }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val snapshots = InMemorySnapshotStore()
    private val kernel = Kernel(log)
    private val codec = EventCodec()
    private val reads = KernelStateReads(
        ModelRegistry(listOf(documents, notes)),
        mapOf("office" to KernelStateReads.ContextReads(kernel, snapshots)),
    )

    /**
     * A document moved to `legal`, with the snapshot an earlier derivation wrote, the department as written: its state
     * [text] when given, else the state as this model writes it.
     */
    private suspend fun stored(
        id: String,
        text: String = """{"id":"$id","department":"legal","floor":0}"""
    ): SnapshotRecord {
        val ref = documents.type.ref("t", id)
        kernel.execute(documents, Command("c-$id", "r-$id", ref, Move("legal"), scope = Scope("alice")))
        return codec.snapshotOf(
            documents,
            ref,
            text,
            1,
            Scope("alice"),
            1L,
            1L,
            access = mapOf("department" to "legal")
        )
    }

    /** Reads the latest state of [snapshot], saved first, through [reads]: its state must be answered as stored. */
    private suspend fun latest(snapshot: SnapshotRecord, reads: KernelStateReads = this.reads): Map<String, Any?> {
        snapshots.save(snapshot)
        val latest = checkNotNull(reads.latest(snapshot.ref))
        latest.state.assert().isEqualTo(WowJson.mapper.readTree(snapshot.state))
        return latest.access
    }

    @Test
    fun `a snapshot that fits the model is admitted on what its state derives now`(): Unit =
        runBlocking {
            val snapshot = stored("d-1")
            built.set(0)
            latest(snapshot).assert().isEqualTo(mapOf("department" to "LEGAL"))
            // One state bound, from the tree the read parsed.
            built.get().assert().isEqualTo(1)
            reads.latest(snapshot.ref)!!.scope.assert().isEqualTo(Scope("alice"))
            reads.latest(snapshot.ref, minVersion = 1)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
            // A version is replayed and derived now, as before: the same answer.
            reads.at(snapshot.ref, 1)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
        }

    @Test
    fun `a snapshot of a newer state revision, read by a node of an earlier release, keeps the attributes it stored`():
        Unit = runBlocking {
        latest(stored("d-2").copyWith(stateRevision = 2)).assert().isEqualTo(mapOf("department" to "legal"))
    }

    @Test
    fun `a snapshot of an older state revision keeps the attributes it stored until its rebuild`(): Unit = runBlocking {
        val atRaised = KernelStateReads(
            ModelRegistry(listOf(raised, notes)),
            mapOf("office" to KernelStateReads.ContextReads(kernel, snapshots)),
        )
        latest(stored("d-3"), atRaised).assert().isEqualTo(mapOf("department" to "legal"))
    }

    @Test
    fun `a snapshot of the same revision and another schema, a property added to the state since, is read leniently`():
        Unit = runBlocking {
        // Written before the floor was added: an optional property, which needs no new state revision.
        val earlier = stored("d-4", """{"id":"d-4","department":"legal"}""").copyWith(schemaFingerprint = "earlier")
        built.set(0)
        latest(earlier).assert().isEqualTo(mapOf("department" to "LEGAL"))
        built.get().assert().isEqualTo(1)
    }

    @Test
    fun `a snapshot holding a field the state no longer has keeps the attributes it stored`(): Unit = runBlocking {
        val removed = """{"id":"d-5","department":"legal","floor":0,"wing":"east"}"""
        latest(stored("d-5", removed).copyWith(schemaFingerprint = "earlier"))
            .assert().isEqualTo(mapOf("department" to "legal"))
        // A null it held is no value lost.
        val nothingLost = """{"id":"d-8","department":"legal","floor":0,"wing":null}"""
        latest(stored("d-8", nothingLost).copyWith(schemaFingerprint = "earlier"))
            .assert().isEqualTo(mapOf("department" to "LEGAL"))
    }

    @Test
    fun `a node of an earlier release reading a newer snapshot of the same revision keeps the attributes it stored`():
        Unit = runBlocking {
        // A newer release added an optional badge, which this node's state class does not have.
        val newer = """{"id":"d-6","department":"legal","floor":0,"badge":"gold"}"""
        latest(stored("d-6", newer).copyWith(schemaFingerprint = "newer"))
            .assert().isEqualTo(mapOf("department" to "legal"))
    }

    @Test
    fun `a snapshot whose state does not decode keeps the attributes it stored`(): Unit = runBlocking {
        val undecodable = """{"id":"d-7","department":{"name":"legal"},"floor":0}"""
        latest(stored("d-7", undecodable)).assert().isEqualTo(mapOf("department" to "legal"))
    }

    @Test
    fun `a model that declares no access attribute binds no state, and keeps what its snapshot stored`(): Unit =
        runBlocking {
            val ref = notes.type.ref("t", "n-1")
            kernel.execute(notes, Command("c-n", "r-n", ref, Write("hello"), scope = Scope("alice")))
            val text = """{"id":"n-1","text":"hello"}"""
            snapshots.save(codec.snapshotOf(notes, ref, text, 1, Scope("alice"), 1L, 1L, access = emptyMap()))
            built.set(0)
            val latest = reads.latest(ref)!!
            built.get().assert().isEqualTo(0)
            latest.access.assert().isEmpty()
            latest.state["text"].stringValue().assert().isEqualTo("hello")
        }

    private companion object {
        val built = AtomicInteger()
    }
}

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
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * The declared access attributes a latest state read carries, which its policy is checked on (#7471): what the state
 * derives now under the model, as a command is decided, never what a snapshot stored. A snapshot the kernel reads back as
 * it would to source a command is answered as stored; any other is given up for the log. One case per kind of snapshot.
 */
class KernelStateReadsAccessTest {
    /** Counts its instances: a state bound from a snapshot is one. A float and bytes, which write back exactly. */
    class Document(val id: String) {
        var department: String? = null
        var floor: Int = 0
        var ratio: Float = 0f
        var seal: ByteArray = ByteArray(0)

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

    /**
     * The version that derives the department in upper case, which the snapshots below were not written by; a
     * department of `boom` it cannot derive.
     */
    private val documents = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { state -> state.department?.also { check(it != "boom") { "boom" } }?.uppercase() }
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

    /** The state text this model writes for a document of [department], its float and its bytes set. */
    private fun textOf(id: String, department: String = "legal"): String = codec.stateText(
        Document(id).apply {
            this.department = department
            ratio = 0.1f
            seal = byteArrayOf(1, 2, 3)
        },
    )

    /**
     * The snapshot an earlier derivation wrote of document [id], its attributes the department as written, `legal`: of
     * state [text], else the state as this model writes it. The document is committed first, unless [committed] is
     * false.
     */
    private suspend fun stored(id: String, text: String = textOf(id), committed: Boolean = true): SnapshotRecord {
        val ref = documents.type.ref("t", id)
        if (committed) {
            kernel.execute(documents, Command("c-$id", "r-$id", ref, Move("legal"), scope = Scope("alice")))
        }
        return codec.snapshotOf(
            documents,
            ref,
            text,
            1,
            Scope("alice"),
            1L,
            1L,
            appendId = "append-1",
            access = mapOf("department" to "legal"),
            leftOut = emptySet(),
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
    fun `a snapshot that fits the model is admitted on what its state derives now`(): Unit = runBlocking {
        val snapshot = stored("d-1")
        built.set(0)
        latest(snapshot).assert().isEqualTo(mapOf("department" to "LEGAL"))
        // One state decoded, as the kernel decodes a snapshot it reads back.
        built.get().assert().isEqualTo(1)
        reads.latest(snapshot.ref)!!.scope.assert().isEqualTo(Scope("alice"))
        reads.latest(snapshot.ref, minVersion = 1)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
        // A version is replayed and derived now, as before: the same answer.
        reads.at(snapshot.ref, 1)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
    }

    /**
     * Reads the latest state of [snapshot], saved first, through [reads], alone and at its version: both must answer the
     * state the log holds, whose float is not the snapshot's, and what it derives.
     */
    private suspend fun givenUp(snapshot: SnapshotRecord, reads: KernelStateReads = this.reads) {
        snapshots.save(snapshot)
        listOf(reads.latest(snapshot.ref), reads.latest(snapshot.ref, minVersion = 1)).forEach { read ->
            read!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
            read.state["ratio"].doubleValue().assert().isZero()
            read.version.assert().isEqualTo(1)
        }
        (reads.caughtUp(snapshot.ref) as StateReads.CatchUp.Head).state.access.assert()
            .isEqualTo(mapOf("department" to "LEGAL"))
    }

    @Test
    fun `a snapshot of a newer state revision, read by a node of an earlier release, is given up for the log`(): Unit =
        runBlocking {
            givenUp(stored("d-2").copyWith(stateRevision = 2))
        }

    @Test
    fun `a snapshot of an older state revision is given up for the log until its rebuild`(): Unit = runBlocking {
        val atRaised = KernelStateReads(
            ModelRegistry(listOf(raised, notes)),
            mapOf("office" to KernelStateReads.ContextReads(kernel, snapshots)),
        )
        givenUp(stored("d-3"), atRaised)
    }

    @Test
    fun `a snapshot of another schema, a property added to the state since or a field removed, is given up for the log`():
        Unit = runBlocking {
        // Written before the floor was added, or by a release that no longer has it: neither is told from the other.
        val added = """{"id":"d-4","department":"legal","ratio":0.1,"seal":"AQID"}"""
        givenUp(stored("d-4", added).copyWith(schemaFingerprint = "earlier"))
        val removed = """{"id":"d-5","department":"legal","floor":0,"ratio":0.1,"seal":"AQID","wing":"east"}"""
        givenUp(stored("d-5", removed).copyWith(schemaFingerprint = "earlier"))
    }

    @Test
    fun `a snapshot whose state does not decode is given up for the log`(): Unit = runBlocking {
        givenUp(stored("d-7", """{"id":"d-7","department":{"name":"legal"},"floor":0,"ratio":0.1,"seal":"AQID"}"""))
    }

    @Test
    fun `an unfitting snapshot of an aggregate the log holds nothing of is no state`(): Unit = runBlocking {
        val snapshot = stored("d-12", committed = false).copyWith(stateRevision = 2)
        snapshots.save(snapshot)
        reads.latest(snapshot.ref).assert().isNull()
    }

    @Test
    fun `an unfitting snapshot of a model that declares no access attribute stays the latest state`(): Unit =
        runBlocking {
            val ref = notes.type.ref("t", "n-2")
            kernel.execute(notes, Command("c-n-2", "r-n-2", ref, Write("hello"), scope = Scope("alice")))
            val committed = kernel.streamAt(ref, 1)!!
            val snapshot = codec.snapshotOf(
                notes,
                ref,
                """{"id":"n-2","text":"stored"}""",
                1,
                Scope("alice"),
                committed.commitTime,
                committed.commitTime,
                appendId = committed.appendId,
                access = emptyMap(),
                leftOut = emptySet(),
            ).copyWith(stateRevision = 2, schemaFingerprint = "earlier")
            snapshots.save(snapshot)
            built.set(0)
            reads.latest(ref)!!.state["text"].stringValue().assert().isEqualTo("stored")
            reads.latest(ref, minVersion = 1)!!.state["text"].stringValue().assert().isEqualTo("stored")
            built.get().assert().isEqualTo(0)
        }

    @Test
    fun `a snapshot whose state the derivation throws on is not read on the attributes it stored`(): Unit =
        runBlocking {
            listOf("d-8", "d-9").forEach { id ->
                val stored = stored(id, textOf(id, department = "boom"))
                val snapshot = stored.copyWith(appendId = kernel.streamAt(stored.ref, 1)!!.appendId)
                snapshots.save(snapshot)
                assertThrows<IllegalStateException> { reads.latest(snapshot.ref) }
                // A snapshot at the version, which its stream proves: read as the latest is.
                assertThrows<IllegalStateException> { reads.latest(snapshot.ref, minVersion = 1) }
            }
            // Another aggregate of the type is read as before.
            latest(stored("d-11")).assert().isEqualTo(mapOf("department" to "LEGAL"))
        }

    @Test
    fun `a derivation that throws on the state at the head fails its reads, not those of an earlier version`():
        Unit = runBlocking {
        // Committed by a release whose derivation took the department, the snapshot at its head with what that
        // release stored: this release's derivation throws on the state.
        val ref = documents.type.ref("t", "d-10")
        kernel.execute(documents, Command("c-d-10", "r-d-10", ref, Move("legal"), scope = Scope("alice")))
        val boom = EventStreamRecord(
            ref = ref,
            version = 2,
            commandId = "c-d-10-2",
            requestId = "r-d-10-2",
            commandType = "office.document.Move",
            commitTime = 2L,
            events = listOf(codec.encode(documents, Moved("boom"))),
            scope = Scope("alice"),
        )
        check(log.append(boom) is AppendOutcome.Committed)
        val text = textOf("d-10", department = "boom")
        val snapshot = codec.snapshotOf(
            documents,
            ref,
            text,
            2,
            Scope("alice"),
            1L,
            2L,
            appendId = boom.appendId,
            access = mapOf("department" to "legal"),
            leftOut = emptySet(),
        )
        // The latest state, the snapshot, the same state caught up with the log (the head a read of the history is
        // checked on, #7645), and the version itself replayed derive their attributes now: each read fails.
        snapshots.save(snapshot)
        assertThrows<IllegalStateException> { reads.latest(ref) }
        assertThrows<IllegalStateException> { reads.caughtUp(ref) }
        assertThrows<IllegalStateException> { reads.at(ref, 2) }
        // A version the derivation does not throw on is read as before.
        reads.at(ref, 1)!!.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
    }

    @Test
    fun `a model that declares no access attribute decodes no state, and keeps what its snapshot stored`(): Unit =
        runBlocking {
            val ref = notes.type.ref("t", "n-1")
            kernel.execute(notes, Command("c-n", "r-n", ref, Write("hello"), scope = Scope("alice")))
            val text = """{"id":"n-1","text":"hello"}"""
            snapshots.save(
                codec.snapshotOf(
                    notes,
                    ref,
                    text,
                    1,
                    Scope("alice"),
                    1L,
                    1L,
                    appendId = "append-1",
                    access = emptyMap(),
                    leftOut = emptySet(),
                ),
            )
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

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

package me.ahoo.wow.consumer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** Verifies [AcmeSnapshotStore] mirrors `retract` to its [InMemoryQueryStorage] and serves `committedAfter`. */
class AcmeSnapshotRetractTest {
    private val type = AggregateType("shop", "order")

    private fun snapshot(id: String, version: Int, lastEventTime: Long = 1_000L + version) = SnapshotRecord.of(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"id":"$id","v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = lastEventTime,
        epoch = 1,
        appendId = "append-$id-$version",
    )

    @Test
    fun `retract updates or deletes mirrored query rows and committedAfter filters by lastEventTime`(): Unit =
        runBlocking {
            val queries = InMemoryQueryStorage()
            val store = AcmeSnapshotStore(queries)
            val a = snapshot("a", 6, lastEventTime = 6_000L)
            val b = snapshot("b", 4, lastEventTime = 4_000L)
            store.save(a)
            store.save(b)

            store.rebuilds.committedAfter(type, 4_000L, limit = 10).assert().containsExactly(a.ref)

            store.rebuilds.markStale(a.ref).assert().isTrue()
            val tagA = checkNotNull(store.load(a.ref)).tag
            store.rebuilds.retract(a.ref, tagA, snapshot("a", 3, lastEventTime = 3_000L)).assert().isTrue()
            queries.records(type).first { it.path("aggregateId").stringValue() == "a" }
                .path("version").intValue().assert().isEqualTo(3)

            store.rebuilds.markStale(b.ref).assert().isTrue()
            val tagB = checkNotNull(store.load(b.ref)).tag
            store.rebuilds.retract(b.ref, tagB, null).assert().isTrue()
            queries.records(type).map { it.path("aggregateId").stringValue() }.assert().containsExactly("a")
        }

    @Test
    fun `the queries end with what is stored, whichever order a save and a retract at once took`(): Unit = runBlocking {
        val queries = InMemoryQueryStorage()
        val store = AcmeSnapshotStore(queries)
        repeat(RACES) { race ->
            val id = "raced-$race"
            // Every other race removes the row, the save then being the aggregate's new first version.
            val (older, saved) = if (race % 2 == 0) snapshot(id, 2) to snapshot(id, 7) else null to snapshot(id, 1)
            store.save(snapshot(id, 5))
            store.rebuilds.markStale(saved.ref).assert().isTrue()
            val stale = checkNotNull(store.load(saved.ref)).tag

            listOf(
                async(Dispatchers.Default) { store.rebuilds.retract(saved.ref, stale, older) },
                async(Dispatchers.Default) { store.save(saved) },
            ).awaitAll()

            queries.records(type).filter { it.path("aggregateId").stringValue() == id }
                .map { it.path("version").intValue() }
                .assert().describedAs(id).isEqualTo(listOfNotNull(store.load(saved.ref)?.version))
        }
    }

    /** A store whose writes run [beforeCopy] right before they copy their snapshot to [queries]. */
    private val queries = InMemoryQueryStorage()
    private var beforeCopy: () -> Unit = {}
    private val held = AcmeSnapshotStore(queries) { beforeCopy() }

    private fun copiedVersions(ref: AggregateRef): List<Int> =
        queries.records(type).filter { it.path("aggregateId").stringValue() == ref.id }
            .map { it.path("version").intValue() }

    /**
     * Runs [first] and, when it is about to copy its snapshot, [second] on a thread of its own; [first] goes on once
     * [second] has ended or waits for the ref [first] writes. So the two always meet at the copy, however they run.
     * Neither is waited for longer than [WAIT_MILLIS].
     */
    private fun meetAtTheCopy(first: suspend () -> Unit, second: suspend () -> Unit) {
        val failed = AtomicReference<Throwable>()
        val other = Thread { runBlocking { second() } }
        // One that never ends fails the test, and does not keep the JVM.
        other.isDaemon = true
        other.setUncaughtExceptionHandler { _, failure -> failed.set(failure) }
        beforeCopy = {
            // Only the first write is held: the other copies as it comes.
            beforeCopy = {}
            other.start()
            spinUntil("the second write ended, or waits for the ref the first writes") {
                other.state == Thread.State.TERMINATED || other.waitsForARef()
            }
        }
        runBlocking { first() }
        other.join(WAIT_MILLIS)
        other.isAlive.assert().describedAs("the second write still runs after $WAIT_MILLIS ms").isFalse()
        other.state.assert().describedAs("the first write copies its snapshot").isEqualTo(Thread.State.TERMINATED)
        failed.get().assert().isNull()
    }

    /** Spins until [met] holds; fails once [WAIT_MILLIS] have passed without [what]. */
    private inline fun spinUntil(what: String, met: () -> Boolean) {
        val started = System.nanoTime()
        while (!met()) {
            if (System.nanoTime() - started > WAIT_MILLIS * NANOS_PER_MILLI) {
                throw AssertionError("Not within $WAIT_MILLIS ms: $what.")
            }
            Thread.onSpinWait()
        }
    }

    /** Whether this thread is blocked in a write of a map's entry, which another thread is writing. */
    private fun Thread.waitsForARef(): Boolean =
        state == Thread.State.BLOCKED && stackTrace.any { it.className == ConcurrentHashMap::class.java.name }

    @Test
    fun `a retract that deletes a snapshot whose save is about to copy it leaves no row in the queries`() {
        val saved = snapshot("held", 6)
        meetAtTheCopy(
            first = { held.save(saved).written.assert().isTrue() },
            second = {
                held.rebuilds.markStale(saved.ref).assert().isTrue()
                val stale = checkNotNull(held.load(saved.ref)).tag
                held.rebuilds.retract(saved.ref, stale, null).assert().isTrue()
            },
        )
        runBlocking { held.load(saved.ref) }.assert().isNull()
        queries.records(type).assert().isEmpty()
    }

    @Test
    fun `the queries end with what is stored, whichever two writes meet where the first copies its snapshot`() {
        val writes = mapOf<String, suspend (AggregateRef) -> Unit>(
            "save" to { held.save(snapshot(it.id, 7)) },
            "rewrite" to { ref -> stale(ref)?.let { held.rebuilds.rewrite(it, it.tag) } },
            "retract" to { ref -> stale(ref)?.let { held.rebuilds.retract(ref, it.tag, snapshot(ref.id, 3)) } },
            "delete" to { ref -> stale(ref)?.let { held.rebuilds.retract(ref, it.tag, null) } },
        )
        for ((firstName, first) in writes) {
            for ((secondName, second) in writes) {
                val stored = snapshot("$firstName-$secondName", 6)
                runBlocking { held.save(stored) }
                meetAtTheCopy({ first(stored.ref) }, { second(stored.ref) })
                copiedVersions(stored.ref).assert().describedAs(stored.ref.id)
                    .isEqualTo(listOfNotNull(runBlocking { held.load(stored.ref) }?.version))
            }
        }
    }

    /** The snapshot of [ref] marked stale, as a rebuild reads it right before it writes; null when it is gone. */
    private suspend fun stale(ref: AggregateRef): SnapshotRecord? {
        held.rebuilds.markStale(ref)
        return held.load(ref)
    }

    @Test
    fun `a save racing a retract that deletes the snapshot leaves no ghost row in queries`(): Unit = runBlocking {
        val queries = InMemoryQueryStorage()
        val store = AcmeSnapshotStore(queries)
        repeat(DELETE_RACES) { race ->
            val id = "delete-raced-$race"
            val saved = snapshot(id, 6)
            val saveJob = async(Dispatchers.Default) { store.save(saved) }
            val retractJob = async(Dispatchers.Default) {
                spinUntil("the save of $id is stored") { store.load(saved.ref) != null }
                if (store.rebuilds.markStale(saved.ref)) {
                    val stale = store.load(saved.ref)?.tag
                    if (stale != null) {
                        store.rebuilds.retract(saved.ref, stale, null)
                    }
                }
            }
            listOf(saveJob, retractJob).awaitAll()
            queries.records(type).filter { it.path("aggregateId").stringValue() == id }
                .map { it.path("version").intValue() }
                .assert().describedAs(id).isEqualTo(listOfNotNull(store.load(saved.ref)?.version))
        }
    }

    private companion object {
        const val RACES = 200
        const val DELETE_RACES = 2000

        /** How long a write is waited for, thousands of times what one takes. */
        const val WAIT_MILLIS = 5_000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

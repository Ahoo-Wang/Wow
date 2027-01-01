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

package me.ahoo.wow.postgres.snapshot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * A new first snapshot saved while a retract deletes the row ahead of a restored log. The save is two statements, an
 * upsert and a settle over the row that refused it, so the delete may come between them: whatever the order, the save
 * either inserts its snapshot, or was refused by the stale row, before it was deleted, and says so
 * ([SnapshotSaveOutcome.RefusedPending]). It never answers [SnapshotSaveOutcome.Refused] and leaves no row.
 */
class PostgresSnapshotRetractRaceTest {
    private val context = PostgresFixture.newContext("retract-race")
    private val type = AggregateType(context, "order")

    /** The store of the node that retracts. */
    private val retracting = PostgresFixture.snapshotStore(context)

    private fun snapshot(ref: AggregateRef, version: Int, state: String = """{"v":$version}""") = SnapshotRecord(
        ref = ref,
        version = version,
        schemaFingerprint = "fp",
        state = state,
        firstEventTime = 1_000L,
        lastEventTime = 1_000L + version,
        epoch = 1,
        appendId = "append-$version",
    )

    /** Stores version 10 of [ref], marked stale, and gives the tag a retract of it names. */
    private suspend fun ahead(ref: AggregateRef): SnapshotTag {
        retracting.save(snapshot(ref, 10)).assert().isEqualTo(SnapshotSaveOutcome.Written)
        retracting.markStale(ref).assert().isTrue()
        return checkNotNull(retracting.load(ref)).tag
    }

    /** A store whose first settle is sent once [between] returned: after the upsert before it committed. */
    private fun interrupted(between: suspend () -> Unit): PostgresSnapshotStore {
        val once = AtomicBoolean()
        val dataSource = beforeSettles(PostgresFixture.dataSource) {
            if (once.compareAndSet(false, true)) runBlocking { between() }
        }
        return PostgresSnapshotStore(dataSource, context)
    }

    /** [target], each settle statement prepared once [before] has returned, on the thread that prepares it. */
    private fun beforeSettles(target: DataSource, before: () -> Unit): DataSource {
        fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                val sql = args?.firstOrNull() as? String
                if (method.name == "prepareStatement" && sql != null && "FOR UPDATE OF locked" in sql) before()
                val result = try {
                    method.invoke(delegate, *(args.orEmpty()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
                if (method.name == "getConnection") proxy(Connection::class.java, result as Connection) else result
            },
        )
        return proxy(DataSource::class.java, target)
    }

    @Test
    fun `a save whose row is deleted before it settles inserts its snapshot`(): Unit = runBlocking {
        val ref = type.ref("tenant", "single")
        val tag = ahead(ref)
        val store = interrupted { retracting.retract(ref, tag, null).assert().isTrue() }

        store.save(snapshot(ref, 1)).assert().isEqualTo(SnapshotSaveOutcome.Written)

        checkNotNull(retracting.load(ref)).tag.assert().isEqualTo(SnapshotTag(1, 1, "fp", null))
    }

    @Test
    fun `a batch run again in autocommit inserts a snapshot whose row is deleted before it settles`(): Unit =
        runBlocking {
            val ref = type.ref("tenant", "batch")
            val tag = ahead(ref)
            val store = interrupted { retracting.retract(ref, tag, null).assert().isTrue() }
            // Its type comes first, so the batch's transaction fails on its value before it reaches the other's row.
            val refused = snapshot(
                AggregateType(context, "broken").ref("tenant", "nul"),
                version = 1,
                state = """{"name":"a\u0000b"}""",
            )

            val outcomes = store.saveAll(listOf(snapshot(ref, 1), refused))

            outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
            outcomes[1].assert().isInstanceOf(SnapshotSaveOutcome.Failed::class.java)
            checkNotNull(retracting.load(ref)).tag.assert().isEqualTo(SnapshotTag(1, 1, "fp", null))
        }

    @Test
    fun `a save and a retract at once leave the new snapshot, or no row the save was told is pending`(): Unit =
        runBlocking {
            val saving = PostgresFixture.snapshotStore(context)
            repeat(RACES) { race ->
                val ref = type.ref("tenant", "raced-$race")
                val tag = ahead(ref)
                val first = snapshot(ref, 1)
                // Alone, in autocommit, and as a batch, in one transaction.
                val saved = async(Dispatchers.IO) {
                    if (race % 2 == 0) saving.save(first) else saving.saveAll(listOf(first)).single()
                }
                val retracted = async(Dispatchers.IO) { retracting.retract(ref, tag, null) }

                val outcome = saved.await()
                // A save refused over the stale row leaves its tag as it was, so the retract always finds it.
                retracted.await().assert().describedAs("race $race").isTrue()
                (outcome to retracting.load(ref)?.version).assert().describedAs("race $race")
                    .isIn(SnapshotSaveOutcome.Written to 1, SnapshotSaveOutcome.RefusedPending to null)
            }
        }

    @Test
    fun `a save its row refuses leaves that row as it was, alone and in a batch`(): Unit = runBlocking {
        val ref = type.ref("tenant", "kept")
        val kept = snapshot(ref, 3)
        retracting.save(kept).assert().isEqualTo(SnapshotSaveOutcome.Written)
        val inserted = snapshot(type.ref("tenant", "inserted"), 1)

        retracting.save(snapshot(ref, 2)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        retracting.saveAll(listOf(snapshot(ref, 1), inserted)).assert()
            .containsExactly(SnapshotSaveOutcome.Refused, SnapshotSaveOutcome.Written)

        checkNotNull(retracting.load(ref)).tag.assert().isEqualTo(kept.tag)
    }

    private companion object {
        const val RACES = 100
    }
}

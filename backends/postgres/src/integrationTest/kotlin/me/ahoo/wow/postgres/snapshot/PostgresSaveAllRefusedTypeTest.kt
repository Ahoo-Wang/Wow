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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy
import java.sql.SQLTransientConnectionException
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * #7898: a batch whose one aggregate type's table the store refuses (missing under `ddl: validate`) fails that type's
 * snapshots alone, each as its save would, and the other types' are written; PostgreSQL unavailable still fails the
 * whole call.
 */
class PostgresSaveAllRefusedTypeTest {
    @Test
    fun `a batch fails the refused type's snapshots alone and writes the others`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("refused")
        val served = AggregateType(context, "order")
        val forgotten = AggregateType(context, "refund")
        // A migration made order's table and forgot refund's.
        PostgresFixture.snapshotStore(context).save(snapshot(served, "made", 1))
        val store = PostgresSnapshotStore(PostgresFixture.dataSource, context, ddl = Ddl.VALIDATE)
        val alone = assertThrows<IllegalStateException> { runBlocking { store.save(snapshot(forgotten, "x", 1)) } }

        // The refused ref twice: in the first round and the second, both answered by the one refusal.
        val batch = listOf(snapshot(served, "a", 1), snapshot(forgotten, "a", 1), snapshot(served, "b", 1))
            .plus(snapshot(forgotten, "a", 2))
        val outcomes = store.saveAll(batch)

        outcomes.size.assert().isEqualTo(batch.size)
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        outcomes[2].assert().isEqualTo(SnapshotSaveOutcome.Written)
        listOf(outcomes[1], outcomes[3]).forEach { outcome ->
            val cause = (outcome as SnapshotSaveOutcome.Failed).cause
            cause.assert().isInstanceOf(IllegalStateException::class.java)
            cause.message.assert().isEqualTo(alone.message)
        }
        store.load(batch[0].ref).assert().isNotNull()
        store.load(batch[2].ref).assert().isNotNull()
    }

    @Test
    fun `a batch whose type check finds PostgreSQL unavailable still fails the whole call`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("refused")
        val served = AggregateType(context, "order")
        PostgresFixture.snapshotStore(context).save(snapshot(served, "made", 1))
        // Only the first connection fails, the one that makes sure of the type's table: the guard alone throws.
        val failed = AtomicBoolean()
        val type = DataSource::class.java
        val firstFails = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            if (method.name == "getConnection" && failed.compareAndSet(false, true)) {
                throw SQLTransientConnectionException("no connection")
            }
            method.invoke(PostgresFixture.dataSource, *args.orEmpty())
        } as DataSource
        val store = PostgresSnapshotStore(firstFails, context, ddl = Ddl.VALIDATE)
        assertThrows<StorageUnavailableException> { runBlocking { store.saveAll(listOf(snapshot(served, "a", 1))) } }
    }

    @Test
    fun `a batch of only refused types is answered without a connection for the write`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("refused")
        val forgotten = AggregateType(context, "refund")
        // The registry exists (order's tables were made): the refusal is refund's missing table.
        PostgresFixture.snapshotStore(context).save(snapshot(AggregateType(context, "order"), "made", 1))
        val validating = PostgresSnapshotStore(PostgresFixture.dataSource, context, ddl = Ddl.VALIDATE)
        val alone = assertThrows<IllegalStateException> { runBlocking { validating.save(snapshot(forgotten, "x", 1)) } }
        // The first connection makes sure of refund's tables and finds them missing; any later one fails.
        val handedOut = AtomicBoolean()
        val type = DataSource::class.java
        val firstOnly = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            if (method.name == "getConnection" && !handedOut.compareAndSet(false, true)) {
                throw SQLTransientConnectionException("no connection")
            }
            method.invoke(PostgresFixture.dataSource, *args.orEmpty())
        } as DataSource
        val store = PostgresSnapshotStore(firstOnly, context, ddl = Ddl.VALIDATE)
        val outcomes = store.saveAll(listOf(snapshot(forgotten, "a", 1), snapshot(forgotten, "b", 1)))
        outcomes.forEach { outcome ->
            (outcome as SnapshotSaveOutcome.Failed).cause.message.assert().isEqualTo(alone.message)
        }
    }

    private fun snapshot(type: AggregateType, id: String, version: Int) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fingerprint-1",
        state = """{"id":"$id"}""",
        firstEventTime = 1_000L,
        lastEventTime = 2_000L,
    )
}

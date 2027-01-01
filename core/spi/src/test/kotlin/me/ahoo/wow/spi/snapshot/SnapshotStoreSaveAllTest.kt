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

package me.ahoo.wow.spi.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** [SnapshotStore.saveAll]'s default: each saved alone, its failure its own, but for a fatal error of the JVM. */
class SnapshotStoreSaveAllTest {
    private val type = AggregateType("shop", "counter")
    private val a = snapshotOf("a")
    private val b = snapshotOf("b")

    private fun snapshotOf(id: String): SnapshotRecord =
        SnapshotRecord(type.ref("t", id), 1, "f", "{}", firstEventTime = 0, lastEventTime = 0, appendId = "append-1")

    /** A store whose save of `a` throws [failure]. */
    private class Failing(private val failure: Throwable) : SnapshotStore {
        override val rebuilds: SnapshotRebuildStore get() = error("unused")

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            if (snapshot.ref.id == "a") throw failure
            return SnapshotSaveOutcome.Written
        }

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = null
    }

    @Test
    fun `a failure, a stack overflow in it included, is its snapshot's alone`(): Unit = runBlocking {
        listOf(
            IllegalStateException("refused"),
            IllegalStateException("refused", StackOverflowError("nested")),
        ).forEach { failure ->
            val outcomes = Failing(failure).saveAll(listOf(a, b))
            (outcomes[0] as SnapshotSaveOutcome.Failed).cause.assert().isSameAs(failure)
            outcomes[1].assert().isEqualTo(SnapshotSaveOutcome.Written)
        }
    }

    @Test
    fun `a fatal error in a save's failure is thrown, no snapshot's failure`() {
        val fatal = OutOfMemoryError("not really")
        listOf(
            IllegalStateException("wrapped", fatal),
            IllegalStateException("outer").apply { addSuppressed(fatal) },
        ).forEach { failure ->
            assertThrows<OutOfMemoryError> { runBlocking { Failing(failure).saveAll(listOf(a, b)) } }
                .assert().isSameAs(fatal)
        }
    }

    @Test
    fun `a cancellation is thrown as it is, whatever caused it`() {
        val cancelled = CancellationException("stopped").apply { initCause(OutOfMemoryError("The parent's.")) }
        assertThrows<CancellationException> { runBlocking { Failing(cancelled).saveAll(listOf(a, b)) } }
            .assert().isSameAs(cancelled)
    }
}

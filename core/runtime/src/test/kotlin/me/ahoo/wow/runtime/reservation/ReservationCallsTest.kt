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

package me.ahoo.wow.runtime.reservation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a reserved key costs, in calls of the store, each a round trip and a write lock where it writes (#10977). A call
 * more here is one more for every command that reserves a key.
 */
class ReservationCallsTest {
    data class Take(val key: String)
    data class Give(val key: String)
    data class Changed(val key: String)

    class Holder

    private val model = aggregate<Holder>("shop", "holder") {
        initial { Holder() }
        decideSuspending<Take>(Creation.ALLOWED) { _, body ->
            if (reserve(KEYS, body.key)) Decision.events(Changed(body.key)) else Decision.reject("taken", body.key)
        }
        decide<Give> { _, body ->
            release(KEYS, body.key)
            Decision.events(Changed(body.key))
        }
        evolve<Changed> { }
    }

    private class Counted(private val delegate: ReservationStore) : ReservationStore {
        private val calls = CopyOnWriteArrayList<String>()

        /** The calls since this was last asked. */
        fun taken(): List<String> = calls.toList().also { calls.clear() }

        override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
            calls += if (majority) "read majority" else "read"
            return delegate.read(scope, digest, majority)
        }

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
            calls += if (before == null) "insert" else if (after == null) "delete" else "update"
            return delegate.replace(scope, digest, before, after)
        }
    }

    private val rows = InMemoryReservationStore()
    private val kernels = Counted(rows)
    private val subscriptions = Counted(rows)
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log, reservations = kernels)
    private var sequence = 0

    private suspend fun execute(id: String, body: Any): CommandOutcome {
        val n = ++sequence
        return kernel.execute(model, Command("c-$n", "r-$n", model.type.ref("t", id), body))
    }

    private suspend fun committed(id: String, body: Any) =
        execute(id, body).assert().isInstanceOf(CommandOutcome.Committed::class.java)

    /** The calls of the `reservation` subscription for every entry of the log after those [checkpoints] are past. */
    private suspend fun settling(checkpoints: InMemoryCheckpointStore): List<String> {
        val runtime = SubscriptionRuntime(
            testGroup("shop"),
            log,
            checkpoints,
            InMemoryFailureLedger(),
            listOf(ReservationSubscription("shop", KeyReservations(subscriptions, log)).subscription),
            testOptions(),
        )
        try {
            runtime.start(setOf(0))
            val head = log.head(0)
            eventually { checkpoints.list(testGroup("shop")).singleOrNull()?.position == head }
        } finally {
            runtime.stop()
        }
        return subscriptions.taken()
    }

    @Test
    fun `each change of a key takes the calls it needs and no more`(): Unit = runBlocking {
        val checkpoints = InMemoryCheckpointStore()
        // A free key: one call, and none once the stream committed.
        committed("a", Take("k"))
        kernels.taken().assert().containsExactly("insert")
        // Another's, while it is held and once it is confirmed.
        execute("b", Take("k")).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        kernels.taken().assert().containsExactly("insert", "read")
        // Its confirmation: one write.
        settling(checkpoints).assert().containsExactly("read", "update")
        execute("b", Take("k")).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        kernels.taken().assert().containsExactly("insert", "read")
        // The entry delivered again writes nothing.
        settling(InMemoryCheckpointStore()).assert().containsExactly("read", "read majority")
        // Its owner's own key.
        committed("a", Take("k"))
        kernels.taken().assert().containsExactly("insert", "read", "update")
        settling(checkpoints).assert().containsExactly("read", "update")
        // A release, which the kernel applies once it committed, and the subscription finds applied in one majority read.
        committed("a", Give("k"))
        kernels.taken().assert().containsExactly("read", "delete")
        settling(checkpoints).assert().containsExactly("read majority")
    }

    @Test
    fun `a release whose node died is the subscription's, in one majority read and one delete`(): Unit = runBlocking {
        val checkpoints = InMemoryCheckpointStore()
        committed("a", Take("k"))
        settling(checkpoints)
        val dying = Kernel(log, reservations = CrashingAfterAppend(rows))
        dying.execute(model, Command("c-d", "r-d", model.type.ref("t", "a"), Give("k")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        settling(checkpoints).assert().containsExactly("read majority", "delete")
        rows.rows().assert().isEmpty()
    }

    @Test
    fun `another aggregate takes a confirmed key right after Committed without waiting for the subscription`(): Unit =
        runBlocking {
            val checkpoints = InMemoryCheckpointStore()
            committed("a", Take("k"))
            settling(checkpoints)
            committed("a", Give("k"))
            // Without running the subscription again, `b` can take the released key immediately.
            committed("b", Take("k"))
            settling(checkpoints)
            val scope = ReservationScope.of(model.type, "t", KEYS)
            ReservationRows(rows).read(scope, scope.digestOf("k"))!!.conf!!.owner
                .assert().isEqualTo(model.type.ref("t", "b"))
        }

    @Test
    fun `a subscription release that loses a race with the kernel's delete retries with a second majority read`(): Unit =
        runBlocking {
            val checkpoints = InMemoryCheckpointStore()
            committed("a", Take("k"))
            settling(checkpoints)

            val subReadRow = CompletableDeferred<Unit>()
            val kernelDeleted = CompletableDeferred<Unit>()
            val gatedKernelStore = object : ReservationStore by kernels {
                override suspend fun replace(
                    scope: ReservationScope,
                    digest: String,
                    before: String?,
                    after: String?,
                ): Boolean {
                    subReadRow.await()
                    return kernels.replace(scope, digest, before, after).also { kernelDeleted.complete(Unit) }
                }
            }
            val gatedSubStore = object : ReservationStore by subscriptions {
                override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? =
                    subscriptions.read(scope, digest, majority).also {
                        if (majority && it != null) subReadRow.complete(Unit)
                    }

                override suspend fun replace(
                    scope: ReservationScope,
                    digest: String,
                    before: String?,
                    after: String?,
                ): Boolean {
                    kernelDeleted.await()
                    return subscriptions.replace(scope, digest, before, after)
                }
            }

            kernels.taken()
            subscriptions.taken()
            val racingKernel = Kernel(log, reservations = gatedKernelStore)
            val commitJob = async {
                racingKernel.execute(model, Command("c-r", "r-r", model.type.ref("t", "a"), Give("k")))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            // Wait until the release stream is in the log, then drive the subscription while the kernel's delete waits.
            eventually { log.head(0) == 2L }
            val runtime = SubscriptionRuntime(
                testGroup("shop"),
                log,
                checkpoints,
                InMemoryFailureLedger(),
                listOf(ReservationSubscription("shop", KeyReservations(gatedSubStore, log)).subscription),
                testOptions(),
            )
            try {
                runtime.start(setOf(0))
                commitJob.await()
                eventually { checkpoints.list(testGroup("shop")).singleOrNull()?.position == 2L }
            } finally {
                runtime.stop()
            }
            kernels.taken().assert().containsExactly("read", "delete")
            subscriptions.taken().assert().containsExactly("read majority", "delete", "read majority")
            rows.rows().assert().isEmpty()
        }

    private companion object {
        const val KEYS = "holder.key"
    }
}

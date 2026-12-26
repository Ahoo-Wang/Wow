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

package me.ahoo.wow.mongo.reservation

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClients
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * #10714: a commit that releases a key is released at once by the kernel so the key is normally free immediately after
 * [CommandOutcome.Committed], and then visited by `wow.reservation` with `majority = true` (whose `majority = true`
 * wiring is pinned in `ReservationCallsTest`, since `:mongo` does not depend on `:runtime`). Starting the majority
 * release directly from a majority (`linearizable`) read eliminates the redundant plain `find` pass on both the
 * healthy sequential path and the concurrent tail harness, verified deterministically via MongoDB's [CommandListener].
 */
class MongoReleaseConflictsTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Unregister(val name: String)
    data class Unregistered(val name: String)
    data class Rename(val oldName: String, val newName: String)
    data class Renamed(val oldName: String, val newName: String)

    class User

    private val kernelStore = MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE)

    /** Deterministic wire-command counter for the subscription's dedicated [MongoReservationStore]. */
    private class CommandCounts : CommandListener {
        private val plain = AtomicLong()
        private val linearizable = AtomicLong()
        private val deletes = AtomicLong()
        private val updates = AtomicLong()
        private val nonMajorityWrites = AtomicInteger()

        @Volatile
        private var recording = false

        fun startRecording() {
            plain.set(0)
            linearizable.set(0)
            deletes.set(0)
            updates.set(0)
            nonMajorityWrites.set(0)
            recording = true
        }

        fun stopRecording(): Recorded {
            recording = false
            return Recorded(
                plainFinds = plain.get(),
                linearizableFinds = linearizable.get(),
                deletes = deletes.get(),
                updates = updates.get(),
                nonMajorityWrites = nonMajorityWrites.get(),
            )
        }

        override fun commandStarted(event: CommandStartedEvent) {
            if (!recording) return
            val cmd = event.command
            when (event.commandName) {
                "find" -> {
                    val collection = cmd.getString("find", null)?.value ?: return
                    if (!collection.startsWith(RESERVATION_PREFIX)) return
                    val level = cmd.getDocument("readConcern", null)?.getString("level", null)?.value
                    if (level == "linearizable") linearizable.incrementAndGet() else plain.incrementAndGet()
                }
                "delete" -> {
                    val collection = cmd.getString("delete", null)?.value ?: return
                    if (!collection.startsWith(RESERVATION_PREFIX)) return
                    deletes.incrementAndGet()
                    checkMajorityWrite(cmd)
                }
                "update" -> {
                    val collection = cmd.getString("update", null)?.value ?: return
                    if (!collection.startsWith(RESERVATION_PREFIX)) return
                    updates.incrementAndGet()
                    checkMajorityWrite(cmd)
                }
            }
        }

        private fun checkMajorityWrite(cmd: org.bson.BsonDocument) {
            val w = cmd.getDocument("writeConcern", null)?.get("w")
            if (w == null || !w.isString || w.asString().value != "majority") {
                nonMajorityWrites.incrementAndGet()
            }
        }
    }

    private data class Recorded(
        val plainFinds: Long,
        val linearizableFinds: Long,
        val deletes: Long,
        val updates: Long,
        val nonMajorityWrites: Int,
    )

    private fun withRecordedStore(block: suspend (MongoReservationStore, CommandCounts) -> Unit) {
        val counts = CommandCounts()
        val settings = MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
            .addCommandListener(counts)
            .build()
        MongoClients.create(settings).use { client ->
            val recordedStore = MongoReservationStore(client, MongoLogFixture.DATABASE)
            runBlocking { block(recordedStore, counts) }
        }
    }

    private fun model(tag: String) = aggregate<User>(MongoLogFixture.newContext("rel_$tag"), "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            check(reserve(NAMES, body.name))
            Decision.events(Registered(body.name))
        }
        decide<Unregister> { _, body ->
            release(NAMES, body.name)
            Decision.events(Unregistered(body.name))
        }
        decideSuspending<Rename> { _, body ->
            release(NAMES, body.oldName)
            check(reserve(NAMES, body.newName))
            Decision.events(Renamed(body.oldName, body.newName))
        }
        evolve<Registered> { }
        evolve<Unregistered> { }
        evolve<Renamed> { }
    }

    /** Hands each stream to the subscription the moment it committed, before the kernel's afterAppend runs. */
    private class Tailed(private val delegate: EventLog, private val tail: Channel<EventStreamRecord>) :
        EventLog by delegate {
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            delegate.append(stream, transport).also {
                if (it is AppendOutcome.Committed) tail.send(stream)
            }
    }

    private suspend fun seedConfirmed(
        rawLog: EventLog,
        model: AggregateModel<User>,
        scope: ReservationScope,
        prefix: String,
    ) = coroutineScope {
        val keys = KeyReservations(kernelStore, rawLog)
        val setupKernel = Kernel(rawLog, reservations = kernelStore)
        (0..COMMANDS).chunked((COMMANDS + 1) / LANES + 1).map { lane ->
            launch(Dispatchers.IO) {
                for (n in lane) {
                    val outcome = setupKernel.execute(
                        model,
                        Command("reg-$n", "req-reg-$n", model.type.ref("t", "u-$n"), Register("$prefix-$n")),
                    ) as CommandOutcome.Committed
                    val changes = outcome.stream.keyChanges!!
                    keys.confirm(
                        scope,
                        changes.reserved.single(),
                        outcome.stream.ref,
                        outcome.stream.version,
                        changes.hold!!,
                    ).lost.assert().isFalse()
                }
            }
        }.joinAll()
    }

    /**
     * Runs [COMMANDS] delete-only releases where [releaseOnTail] represents the subscription's release call.
     * Passing `concurrentSubscription = false` runs the subscription strictly after the kernel finishes (healthy path).
     */
    private suspend fun measureDelete(
        tag: String,
        counts: CommandCounts,
        concurrentSubscription: Boolean,
        releaseOnTail: suspend (ReservationScope, String, AggregateRef, Int) -> Unit,
    ): Recorded = coroutineScope {
        val tail = Channel<EventStreamRecord>(Channel.UNLIMITED)
        val rawLog = InMemoryEventLog(partitions = 4)
        val model = model(tag)
        val scope = ReservationScope.of(model.type, "t", NAMES)
        seedConfirmed(rawLog, model, scope, "name")

        val kernel = Kernel(Tailed(rawLog, tail), reservations = kernelStore)
        suspend fun unregister(n: Int) {
            kernel.execute(
                model,
                Command("unreg-$n", "req-unreg-$n", model.type.ref("t", "u-$n"), Unregister("name-$n")),
            ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        suspend fun subApply(stream: EventStreamRecord) {
            for (key in stream.keyChanges?.released.orEmpty()) {
                releaseOnTail(scope, key.digest, stream.ref, stream.version)
            }
        }
        // Warm up collection format/ensure cache before recording wire commands.
        unregister(0)
        subApply(tail.receive())

        counts.startRecording()
        if (concurrentSubscription) {
            val subscription = launch(Dispatchers.IO) {
                repeat(LANES) { launch { for (stream in tail) subApply(stream) } }
            }
            runInLanes { unregister(it) }
            tail.close()
            subscription.join()
        } else {
            runInLanes { unregister(it) }
            tail.close()
            launch(Dispatchers.IO) {
                repeat(LANES) { launch { for (stream in tail) subApply(stream) } }
            }.join()
        }
        val recorded = counts.stopRecording()
        assertAllReleased(scope, "name")
        recorded
    }

    /** Runs [COMMANDS] concurrent rename commits confirming the new key before releasing the old key. */
    private suspend fun measureRename(
        tag: String,
        subStore: MongoReservationStore,
        counts: CommandCounts,
    ): Recorded = coroutineScope {
        val tail = Channel<EventStreamRecord>(Channel.UNLIMITED)
        val rawLog = InMemoryEventLog(partitions = 4)
        val model = model(tag)
        val scope = ReservationScope.of(model.type, "t", NAMES)
        seedConfirmed(rawLog, model, scope, "old")

        val kernel = Kernel(Tailed(rawLog, tail), reservations = kernelStore)
        val subKeys = KeyReservations(subStore, rawLog)
        suspend fun rename(n: Int) {
            kernel.execute(
                model,
                Command("ren-$n", "req-ren-$n", model.type.ref("t", "u-$n"), Rename("old-$n", "new-$n")),
            ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        suspend fun subApply(stream: EventStreamRecord) {
            val changes = stream.keyChanges ?: return
            for (key in changes.reserved) {
                subKeys.confirm(scope, key, stream.ref, stream.version, changes.hold!!).lost.assert().isFalse()
            }
            for (key in changes.released) {
                subKeys.release(scope, key.digest, stream.ref, stream.version, majority = true)
            }
        }
        rename(0)
        subApply(tail.receive())

        counts.startRecording()
        val subscription = launch(Dispatchers.IO) {
            repeat(LANES) { launch { for (stream in tail) subApply(stream) } }
        }
        runInLanes { rename(it) }
        tail.close()
        subscription.join()
        val recorded = counts.stopRecording()
        assertAllReleased(scope, "old")
        val rows = ReservationRows(kernelStore)
        for (n in 0..COMMANDS) {
            rows.read(scope, scope.digestOf("new-$n"))!!.conf!!.owner.assert().isEqualTo(model.type.ref("t", "u-$n"))
        }
        recorded
    }

    /** The replaced plain-then-majority release loop (`listOf(false, true)`) used as the exact before-fix control. */
    private suspend fun replacedPlainThenMajorityRelease(
        store: MongoReservationStore,
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
    ) {
        repeat(RETRY_ATTEMPTS) { tried ->
            if (tried > 0) delay(Random.nextLong(1, MAX_PAUSE_MILLIS + 1))
            var done = true
            for (settled in listOf(false, true)) {
                val text = store.read(scope, digest, settled) ?: continue
                val after = ReservationRow.of(scope, text).released(owner, version)
                if (after != text) {
                    if (store.replace(scope, digest, text, after)) return
                    done = false
                    break
                }
            }
            if (done) return
        }
        error("Replaced plain-then-majority release exhausted retries for $owner@$version.")
    }

    private suspend fun runInLanes(action: suspend (Int) -> Unit) = coroutineScope {
        (1..COMMANDS).chunked(COMMANDS / LANES).map { lane ->
            launch(Dispatchers.IO) { lane.forEach { action(it) } }
        }.joinAll()
    }

    private suspend fun assertAllReleased(scope: ReservationScope, prefix: String) {
        val rows = ReservationRows(kernelStore)
        for (n in 0..COMMANDS) {
            rows.read(scope, scope.digestOf("$prefix-$n")).assert().isNull()
        }
    }

    @Test
    fun `majority-first release skips plain reads and issues half the reads of the replaced loop`() =
        withRecordedStore { subStore, counts ->
            val rows = ReservationRows(subStore)
            val majorityFirst: suspend (ReservationScope, String, AggregateRef, Int) -> Unit = { s, d, o, v ->
                rows.release(s, d, o, v, majority = true)
            }
            val replacedLoop: suspend (ReservationScope, String, AggregateRef, Int) -> Unit = { s, d, o, v ->
                replacedPlainThenMajorityRelease(subStore, s, d, o, v)
            }

            // Healthy sequential path: kernel already freed each row; majority-first sends 0 plain finds, 1 linearizable
            // find per key, and 0 deletes, whereas the replaced loop sends both a plain and a linearizable find (2x).
            val seqMajority = measureDelete("seq-maj", counts, concurrentSubscription = false, majorityFirst)
            val seqReplaced = measureDelete("seq-old", counts, concurrentSubscription = false, replacedLoop)
            seqMajority.plainFinds.assert().isEqualTo(0L)
            seqMajority.linearizableFinds.assert().isEqualTo(COMMANDS.toLong())
            seqMajority.deletes.assert().isEqualTo(0L)
            seqMajority.updates.assert().isEqualTo(0L)
            seqMajority.nonMajorityWrites.assert().isEqualTo(0)
            seqReplaced.plainFinds.assert().isEqualTo(COMMANDS.toLong())
            seqReplaced.linearizableFinds.assert().isEqualTo(COMMANDS.toLong())
            (seqMajority.plainFinds + seqMajority.linearizableFinds).assert()
                .isEqualTo((seqReplaced.plainFinds + seqReplaced.linearizableFinds) / 2L)

            // Subscription-only release (rows still present, as after a node stop before afterAppend): majority-first
            // uses 0 plain finds, 1 linearizable find and 1 majority-write-concern delete per key.
            val subOnlyModel = model("sub-only")
            val subOnlyScope = ReservationScope.of(subOnlyModel.type, "t", NAMES)
            seedConfirmed(InMemoryEventLog(partitions = 4), subOnlyModel, subOnlyScope, "held")
            val warmOwner = subOnlyModel.type.ref("t", "u-0")
            rows.release(subOnlyScope, subOnlyScope.digestOf("held-0"), warmOwner, version = 2, majority = true)
            counts.startRecording()
            runInLanes { n ->
                rows.release(
                    subOnlyScope,
                    subOnlyScope.digestOf("held-$n"),
                    subOnlyModel.type.ref("t", "u-$n"),
                    version = 2,
                    majority = true,
                )
            }
            val subOnly = counts.stopRecording()
            assertAllReleased(subOnlyScope, "held")
            subOnly.plainFinds.assert().isEqualTo(0L)
            subOnly.linearizableFinds.assert().isEqualTo(COMMANDS.toLong())
            subOnly.deletes.assert().isEqualTo(COMMANDS.toLong())
            subOnly.updates.assert().isEqualTo(0L)
            subOnly.nonMajorityWrites.assert().isEqualTo(0)

            // Concurrent tail harnesses: majority-first never issues plain finds and uses majority writes;
            // the replaced plain-then-majority loop always issues at least COMMANDS plain finds.
            val concReplaced = measureDelete("conc-old", counts, concurrentSubscription = true, replacedLoop)
            val concMajority = measureDelete("conc-maj", counts, concurrentSubscription = true, majorityFirst)
            val concRename = measureRename("conc-ren", subStore, counts)

            concReplaced.plainFinds.assert().isGreaterThanOrEqualTo(COMMANDS.toLong())
            concMajority.plainFinds.assert().isEqualTo(0L)
            concMajority.linearizableFinds.assert().isGreaterThanOrEqualTo(COMMANDS.toLong())
            concMajority.nonMajorityWrites.assert().isEqualTo(0)
            // Rename confirms (1 plain find + 1 update per key) then releases (1 linearizable find, 0 plain finds).
            concRename.linearizableFinds.assert().isGreaterThanOrEqualTo(COMMANDS.toLong())
            concRename.nonMajorityWrites.assert().isEqualTo(0)
        }

    private companion object {
        const val NAMES = "user.name"
        const val RESERVATION_PREFIX = "wow_reservation_"
        const val LANES = 8
        const val COMMANDS = 160
        const val RETRY_ATTEMPTS = 64
        const val MAX_PAUSE_MILLIS = 20L
    }
}

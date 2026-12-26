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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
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
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test

/**
 * #10714: a commit that releases a key is released at once by the kernel so the key is free immediately after
 * [CommandOutcome.Committed], and then visited by the `reservation` subscription with `majority = true`. Starting the
 * subscription's release directly from its majority read avoids a redundant primary read on the healthy path and keeps
 * release write conflicts far below two concurrent plain releasers.
 */
class MongoReleaseConflictsTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Unregister(val name: String)
    data class Unregistered(val name: String)
    data class Rename(val oldName: String, val newName: String)
    data class Renamed(val oldName: String, val newName: String)

    class User

    private val store = MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE)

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

    private fun writeConflicts(): Long = MongoLogFixture.client.getDatabase("admin")
        .runCommand(Document("serverStatus", 1))
        .get("metrics", Document::class.java).get("operation", Document::class.java)
        .let { (it["writeConflicts"] as Number).toLong() }

    private suspend fun seedConfirmed(
        rawLog: EventLog,
        model: AggregateModel<User>,
        scope: ReservationScope,
        prefix: String,
    ) = coroutineScope {
        val keys = KeyReservations(store, rawLog)
        val setupKernel = Kernel(rawLog, reservations = store)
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

    private suspend fun measureDelete(tag: String, concurrentSubscription: Boolean): Long = coroutineScope {
        val tail = Channel<EventStreamRecord>(Channel.UNLIMITED)
        val rawLog = InMemoryEventLog(partitions = 4)
        val model = model(tag)
        val scope = ReservationScope.of(model.type, "t", NAMES)
        seedConfirmed(rawLog, model, scope, "name")

        val kernel = Kernel(Tailed(rawLog, tail), reservations = store)
        val subKeys = KeyReservations(store, rawLog)
        suspend fun unregister(n: Int) {
            kernel.execute(
                model,
                Command("unreg-$n", "req-unreg-$n", model.type.ref("t", "u-$n"), Unregister("name-$n")),
            ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        suspend fun subApply(stream: EventStreamRecord) {
            for (key in stream.keyChanges?.released.orEmpty()) {
                subKeys.release(scope, key.digest, stream.ref, stream.version, majority = true)
            }
        }
        unregister(0)
        subApply(tail.receive())

        val before = writeConflicts()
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
        val counted = writeConflicts() - before
        assertAllReleased(scope, "name")
        counted
    }

    private suspend fun measureRename(tag: String): Long = coroutineScope {
        val tail = Channel<EventStreamRecord>(Channel.UNLIMITED)
        val rawLog = InMemoryEventLog(partitions = 4)
        val model = model(tag)
        val scope = ReservationScope.of(model.type, "t", NAMES)
        seedConfirmed(rawLog, model, scope, "old")

        val kernel = Kernel(Tailed(rawLog, tail), reservations = store)
        val subKeys = KeyReservations(store, rawLog)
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

        val before = writeConflicts()
        val subscription = launch(Dispatchers.IO) {
            repeat(LANES) { launch { for (stream in tail) subApply(stream) } }
        }
        runInLanes { rename(it) }
        tail.close()
        subscription.join()
        val counted = writeConflicts() - before
        assertAllReleased(scope, "old")
        val rows = ReservationRows(store)
        for (n in 0..COMMANDS) {
            rows.read(scope, scope.digestOf("new-$n"))!!.conf!!.owner.assert().isEqualTo(model.type.ref("t", "u-$n"))
        }
        counted
    }

    /** Control: two concurrent plain releasers (`majority = false`) racing on each confirmed key. */
    private suspend fun measureControlTwoReleasers(): Long = coroutineScope {
        val rawLog = InMemoryEventLog(partitions = 4)
        val model = model("ctrl")
        val scope = ReservationScope.of(model.type, "t", NAMES)
        seedConfirmed(rawLog, model, scope, "ctrl")
        val keys = KeyReservations(store, rawLog)
        keys.release(scope, scope.digestOf("ctrl-0"), model.type.ref("t", "u-0"), 2, majority = false)

        val before = writeConflicts()
        runInLanes { n ->
            val ref = model.type.ref("t", "u-$n")
            val digest = scope.digestOf("ctrl-$n")
            coroutineScope {
                repeat(2) { launch { keys.release(scope, digest, ref, 2, majority = false) } }
            }
        }
        val counted = writeConflicts() - before
        assertAllReleased(scope, "ctrl")
        counted
    }

    private suspend fun runInLanes(action: suspend (Int) -> Unit) = coroutineScope {
        (1..COMMANDS).chunked(COMMANDS / LANES).map { lane ->
            launch(Dispatchers.IO) { lane.forEach { action(it) } }
        }.joinAll()
    }

    private suspend fun assertAllReleased(scope: ReservationScope, prefix: String) {
        val rows = ReservationRows(store)
        for (n in 0..COMMANDS) {
            rows.read(scope, scope.digestOf("$prefix-$n")).assert().isNull()
        }
    }

    @Test
    fun `release through kernel and subscription avoids redundant writes and beats concurrent plain releasers`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "A mongos does not report shard writeConflicts in serverStatus.")
            val sequential = measureDelete("seq", concurrentSubscription = false)
            val concurrentDelete = measureDelete("del", concurrentSubscription = true)
            val concurrentRename = measureRename("ren")
            val control = measureControlTwoReleasers()
            sequential.assert().isEqualTo(0L)
            concurrentRename.assert().isEqualTo(0L)
            control.assert().isGreaterThan(0L)
            concurrentDelete.assert().isLessThan(control)
        }

    private companion object {
        const val NAMES = "user.name"
        const val LANES = 16
        const val COMMANDS = 800
    }
}

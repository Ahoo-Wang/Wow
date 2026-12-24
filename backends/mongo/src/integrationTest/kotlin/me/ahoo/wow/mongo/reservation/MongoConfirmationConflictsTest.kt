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
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test

/**
 * #10714: a committed key is confirmed by one writer. While the node that committed it confirmed it as well, both wrote
 * one document at the same moment, and the server counted a write conflict and ran one of them again for about one
 * command in three.
 */
class MongoConfirmationConflictsTest {
    data class Register(val name: String)
    data class Registered(val name: String)

    class User

    private val store = MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE)

    private fun model() = aggregate<User>(MongoLogFixture.newContext("conflicts"), "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            check(reserve(NAMES, body.name))
            Decision.events(Registered(body.name))
        }
        evolve<Registered> { }
    }

    /** Hands each stream to the subscription the moment it committed, before the kernel hears of it. */
    private class Tailed(private val delegate: EventLog, private val tail: Channel<EventStreamRecord>) :
        EventLog by delegate {
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            delegate.append(stream, transport).also { tail.send(stream) }
    }

    /** What the server counted since it started: every other test of this JVM has ended or not begun. */
    private fun writeConflicts(): Long = MongoLogFixture.client.getDatabase("admin")
        .runCommand(Document("serverStatus", 1))
        .get("metrics", Document::class.java).get("operation", Document::class.java)
        .let { (it["writeConflicts"] as Number).toLong() }

    /**
     * The write conflicts the server counted while [COMMANDS] commands each committed a new key, and [confirmers] at
     * once confirmed it the moment it committed.
     */
    private suspend fun conflicts(confirmers: Int): Long = coroutineScope {
        val tail = Channel<EventStreamRecord>(Channel.UNLIMITED)
        val log = Tailed(InMemoryEventLog(partitions = 4), tail)
        val model = model()
        val kernel = Kernel(log, reservations = store)
        val keys = KeyReservations(store, log)
        val scope = ReservationScope.of(model.type, "t", NAMES)
        suspend fun commit(n: Int) = kernel
            .execute(model, Command("c-$n", "r-$n", model.type.ref("t", "u-$n"), Register("name-$n")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)

        suspend fun confirm(stream: EventStreamRecord) {
            val changes = stream.keyChanges!!
            keys.confirm(scope, changes.reserved.single(), stream.ref, stream.version, changes.hold!!)
                .lost.assert().isFalse()
        }
        // The first inserts into a collection that is still empty conflict with each other on the server, whatever
        // their documents are: this key's is over before the count begins.
        commit(0)
        confirm(tail.receive())

        val before = writeConflicts()
        val subscription = launch(Dispatchers.IO) {
            repeat(LANES) {
                launch {
                    for (stream in tail) {
                        coroutineScope { repeat(confirmers) { launch { confirm(stream) } } }
                    }
                }
            }
        }
        (1..COMMANDS).chunked(COMMANDS / LANES).map { lane ->
            launch(Dispatchers.IO) { lane.forEach { commit(it) } }
        }.joinAll()
        tail.close()
        subscription.join()
        val counted = writeConflicts() - before

        val rows = ReservationRows(store)
        for (n in 0..COMMANDS) {
            rows.read(scope, scope.digestOf("name-$n"))!!.conf.assert()
                .isEqualTo(ReservationRow.Conf(model.type.ref("t", "u-$n"), 1))
        }
        counted
    }

    @Test
    fun `the first confirmation of a key meets no other write of its document`(): Unit = runBlocking {
        assumeFalse(MongoLogFixture.sharded, "A mongos does not report shard writeConflicts in serverStatus.")
        conflicts(confirmers = 1).assert().isEqualTo(0)
        // The control: the same commands with a second writer of each key, as before #10714, are counted.
        conflicts(confirmers = 2).assert().isGreaterThan(0)
    }

    private companion object {
        const val NAMES = "user.name"
        const val LANES = 16
        const val COMMANDS = 800
    }
}

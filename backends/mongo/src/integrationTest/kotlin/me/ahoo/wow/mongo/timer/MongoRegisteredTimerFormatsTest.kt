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

package me.ahoo.wow.mongo.timer

import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * A timer collection another node registers once this store has read the registry, of a type this node does not serve:
 * the due and the parked read go through it too, so each checks its format before it reads it, under every `ddl`
 * (#10880).
 */
class MongoRegisteredTimerFormatsTest {
    private val context = MongoLogFixture.newContext("timer-formats")
    private val formats =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(MongoFormat.COLLECTION)
    private val writer = store(Ddl.AUTO)
    private val registered = writer.collectionName(ORDER)
    private val target = AggregateType(context, "target").ref("t", "t-1")

    /** The keys each read finds: a timer due and one parked, both of [ORDER]. */
    private val reads: Map<String, suspend (MongoTimerStore) -> List<String>> = mapOf(
        "due" to { store -> store.due(setOf(0), Long.MAX_VALUE, 10).filter { it.owner.type.name == ORDER }.map { it.key } },
        "parked" to { store -> store.parked(target).map { it.key } },
    )

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a timer collection registered in another format since the start is refused by the due and parked reads`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val store = startedBeforeOrder(ddl)
        listOf(1, -1).forEach { by ->
            MongoLogFixture.bumpFormat(registered, by)
            reads.forEach { (name, read) -> assertRefused(name, store, read) }
            MongoLogFixture.bumpFormat(registered, -by)
        }
        // The same store reads it once it is in the format it knows: nothing of a refusal stays behind.
        assertReads(store)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class, names = ["AUTO", "VALIDATE"])
    fun `a timer collection registered without a format record since the start is refused under a ddl that checks`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val store = startedBeforeOrder(ddl)
        withoutRecord { reads.forEach { (name, read) -> assertRefused(name, store, read) } }
        assertReads(store)
    }

    @Test
    fun `a timer collection without a format record is read under ddl none, which checks no structure`(): Unit =
        runBlocking {
            val store = startedBeforeOrder(Ddl.NONE)
            withoutRecord { assertReads(store) }
        }

    /** A store of [ddl] that has read the registry, and then two timers of [ORDER], whose collection another node made. */
    private suspend fun startedBeforeOrder(ddl: Ddl): MongoTimerStore {
        writer.put(timer("served", "due")).assert().isTrue()
        val store = store(ddl)
        store.due(setOf(0), Long.MAX_VALUE, 10).map { it.key }.assert().containsExactly("due")
        store.parked(target).assert().isEmpty()
        writer.put(timer(ORDER, "due")).assert().isTrue()
        val parked = timer(ORDER, "parked")
        writer.put(parked).assert().isTrue()
        writer.settle(listOf(TimerChange(parked, parked.copyWith(status = TimerStatus.PARKED))))
            .assert().containsExactly(true)
        return store
    }

    private suspend fun assertReads(store: MongoTimerStore) = reads.forEach { (name, read) ->
        read(store).assert().describedAs(name).containsExactly(name)
    }

    private suspend fun assertRefused(
        name: String,
        store: MongoTimerStore,
        read: suspend (MongoTimerStore) -> List<String>,
    ) {
        runCatching { read(store) }.exceptionOrNull().assert().describedAs("$name of $registered")
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining(registered)
    }

    /** Runs [block] while the format record of [ORDER]'s collection is gone. */
    private suspend fun withoutRecord(block: suspend () -> Unit) {
        val record: Document = checkNotNull(formats.findOneAndDelete(Filters.eq("_id", registered)))
        block()
        formats.insertOne(record)
    }

    private fun store(ddl: Ddl) =
        MongoTimerStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context, 1, ddl = ddl)
            .also { it.createSchema() }

    private fun timer(aggregate: String, key: String) = Timer(
        id = "$context.$aggregate#$key",
        owner = AggregateType(context, aggregate).ref("t", "o-1"),
        key = key,
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(5),
        dueAt = 5,
        target = target,
        commandType = "$context.target.Act",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private companion object {
        const val ORDER = "order"
    }
}

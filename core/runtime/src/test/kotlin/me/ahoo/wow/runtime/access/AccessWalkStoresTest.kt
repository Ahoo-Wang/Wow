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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The walks of a context whose types keep their logs in stores of their own: a store that is down holds back neither
 * the claims nor the walks of the other types, whichever the order of the types.
 */
class AccessWalkStoresTest : AccessWalkingFixtures() {
    private val letter = aggregate<Document>("office", "letter") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department }
    }
    private val leases = InMemoryLeaseStore()

    /** What a store that is down refuses. */
    private enum class Refuses { READS, CLAIMS, STAMPS }

    /** [log], refusing what [down] says; each page of a walk passes a run's deadline while it is [paged]. */
    private inner class Store(val log: InMemoryEventLog = InMemoryEventLog()) :
        EventLog by log,
        AccessWalks by log {
        var down: Refuses? = null
        var paged = false

        private fun refuse(what: Refuses) {
            if (down == what) throw StorageUnavailableException("The store refuses its $what.")
        }

        override suspend fun walk(type: AggregateType): AccessWalk? {
            refuse(Refuses.READS)
            return log.walk(type)
        }

        override suspend fun claim(type: AggregateType, walk: AccessWalk, expected: String?): Boolean {
            refuse(Refuses.CLAIMS)
            return log.claim(type, walk, expected)
        }

        override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
            log.aggregates(type, after, limit).also { if (paged) walkTime += 2.seconds }

        override suspend fun stamp(
            ref: AggregateRef,
            access: Map<String, Any?>,
            asOf: Int,
            from: Int,
            until: Int,
        ): Int {
            refuse(Refuses.STAMPS)
            return log.stamp(ref, access, asOf, from, until)
        }
    }

    private fun node(id: String, models: List<AggregateModel<Document>>, stores: Map<AggregateType, Store>) =
        AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            id,
            models,
            Kernel(stores.getValue(type)),
            stores::getValue,
            leases,
            AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds),
            time = walkTime,
        )

    private var commands = 0

    /** Commits a move of [id] to [department], without attributes. */
    private suspend fun Store.commit(model: AggregateModel<Document>, id: String, department: String) {
        val ref = model.type.ref("tenant", id)
        val written = InMemoryEventLog()
        val command = Command("c-${++commands}", "r-$commands", ref, Move(department), scope = Scope("alice"))
        Kernel(written).execute(model, command)
        written.read(ref).collect { log.append(it.copyWith(access = null)) }
    }

    private suspend fun AccessWalking.failureOfARun(): Throwable? = runCatching { maintain() }.exceptionOrNull()

    /** Runs [test] with a store for each type, for each of them down and each order of the types. */
    private fun eachDown(
        test: suspend (
            models: List<AggregateModel<Document>>,
            stores: Map<AggregateType, Store>,
            down: AggregateModel<Document>,
            case: String,
        ) -> Unit,
    ) = runBlocking {
        for (models in listOf(listOf(model, letter), listOf(letter, model))) {
            for (down in models) {
                val stores = models.associate { it.type to Store() }
                models.forEach { leases.leave("service", "n-0", "office#access") }
                test(models, stores, down, "${models.joinToString { it.type.name }}, ${down.type.name} down")
            }
        }
    }

    /** A node of another schema of both types comes, is seen by [staying]'s run, which fails, and goes. */
    private suspend fun crossed(
        staying: AccessWalking,
        models: List<AggregateModel<Document>>,
        during: suspend () -> Unit,
    ) {
        val served = models.map { "${it.type.name}@${AccessSchema.hashOf("department:integer")}" }.toSet()
        leases.heartbeat("service", "n-0", "n-0", 30.seconds, served, "office#access")
        during()
        runCatching { staying.maintain() }
        leases.leave("service", "n-0", "office#access")
    }

    @Test
    fun `a store that is down holds back no claim of another type`() {
        for (refuses in listOf(Refuses.READS, Refuses.CLAIMS)) {
            eachDown { models, stores, down, order ->
                val case = "$order, refusing its $refuses"
                val up = models.single { it !== down }
                models.forEach { stores.getValue(it.type).commit(it, "a-1", "sales") }
                val staying = node("n-1", models, stores)
                staying.maintain().assert().describedAs(case).isFalse()
                val before = models.associate { it.type to stores.getValue(it.type).log.walk(it.type) }

                stores.getValue(down.type).down = refuses
                crossed(staying, models) { stores.getValue(up.type).commit(up, "a-2", "hr") }
                staying.failureOfARun()
                    .assert().describedAs(case).isInstanceOf(StorageUnavailableException::class.java)
                val after = models.associate { it.type to stores.getValue(it.type).log.walk(it.type) }
                after[down.type].assert().describedAs(case).isEqualTo(before[down.type])
                after[up.type]!!.heads.assert().describedAs(case).isNotEqualTo(before[up.type]!!.heads)

                // The log records the walk that is left: a node that starts then runs it.
                staying.stop()
                stores.getValue(down.type).down = null
                val successor = node("n-2", models, stores)
                repeat(2) { successor.maintain() }
                successor.pending(up.type).assert().describedAs(case).isFalse()
                stores.getValue(up.type).log.read(up.type.ref("tenant", "a-2"))
                    .collect { it.access.assert().describedAs(case).isEqualTo(access("hr")) }
                successor.stop()
            }
        }
    }

    @Test
    fun `a store that is down holds back no walk of another type, its own walk under way or completed`() {
        val ids = listOf("a-1", "a-2", "a-3", "a-4")
        for ((refuses, underWay) in listOf(Refuses.READS to true, Refuses.READS to false, Refuses.STAMPS to true)) {
            eachDown { models, stores, down, order ->
                val case = "$order, refusing its $refuses, its walk ${if (underWay) "under way" else "completed"}"
                val up = models.single { it !== down }
                models.forEach { model -> ids.forEach { stores.getValue(model.type).commit(model, it, "sales") } }
                if (!underWay) {
                    val completed = AccessWalk(AccessSchema.of(down), mapOf(0 to 4L), completed = true)
                    stores.getValue(down.type).log.claim(down.type, completed, expected = null).assert().isTrue()
                }
                // A run is over after a page of one type.
                stores.values.forEach { it.paged = true }
                val node = node("n-1", models, stores)
                node.maintain().assert().describedAs(case).isTrue()
                node.ownWalk(up.type)!!.completed.assert().describedAs(case).isFalse()

                stores.getValue(down.type).paged = false
                stores.getValue(down.type).down = refuses
                val failures = (0..ids.size + 1).mapNotNull { node.failureOfARun() }
                failures.assert().describedAs(case).isNotEmpty().allMatch { it is StorageUnavailableException }
                stores.getValue(up.type).log.walk(up.type)!!.completed.assert().describedAs(case).isTrue()
                node.pending(up.type).assert().describedAs(case).isFalse()
                node.stop()
            }
        }
    }
}

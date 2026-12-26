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

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spring.boot.Account
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostQueryFixtures.ACCOUNT
import me.ahoo.wow.spring.boot.HostQueryFixtures.eventually
import me.ahoo.wow.spring.boot.HostQueryFixtures.openAccount
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.MemorySnapshotQueries
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.QueriedSnapshotStore
import me.ahoo.wow.spring.boot.store.memoryHostBackends
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * The memory backend with its snapshots queried ([MemorySnapshotQueries]) and their saves held when a test says
 * ([HeldSnapshots]), and a replay gate that tells a test when a state read has replayed the log ([ReplayProbe]).
 */
@Configuration(proxyBeanMethods = false)
class HeldSnapshotBackends {
    @Bean
    fun memoryQueryStorage(): InMemoryQueryStorage = InMemoryQueryStorage()

    @Bean
    fun heldSnapshots(): HeldSnapshots = HeldSnapshots()

    @Bean
    fun heldBackends(properties: WowProperties, queries: InMemoryQueryStorage, held: HeldSnapshots): HostBackends =
        memoryHostBackends(properties.log.partitions) { context ->
            held.over(context, QueriedSnapshotStore(InMemorySnapshotStore(), queries))
        }

    @Bean
    fun replayProbe(): ReplayProbe = ReplayProbe()
}

/** Each context's snapshot store, whose saves write nothing while [held]: the snapshot stays behind the log. */
class HeldSnapshots {
    @Volatile
    var held: Boolean = false

    private val stores = ConcurrentHashMap<String, SnapshotStore>()

    fun over(context: String, store: SnapshotStore): SnapshotStore = object : SnapshotStore by store {
        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome =
            if (held) SnapshotSaveOutcome.Refused else store.save(snapshot)

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> =
            if (held) snapshots.map { SnapshotSaveOutcome.Refused } else store.saveAll(snapshots)
    }.also { stores[context] = store }

    suspend fun load(ref: AggregateRef): SnapshotRecord? = stores[ref.type.context]?.load(ref)
}

/** Replays as [ReplayGate.OPEN] does, and tells [watch]'s caller once a replay of its aggregate has read the log. */
class ReplayProbe : ReplayGate {
    @Volatile
    private var watched: Pair<AggregateRef, CompletableDeferred<Unit>>? = null

    fun watch(ref: AggregateRef): Deferred<Unit> = CompletableDeferred<Unit>().also { watched = ref to it }

    override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T =
        read().also { watched?.takeIf { it.first == ref }?.second?.complete(Unit) }
}

/**
 * The node's in-process `QueryApi` reads a minimum version through the node's state reads, as the public port does
 * (#7538): a snapshot behind the version is caught up with the log, and a version not committed yet is waited for.
 */
class HostStateMinVersionTest {
    private fun startHeld(vararg properties: Pair<String, Any>): Host =
        startHost(*properties, sources = listOf(HostTestApp::class.java, HeldSnapshotBackends::class.java))

    private fun Host.accounts(): TenantSnapshotQueries<Account> =
        context.getBean(NodeQueryApi::class.java).of(Caller.ANONYMOUS).snapshots<Account>()

    /** Opens mona's account, version 1, and waits for its snapshot. */
    private fun Host.opened(): AggregateRef {
        val ref = ACCOUNT.ref(Caller.DEFAULT_TENANT, openAccount("mona"))
        val held = context.getBean(HeldSnapshots::class.java)
        eventually { runBlocking { held.load(ref)?.version == 1 } }
        return ref
    }

    @Test
    fun `a snapshot behind the version asked for should be caught up with the log, at once`() {
        startHeld().use { host ->
            val ref = host.opened()
            val held = host.context.getBean(HeldSnapshots::class.java)
            held.held = true
            runBlocking {
                val log = host.node.context(BANK).backends.log
                val opened = log.read(ref).toList().single()
                val deposit = opened.copyWith(
                    version = 2,
                    commandId = "deposit-2",
                    requestId = "deposit-2",
                    events = listOf(EventRecord("bank.account.Deposited", 1, """{"amount":5}""")),
                )
                log.append(deposit).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val accounts = host.accounts()
                accounts.state(ref.id)!!.version.assert().isEqualTo(1)
                val read = accounts.state(ref.id, 2)!!
                read.version.assert().isEqualTo(2)
                read.state.balance.assert().isEqualTo(5L)
                // Read from the log: the snapshot is still behind it.
                held.load(ref)!!.version.assert().isEqualTo(1)
            }
        }
    }

    @Test
    fun `a version committed while the read waits should be answered`() {
        startHeld("wow.query.state.min-version-wait" to "20s").use { host ->
            val ref = host.opened()
            val replayed = host.context.getBean(ReplayProbe::class.java).watch(ref)
            runBlocking {
                val read = async(Dispatchers.Default) { host.accounts().state(ref.id, 2) }
                // The read caught the log up once, found it below version 2, and waits.
                withTimeout(10.seconds) { replayed.await() }
                host.post("/bank/account/${ref.id}/deposit", """{"amount":3}""").status.assert().isEqualTo(200)
                val reached = withTimeout(20.seconds) { read.await() }!!
                reached.version.assert().isEqualTo(2)
                reached.state.balance.assert().isEqualTo(3L)
            }
        }
    }
}

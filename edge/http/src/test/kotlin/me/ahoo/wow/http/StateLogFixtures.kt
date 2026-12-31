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

package me.ahoo.wow.http

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.OwnerTransferred
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import java.util.concurrent.atomic.AtomicInteger

private val codec = EventCodec()

/**
 * The commit at [version] of the cart [ref] that adds one item, [owner]'s after it, as the kernel would append it: its
 * request id is the aggregate's own, since the log keeps one commit of a request in a tenant.
 */
fun added(ref: AggregateRef, version: Int, owner: String = "alice") = EventStreamRecord(
    ref = ref,
    version = version,
    commandId = "cmd-${ref.id}-$version",
    requestId = "req-${ref.id}-$version",
    commandType = "shop.cart.AddItem",
    commitTime = 1000L * version,
    events = listOf(codec.encode(cartModel, ItemAdded("apple", 1))),
    scope = Scope(owner, null),
    appendId = "append-${ref.id}-$version",
)

/** The commit at [version] of the cart [ref] that passes it to [owner], as the kernel would append it. */
fun transferred(ref: AggregateRef, version: Int, owner: String) = EventStreamRecord(
    ref = ref,
    version = version,
    commandId = "cmd-${ref.id}-$version",
    requestId = "req-${ref.id}-$version",
    commandType = "wow.lifecycle.TransferOwner",
    commitTime = 1000L * version,
    events = listOf(codec.encode(cartModel, OwnerTransferred(owner))),
    scope = Scope(owner, null),
    appendId = "append-${ref.id}-$version",
)

/** Appends [records] to the node's log, in order, each a commit of its own. */
fun HttpNode.append(vararg records: EventStreamRecord) = runBlocking {
    records.forEach { record ->
        check(log.append(record) is AppendOutcome.Committed) { "${record.ref} ${record.version} did not commit." }
    }
}

/** Commits 1 to [count] of alice's cart [ref], one item each. */
fun HttpNode.addItems(ref: AggregateRef, count: Int) = append(*Array(count) { added(ref, it + 1) })

/** The snapshot of the cart [ref] at [version], [owner]'s, with [version] items, as the snapshot subscription writes it. */
fun HttpNode.snapshot(ref: AggregateRef, version: Int, owner: String = "alice") = runBlocking {
    val state = Cart().apply { items = version }
    snapshots.save(
        codec.snapshotOf(
            cartModel,
            ref,
            state,
            version,
            Scope(owner),
            1000L,
            1000L * version,
            appendId = "append-${ref.id}-$version",
        ),
    )
}

/**
 * A replay gate that counts the replays it runs, and runs [onReplay] with each one's number before it reads: a test
 * commits there what lands while a read replays.
 */
class CountingGate(var onReplay: suspend (Int) -> Unit = {}) : ReplayGate {
    val replays = AtomicInteger()

    override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
        onReplay(replays.incrementAndGet())
        return read()
    }
}

/** What a read made the node read: the streams of its log, the loads of its snapshots and the replays it gated. */
data class ReadCost(val streams: Int, val snapshotLoads: Int, val replays: Int)

/** [block]'s answer and what it made the node read, its [gate]'s replays included. */
fun HttpNode.costOf(gate: CountingGate, block: HttpNode.() -> Answer): Pair<Answer, ReadCost> {
    streamsRead.set(0)
    snapshotsLoaded.set(0)
    gate.replays.set(0)
    val answer = block()
    return answer to ReadCost(streamsRead.get(), snapshotsLoaded.get(), gate.replays.get())
}

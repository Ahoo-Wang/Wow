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

package me.ahoo.wow.api

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.read.CommittedEvent
import me.ahoo.wow.api.read.EventStream
import me.ahoo.wow.api.read.Positioned
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.StateTypedEvent
import org.junit.jupiter.api.Test

/**
 * An event's body, a state's values and a result map's values in a text (#7658): a `toString` names an event and a
 * state by their classes and a result by its keys, never their values.
 */
class ValueTextsTest {
    /** An event holding a value a log must not hold. */
    data class Locked(val locker: String, val pin: String)

    /** A state holding one. */
    data class Locker(val id: String, val pin: String)

    private val ref = AggregateType("shop", "locker").ref("t", "l-1")
    private val function = FunctionInfo(FunctionKind.COMMAND, "shop", "locker", "Lock")
    private val secret = "1234"

    private fun result() = CommandResult.succeeded("c-1", "r-1", "c-1", ref, Hop.committed("shop"), function, 1, 7L)
        .copyWith(results = mapOf("pin" to secret, "slot" to 3))

    private fun String.holdsNoValue() = assert().doesNotContain(secret)

    @Test
    fun `a state event names its events by class and leaves its state out, never reading a deferred one`() {
        var reads = 0
        val stream = StateEvent.deferred(
            ref = ref,
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.locker.Lock",
            commitTime = 7,
            events = listOf(Locked("l-1", secret)),
        ) {
            reads++
            Locker("l-1", secret)
        }
        val typed = StateTypedEvent.of<Locker, Locked>(stream, 0)
        listOf(stream.toString(), typed.toString()).forEach { it.holdsNoValue().doesNotContain("state=") }
        stream.toString().assert().contains("events=[${Locked::class.java.name}]")
        typed.toString().assert().startsWith("StateTypedEvent(eventIndex=0, event=${Locked::class.java.name}, ")
        reads.assert().isEqualTo(0)
    }

    @Test
    fun `a published and a committed event name themselves alone, and a read row names its state by class`() {
        PublishedEvent.of("locked", 1, """{"pin":"$secret"}""").toString().assert()
            .isEqualTo("PublishedEvent(name=locked, revision=1)")
        val event = CommittedEvent.of("locked", 1, Locked("l-1", secret))
        event.toString().assert().isEqualTo("CommittedEvent(name=locked, revision=1)")
        val stream = EventStream.of(ref, 1, 3, "c", "r", "shop.locker.Lock", Scope.NONE, null, listOf(event))
        val snapshot = Snapshot.of(ref, 1, Scope.NONE, emptyMap(), false, null, 1, 2, Locker("l-1", secret))
        listOf(stream, snapshot, Positioned.of(snapshot, "p-1")).map { it.toString() }.forEach { it.holdsNoValue() }
        snapshot.toString().assert().contains("state=${Locker::class.java.name}")
        // A dataset's or a dynamic query's row, any type, named by its class; cursor token omitted (#8124).
        val row = mapOf("pin" to secret)
        Positioned.of(row, "secret-cursor-token").toString().assert()
            .isEqualTo("Positioned(row=${row.javaClass.name}, position=19 chars)")
            .doesNotContain("secret-cursor-token")
        Positioned.of(row, null).toString().assert()
            .isEqualTo("Positioned(row=${row.javaClass.name}, position=null)")
        // Equal by every member still: the text alone changed.
        val other = Locker("l-1", "4321")
        PublishedEvent.of("locked", 1, "{}").assert().isNotEqualTo(PublishedEvent.of("locked", 1, """{"pin":1}"""))
        event.assert().isNotEqualTo(CommittedEvent.of("locked", 1, Locked("l-1", "4321")))
        snapshot.assert().isNotEqualTo(Snapshot.of(ref, 1, Scope.NONE, emptyMap(), false, null, 1, 2, other))
        Positioned.of(row, "p-1").assert().isNotEqualTo(Positioned.of(mapOf("pin" to "4321"), "p-1"))
    }

    @Test
    fun `a read row names its access attributes, never their values (#8117)`() {
        val access = mapOf("owner" to "alice", "region" to "north-7")
        fun snapshot(access: Map<String, Any?>) =
            Snapshot.of(ref, 1, Scope("alice"), access, false, null, 1, 2, Locker("l-1", secret))
        val snapshot = snapshot(access)
        snapshot.toString().assert().doesNotContain("north-7").contains("access=[owner, region]")
        // Equal by their values still: the text alone changed.
        snapshot.assert().isNotEqualTo(snapshot(access + ("region" to "south-1")))
    }

    @Test
    fun `a decision names its events by class, a rejection keeping its code and message`() {
        Decision.Events.of(listOf(Locked("l-1", secret))).toString().assert()
            .isEqualTo("Events(events=[${Locked::class.java.name}])")
        Decision.Rejected.of(Rejection.of("shop.locker.closed", "closed"), listOf(Locked("l-1", secret))).toString()
            .assert().isEqualTo(
                "Rejected(rejection=Rejection(code=shop.locker.closed, message=closed, extensions={}), " +
                    "events=[${Locked::class.java.name}])",
            )
        // Equal by its events still: the text alone changed.
        Decision.Events.of(listOf(Locked("l-1", secret))).assert()
            .isNotEqualTo(Decision.Events.of(listOf(Locked("l-1", "4321"))))
    }

    @Test
    fun `a result, a wait signal and a committed receipt name the results by their keys`() {
        val execution = ExecutionId("shop", "LockerSaga.onLocked", ref, 1)
        val receipt = CommandReceipt.Committed<Any>(
            "c-2",
            "shop.locker.Lock",
            ref,
            1,
            result(),
            Causation("c-1", "c-1"),
            execution,
        )
        listOf(result(), WaitSignal(waitId = "w-1", result = result()), receipt).map { it.toString() }.forEach {
            it.holdsNoValue().contains("results=[pin, slot]")
        }
        // Equal by the results' values still: the text alone changed.
        result().assert().isNotEqualTo(result().copyWith(results = mapOf("pin" to "4321", "slot" to 3)))
    }
}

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

package me.ahoo.wow.runtime

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.runtime.state.CommitView
import me.ahoo.wow.runtime.state.EventView
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * An event's body and a state's values in the runtime's texts (#7658): a `toString` names an event by its class, or
 * by its name and revision, and leaves a state out.
 */
class ValueTextsTest {
    data class Locked(val pin: String)

    private val secret = "1234"
    private val json = WowJson.mapper.readTree("""{"pin":"$secret"}""")

    @Test
    fun `a subscribed entry names its events by their classes`() {
        val entry = SubscribedEntry(mockk<EventStreamRecord>(), null, listOf(Locked(secret)))
        entry.toString().assert().doesNotContain(secret).contains("events=[${Locked::class.java.name}]")
        // Equal by its events still: the text alone changed.
        entry.assert().isNotEqualTo(entry.copy(events = listOf(Locked("4321"))))
    }

    @Test
    fun `a trace's commit names its events and leaves its state out`() {
        val event = EventView("locked", 1, json)
        event.toString().assert().isEqualTo("EventView(name=locked, revision=1)")
        val commit =
            CommitView(1, 7, "c-1", "r-1", "shop.locker.Lock", listOf(event), Scope.NONE, false, emptyMap(), json)
        commit.toString().assert().doesNotContain(secret).doesNotContain("state=")
            .contains("events=[EventView(name=locked, revision=1)]")
        // Equal by their bodies still: the text alone changed.
        val other = WowJson.mapper.readTree("""{"pin":"4321"}""")
        event.assert().isNotEqualTo(event.copy(body = other))
        commit.assert().isNotEqualTo(commit.copy(state = other))
    }

    @Test
    fun `a trace's commit names its access attributes, never their values (#8117)`() {
        val access = mapOf("owner" to "alice", "region" to "north-7")
        val commit =
            CommitView(1, 7, "c-1", "r-1", "shop.locker.Lock", emptyList(), Scope("alice"), false, access, json)
        commit.toString().assert().doesNotContain("north-7").contains("access=[owner, region]")
        // Equal by their values still: the text alone changed.
        commit.assert().isNotEqualTo(commit.copy(access = access + ("region" to "south-1")))
    }

    @Test
    fun `a subscribed entry names its stream's access attributes, never their values (#8117)`() {
        val stream = EventStreamRecord.of(
            ref = AggregateType("shop", "locker").ref("t", "l-1"),
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.locker.Lock",
            commitTime = 7L,
            events = listOf(EventRecord.of("shop.locker.Locked", 1, "{}")),
            scope = Scope("alice"),
            access = mapOf("owner" to "alice", "space" to null, "region" to "north-7"),
            appendId = "append-1",
        )
        SubscribedEntry(stream, null, emptyList()).toString().assert().doesNotContain("north-7")
            .contains("access=[owner, space, region]")
    }
}

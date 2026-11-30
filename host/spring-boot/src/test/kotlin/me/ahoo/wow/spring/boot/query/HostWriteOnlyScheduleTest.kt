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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostQueryFixtures.eventually
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.LABELLED
import me.ahoo.wow.spring.boot.VAULT
import me.ahoo.wow.spring.boot.hostProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.DefaultResourceLoader
import tools.jackson.databind.JsonNode
import java.net.URLClassLoader

/**
 * A command a decide function schedules is stored, with its write-only values, in the schedule's event
 * (`wow.schedule.ScheduleSet`), since its timer sends it with them. No read and no published record of that event
 * answers them, `@Sensitive` or not: the `events` query, the state's trace and the record the transport Sink publishes
 * each answer the command without them, as its schema's `writeOnly` says ("never in a response").
 *
 * The host serves the bank's context and the [me.ahoo.wow.spring.boot.VaultModels] module, which only this test's class
 * loader lists: renting a locker schedules its opening with the renter's PIN and card.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostWriteOnlyScheduleTest {
    private val host: Host = run {
        val vault = checkNotNull(javaClass.getResource("/host-test-vault/")) { "No host-test-vault resources." }
        val loader = URLClassLoader(arrayOf(vault), javaClass.classLoader)
        Host(
            SpringApplicationBuilder(HostTestApp::class.java)
                .resourceLoader(DefaultResourceLoader(loader))
                .properties(hostProperties)
                .run(),
        )
    }

    @AfterAll
    fun close() {
        host.close()
    }

    /**
     * Rents the locker [id] to [owner], which schedules its opening with the PIN and the card, or, for [LABELLED], its
     * labelling with the PIN: stored in its event as given.
     */
    private fun rent(id: String, owner: String = "mona") {
        val rented = host.post("/vault/locker/$id/rent-locker", """{"owner":"$owner","pin":"$PIN","card":"$CARD"}""")
        rented.status.assert().describedAs("${rented.body}").isEqualTo(200)
        val log = host.node.context(VAULT).backends.log
        val stored = runBlocking { log.read(LOCKER.ref(Caller.DEFAULT_TENANT, id)).toList() }
        stored.single().events.first { it.name == Schedules.SCHEDULE_SET }.body.assert().contains(PIN)
    }

    /** The command of the schedule's event among [events], each an event with its `name` and `body`. */
    private fun scheduledCommand(events: Iterable<JsonNode>): JsonNode =
        events.single { it["name"].asString() == Schedules.SCHEDULE_SET }["body"]["command"]

    private fun JsonNode.names(): List<String> = properties().map { it.key }

    @Test
    fun `the events query answers a scheduled command without its write-only values`() {
        rent("l-1")

        val answer = host.post("/vault/locker/events/query", """{"kind":"list","filter":{"op":"id","value":"l-1"}}""")

        answer.status.assert().describedAs("${answer.body}").isEqualTo(200)
        answer.body.toString().assert().doesNotContain(PIN).doesNotContain(CARD)
        scheduledCommand(answer.body!![0]["events"]).names().assert().containsExactly("note")
    }

    @Test
    fun `the state's trace answers a scheduled command without its write-only values`() {
        rent("l-2")

        val trace = host.get("/vault/locker/l-2/state/trace")

        trace.status.assert().describedAs("${trace.body}").isEqualTo(200)
        trace.body.toString().assert().doesNotContain(PIN).doesNotContain(CARD)
        scheduledCommand(trace.body!!["commits"][0]["events"]).names().assert().containsExactly("note")
    }

    @Test
    fun `the transport Sink publishes a scheduled command without its write-only values`() {
        rent("l-3")
        val topics = host.context.getBean(InMemoryTopics::class.java)
        fun published() = topics.messages(TOPIC).map { EnvelopeCodec.stateEventOf(it.value) }
            .filter { it.ref.id == "l-3" }

        eventually { published().isNotEmpty() }

        val events = published().single().events
        events.forEach { it.body.toString().assert().doesNotContain(PIN).doesNotContain(CARD) }
        events.single { it.name == Schedules.SCHEDULE_SET }.body["command"].names().assert().containsExactly("note")
    }

    @Test
    fun `no read and no published record answers the write-only value of a scheduled command of an open class`() {
        rent("l-4", owner = LABELLED)
        val topics = host.context.getBean(InMemoryTopics::class.java)
        fun published() = topics.messages(TOPIC).map { EnvelopeCodec.stateEventOf(it.value) }
            .filter { it.ref.id == "l-4" }

        val query = host.post("/vault/locker/events/query", """{"kind":"list","filter":{"op":"id","value":"l-4"}}""")
        val trace = host.get("/vault/locker/l-4/state/trace")
        eventually { published().isNotEmpty() }

        query.status.assert().describedAs("${query.body}").isEqualTo(200)
        trace.status.assert().describedAs("${trace.body}").isEqualTo(200)
        val commands = listOf(
            scheduledCommand(query.body!![0]["events"]),
            scheduledCommand(trace.body!!["commits"][0]["events"]),
            published().single().events.single { it.name == Schedules.SCHEDULE_SET }.body["command"],
        )
        commands.forEach { it.names().assert().containsExactly("note", "color") }
    }

    private companion object {
        val LOCKER = AggregateType(VAULT, "locker")
        const val TOPIC = "vault.locker.events"
        const val PIN = "pin-2468"
        const val CARD = "4111111111111111"
    }
}

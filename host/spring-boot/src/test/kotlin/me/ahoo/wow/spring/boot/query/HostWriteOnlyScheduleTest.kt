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
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostQueryFixtures.eventually
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.VAULT
import me.ahoo.wow.spring.boot.hostProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.DefaultResourceLoader
import java.net.URLClassLoader

/**
 * A schedule refuses a command that holds a write-only value that is not null: its stored command holds what the
 * command's class reads, each value as Wow's JSON writes it, and never a write-only value, so its timer would send the
 * command without it. On the host as it is wired, renting a locker with a PIN, which would schedule its opening with
 * it, fails and stores no event and no timer; renting one without a PIN schedules the opening, its PIN stored as the
 * constant `null`.
 *
 * The host serves the bank's context and the [me.ahoo.wow.spring.boot.VaultModels] module, which only this test's class
 * loader lists.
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

    private fun stored(id: String): List<EventStreamRecord> {
        val log = host.node.context(VAULT).backends.log
        return runBlocking { log.read(LOCKER.ref(Caller.DEFAULT_TENANT, id)).toList() }
    }

    private fun timer(id: String): Timer? {
        val timers = checkNotNull(host.node.context(VAULT).backends.timers)
        return runBlocking { timers.find(LOCKER.ref(Caller.DEFAULT_TENANT, id), "open") }
    }

    @Test
    fun `renting a locker with a PIN its opening would hold fails, and stores no event and no timer`() {
        val rented = host.post("/vault/locker/l-1/rent-locker", """{"owner":"mona","pin":"$PIN"}""")

        rented.status.assert().describedAs("${rented.body}").isNotEqualTo(200)
        rented.body.toString().assert().doesNotContain(PIN)
        // The log is where a timer comes from: with no event there, none is ever set.
        stored("l-1").assert().isEmpty()
        timer("l-1").assert().isNull()
    }

    @Test
    fun `renting a locker without a PIN schedules its opening, its PIN stored as the constant null`() {
        val rented = host.post("/vault/locker/l-2/rent-locker", """{"owner":"mona"}""")

        rented.status.assert().describedAs("${rented.body}").isEqualTo(200)
        stored("l-2").single().events.single { it.name == Schedules.SCHEDULE_SET }.body.assert()
            .contains(""""command":{"note":"rented by mona","pin":null}""")
        eventually { timer("l-2") != null }
    }

    private companion object {
        val LOCKER = AggregateType(VAULT, "locker")
        const val PIN = "pin-2468"
    }
}

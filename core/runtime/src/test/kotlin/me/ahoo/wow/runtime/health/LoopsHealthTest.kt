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

package me.ahoo.wow.runtime.health

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The `loops` component of a node's health ([LoopsHealth]): a loop is named once its rounds have failed for as long as a
 * store is taken for down, and no longer than they do.
 */
class LoopsHealthTest {
    private var now = 0L
    private val fatals = NodeFatals("node-1", nanos = { now })
    private val options = HealthOptions(storeDownAfter = 15.seconds, storeWindow = 1.minutes)
    private val health: ComponentHealth get() = LoopsHealth.of(fatals, options)

    private fun report(loop: String, onDemand: Boolean = false) =
        LoopReport.open(fatals.contextOf(Component.NODE, "background"), loop, onDemand)

    private fun pass(time: Duration) {
        now += time.inWholeNanoseconds
    }

    private fun LoopReport.fails() = failed("read", IllegalStateException("The row of o-1."))

    private fun assertUp() {
        health.name.assert().isEqualTo(NodeHealth.LOOPS)
        health.status.assert().isEqualTo(HealthStatus.UP)
        health.components.assert().isEmpty()
    }

    @Test
    fun `a loop should be named once its rounds failed for as long as a store is down after, until one works`() {
        val report = report("walks")
        assertUp()

        report.fails()
        pass(15.seconds - 1.milliseconds)
        report.fails()
        assertUp()
        // The time alone names nothing: the last failure is what shows that they still fail.
        pass(1.milliseconds)
        assertUp()

        report.fails()
        pass(5.seconds)
        health.status.assert().isEqualTo(HealthStatus.DEGRADED)
        val entry = health.components.single()
        entry.name.assert().isEqualTo("node/background/walks")
        entry.status.assert().isEqualTo(HealthStatus.DEGRADED)
        entry.details.assert().isEqualTo(
            mapOf(
                "failingMillis" to 20_000L,
                "failures" to 3L,
                "lastError" to IllegalStateException::class.java.name,
            ),
        )

        report.succeeded()
        assertUp()
        // A run of its own again, not the last one's.
        report.fails()
        assertUp()
    }

    @Test
    fun `a loop that runs by itself should stay named however long it waits for its next round`() {
        val report = report("walks")
        report.fails()
        pass(15.seconds)
        report.fails()

        pass(1.hours)

        health.components.single().details["failingMillis"].assert().isEqualTo(
            (1.hours + 15.seconds).inWholeMilliseconds
        )
    }

    @Test
    fun `a loop with rounds on demand should be named no longer once its last failure left the window`() {
        val report = report("refreshes", onDemand = true)
        report.fails()
        pass(15.seconds)
        report.fails()

        pass(1.minutes)
        health.components.single().name.assert().isEqualTo("node/background/refreshes")
        pass(1.milliseconds)
        assertUp()

        // Given work again, and failing still: named again at once, since its first failure.
        report.fails()
        health.components.single().details["failingMillis"].assert().isEqualTo(75_001L)
    }

    @Test
    fun `loops of one name should be one entry, the one that has failed the longest`() {
        val (first, second) = List(2) { report("parks") }
        first.fails()
        pass(5.seconds)
        repeat(4) { second.fails() }
        report("walks").fails()
        pass(15.seconds)
        first.fails()
        second.fails()

        val entry = health.components.single()
        entry.name.assert().isEqualTo("node/background/parks")
        entry.details["failingMillis"].assert().isEqualTo(20_000L)
        entry.details["failures"].assert().isEqualTo(2L)

        // The one that goes on failing is still told.
        first.succeeded()
        health.components.single().details["failures"].assert().isEqualTo(5L)
    }

    @Test
    fun `the entries should stand in the order of their names`() {
        val reports = listOf("walks", "maintenance", "refreshes").map { report(it) }
        reports.forEach { it.fails() }
        pass(15.seconds)
        reports.forEach { it.fails() }

        health.components.map { it.name }.assert()
            .containsExactly("node/background/maintenance", "node/background/refreshes", "node/background/walks")
    }

    @Test
    fun `a loop cleared as it stops or its work is handed off should be named no longer`() {
        val report = report("walks")
        report.fails()
        pass(15.seconds)
        report.fails()
        health.status.assert().isEqualTo(HealthStatus.DEGRADED)

        report.clear()

        assertUp()
    }
}

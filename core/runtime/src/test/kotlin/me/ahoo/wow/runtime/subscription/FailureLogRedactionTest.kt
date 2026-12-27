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

package me.ahoo.wow.runtime.subscription

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.wait.LocalExecution
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Failures described by a `FailureDescriber` (stores, Jackson, etc.) must not leak raw messages (which may quote
 * sensitive values) into partition pause reasons or node logs, while application handler and `@Upgrade` exceptions
 * retain their messages in the node's log.
 */
class FailureLogRedactionTest {
    data class Place(val amount: Int)

    private val model = aggregate<Any>("shop", "order") {
        initial { Any() }
        decide<Place>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
    }

    private fun jacksonQuoting(secret: String): RuntimeException =
        runCatching { WowJson.mapper.readValue("""{"amount":"$secret"}""", Place::class.java) }
            .exceptionOrNull() as RuntimeException

    @Test
    fun `partition pause reason and logs omit raw messages quoting sensitive values`() {
        val secret = "SECRET-PAUSE-VALUE-999"
        val jacksonFailure = jacksonQuoting(secret)
        val events = mutableListOf<ObservedEvent>()
        val pause = PartitionPause(
            testGroup("group"),
            "projection",
            0,
            SystemicFailureOptions(initialBackoff = 1.milliseconds),
            Clock.systemUTC(),
            object : Observer {
                override fun observed(event: ObservedEvent) {
                    events += event
                }
            },
        )

        LoggedEvents.of<PartitionPause>().use { logged ->
            pause.failed(cart("c-1"), FailureClass.SYSTEMIC, jacksonFailure, probing = false).assert().isTrue()
            val pausedReason = pause.state!!.reason
            pausedReason.assert().doesNotContain(secret)
            val observedReason = events.filterIsInstance<ObservedEvent.PartitionPaused>().single().reason
            observedReason.assert().doesNotContain(secret)

            val allText = logged.events.joinToString("\n") { event ->
                buildString {
                    append(event.formattedMessage)
                    var t = event.throwableProxy
                    while (t != null) {
                        append(" | ").append(t.className).append(": ").append(t.message)
                        t = t.cause
                    }
                }
            }
            allText.assert().doesNotContain(secret)
        }
    }

    @Test
    fun `LocalExecution redacts described UnreadableEventException cause while keeping upgrade exception message`():
        Unit = runBlocking {
        val secret = "SECRET-EVENT-VALUE-777"
        val ref = model.type.ref("t", "o-1")
        val command = Command("c-1", "r-1", ref, Place(1), scope = Scope.NONE)
        val jacksonUnreadable = UnreadableEventException(
            ref = ref,
            version = 2,
            name = "shop.order.Placed",
            revision = 1,
            cause = jacksonQuoting(secret),
        )
        val upgradeUnreadable = UnreadableEventException(
            ref = ref,
            version = 3,
            name = "shop.order.Placed",
            revision = 1,
            cause = IllegalStateException("upgrade invariant broken"),
        )
        val directory = mockk<SubscriptionDirectory>()
        val origin = Origin("shop", "node-1")

        LoggedEvents.of<WaitCoordinator>().use { logged ->
            val jacksonExec = mockk<Executor> { coEvery { execute(any(), any(), any()) } throws jacksonUnreadable }
            LocalExecution(jacksonExec, directory, Observer.NONE, Clock.systemUTC()) { origin }
                .execute(model, command, null)

            val jacksonText = logged.events.joinToString("\n") { event ->
                buildString {
                    append(event.formattedMessage)
                    var t = event.throwableProxy
                    while (t != null) {
                        append(" | ").append(t.className).append(": ").append(t.message)
                        t = t.cause
                    }
                }
            }
            jacksonText.assert().doesNotContain(secret)
            jacksonText.assert().contains("shop.order.Placed", "MismatchedInputException")
        }

        LoggedEvents.of<WaitCoordinator>().use { logged ->
            val upgradeExec = mockk<Executor> { coEvery { execute(any(), any(), any()) } throws upgradeUnreadable }
            LocalExecution(upgradeExec, directory, Observer.NONE, Clock.systemUTC()) { origin }
                .execute(model, command, null)

            val upgradeText = logged.events.joinToString("\n") { event ->
                buildString {
                    append(event.formattedMessage)
                    var t = event.throwableProxy
                    while (t != null) {
                        append(" | ").append(t.className).append(": ").append(t.message)
                        t = t.cause
                    }
                }
            }
            upgradeText.assert().contains("upgrade invariant broken")
        }
    }
}

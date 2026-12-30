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

package me.ahoo.wow.runtime.wait

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

/**
 * What [AcceptedCommands] makes of a refusal at `accepted`, which comes before the aggregate's lane and proves no
 * outcome, against one that settles the command there: a request that was voided.
 */
class AcceptedRefusalsTest {
    data class Store(val secret: String)
    data class Stored(val secret: String)

    class Vault {
        var secret: String? = null
    }

    private val model = aggregate<Vault>("vault", "item") {
        initial { Vault() }
        decide<Store>(Creation.ALLOWED) { _, body -> Decision.events(Stored(body.secret)) }
        evolve<Stored> { secret = it.secret }
    }
    private val command =
        Command("c-1", "r-1", model.type.ref("t", "v-1"), Store("BODY-SECRET"), wait = WaitPlan.ACCEPTED)
    private val ledger = InMemoryFailureLedger()

    /** What the retry window is read by: it passes as a test says, however slow the machine is. */
    private val now = AtomicLong(1_000)
    private val clock = mockk<Clock> { every { millis() } answers { now.get() } }
    private val accepted = AcceptedCommands(
        "vault",
        { SkipLedger(ledger, 2) },
        clock = clock,
        options = AcceptedCommands.Options(
            retryWindow = 60.milliseconds,
            initialBackoff = 5.milliseconds,
            maxBackoff = 20.milliseconds,
        ),
    )

    private suspend fun parked(): ParkedAggregate? = ledger.parked(accepted.subscription, command.ref)

    private fun settlement(
        hop: Hop,
        status: CommandResult.Status,
        code: String,
        cause: Throwable? = null,
    ): Settlement = Settlement(
        CommandResult(
            commandId = command.id,
            requestId = command.requestId,
            correlationId = command.id,
            ref = command.ref,
            hop = hop,
            function = FunctionInfo(FunctionKind.COMMAND, "vault", "item", "Store"),
            status = status,
            error = ErrorInfo(code, "MESSAGE-SECRET"),
            signalTime = 1L,
        ),
        cause = cause,
    )

    @Test
    fun `a refusal met by a retry of a failure is retried too, and parked with the code it was refused with`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()

            accepted.run(model, command) {
                now.addAndGet(20)
                if (attempts.incrementAndGet() == 1) {
                    settlement(
                        Hop.committed("vault"),
                        CommandResult.Status.FAILED,
                        FrameworkCodes.STORAGE_UNAVAILABLE,
                        StorageUnavailableException("STORE-SECRET"),
                    )
                } else {
                    settlement(
                        Hop.accepted("vault"),
                        CommandResult.Status.REJECTED,
                        FrameworkCodes.COMMAND_MALFORMED,
                    )
                }
            }

            // The first refusal did not end it: three retries fill the window.
            attempts.get().assert().isEqualTo(4)
            val parked = parked()!!
            parked.skipOnly.assert().isTrue()
            // Of the last attempt: the storage failed before it.
            parked.reason.assert()
                .endsWith(
                    "c-1 (request r-1): ${FrameworkCodes.COMMAND_UNKNOWN}, " +
                        "refused with ${FrameworkCodes.COMMAND_MALFORMED}",
                )
                .doesNotContain("SECRET")
            accepted.stats().retrying.assert().isEqualTo(0)
        }

    @Test
    fun `a voided request settles at accepted, so it is neither retried nor parked`(): Unit = runBlocking {
        val attempts = AtomicInteger()

        accepted.run(model, command) {
            attempts.incrementAndGet()
            settlement(
                Hop.accepted("vault"),
                CommandResult.Status.REJECTED,
                FrameworkCodes.COMMAND_REQUEST_VOIDED,
            )
        }

        attempts.get().assert().isEqualTo(1)
        parked().assert().isNull()
    }

    @Test
    fun `the code of a refusal is recorded without control characters, and a blank one not at all`() {
        // Another node's reply gives it, as any text.
        fun reason(refusedCode: String?) = AcceptedCommands.formatReason(
            model,
            command,
            FrameworkCodes.COMMAND_UNKNOWN,
            cause = null,
            refusedCode = refusedCode,
        )

        val unnamed = reason(null)
        unnamed.assert().endsWith("c-1 (request r-1): ${FrameworkCodes.COMMAND_UNKNOWN}")
        reason(" ").assert().isEqualTo(unnamed)
        reason("vault.full\nINFO forged").assert().isEqualTo("$unnamed, refused with vault.full INFO forged")
        AcceptedCommands.containsCommand(reason("vault.full"), command.id).assert().isTrue()
    }
}

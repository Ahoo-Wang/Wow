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

package me.ahoo.wow.runtime.command

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.failed
import me.ahoo.wow.runtime.wait.reachedResult
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.FailureClass
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/** How the intake's subscription classifies a command that settled FAILED, by its code as a saga's command is. */
class IntakeFailuresTest {
    private val command = Command("c-1", "r-1", ITEM.ref(TENANT, "i-1"), Reserve(1))

    private fun failed(code: String, cause: Throwable? = null): Settlement {
        val function = FunctionInfo(FunctionKind.COMMAND, STOCK, "item", "Reserve")
        val result = reachedResult(command, function, Hop.committed(STOCK), 0L).failed(code, "$code happened")
        return Settlement(result, cause = cause)
    }

    private fun classOf(settlement: Settlement): FailureClass =
        RuntimeFailures.DEFAULT.classify(failureOf(command.id, command.ref, settlement), null)

    @Test
    fun `a store that is unavailable is systemic, whether or not the refusal carries its cause`() {
        // A refusal from the owner over the cluster channel carries only its code.
        classOf(failed(ResultCodes.STORAGE_UNAVAILABLE)).assert().isEqualTo(FailureClass.SYSTEMIC)
        val local = failed(ResultCodes.STORAGE_UNAVAILABLE, StorageUnavailableException("the log is down"))
        classOf(local).assert().isEqualTo(FailureClass.SYSTEMIC)
        failureOf(command.id, command.ref, local).cause.assert().isInstanceOf(StorageUnavailableException::class.java)
    }

    @Test
    fun `a failed handling names its cause by its class, never by the values its message carries`() {
        // #6796: the problem's message is kept in the parked reason of the intake's subscription.
        val cause = UnsupportedOperationException("secret jdbc:postgresql://db-internal:5432/stock?password=hunter2")
        val failure = failureOf(command.id, command.ref, failed(ResultCodes.FAILED, cause))
        failure.message.assert().doesNotContain("secret", "hunter2").contains(cause.javaClass.name)
        FailureReasons.DEFAULT.reasonOf(failure).assert().doesNotContain("secret", "hunter2", "db-internal")
    }

    @Test
    fun `a wait that ran out is backpressure, and a failed handling recoverable`() {
        classOf(failed(ResultCodes.WAIT_TIMEOUT)).assert().isEqualTo(FailureClass.BACKPRESSURE)
        classOf(failed(ResultCodes.FAILED)).assert().isEqualTo(FailureClass.RECOVERABLE)
        failureOf(command.id, command.ref, failed(ResultCodes.FAILED)).message.assert()
            .isEqualTo("The command c-1 on ${command.ref} failed: ${ResultCodes.FAILED} ${ResultCodes.FAILED} happened")
    }

    @Test
    fun `an unknown outcome from a deterministic lookup failure is recoverable so delivery parks instead of looping`() {
        // #8159: a deterministic decode/lookup error answered CommandOutcome.Unknown classifies as RECOVERABLE
        // (bounded retries then parks), never infinite backpressure retries.
        val deterministic = failed(ResultCodes.UNKNOWN, IllegalStateException("corrupt stored record"))
        classOf(deterministic).assert().isEqualTo(FailureClass.RECOVERABLE)
        val unavailable = failed(ResultCodes.UNKNOWN, StorageUnavailableException("the log is down"))
        classOf(unavailable).assert().isEqualTo(FailureClass.SYSTEMIC)
    }

    @Test
    fun `a decision its bound ended is the aggregate's own failure, one a store's time limit ended is counted`() {
        // #8484 with D548: the intake's own aggregate hung, as a handler's timeout is; a store's limit hangs for all.
        val hung = DecideTimeoutException.bound(Reserve::class.java, 2.minutes)
        val bounded = intakeFailureOf(command.id, command.ref, failed(ResultCodes.DECIDE_TIMEOUT, hung))
        bounded.assert().isInstanceOf(AggregateOwnFailure::class.java)
        (bounded as HungDecisionException).problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_DECIDE_TIMEOUT)
        RuntimeFailures.DEFAULT.classify(bounded, null).assert().isEqualTo(FailureClass.RECOVERABLE)

        val limited = DecideTimeoutException.store(
            Reserve::class.java,
            "decide function",
            StorageTimeoutException(java.time.Duration.ofSeconds(30)),
        )
        val store = intakeFailureOf(command.id, command.ref, failed(ResultCodes.DECIDE_TIMEOUT, limited))
        store.assert().isNotInstanceOf(AggregateOwnFailure::class.java)
        RuntimeFailures.DEFAULT.classify(store, null).assert().isEqualTo(FailureClass.RECOVERABLE)
    }
}

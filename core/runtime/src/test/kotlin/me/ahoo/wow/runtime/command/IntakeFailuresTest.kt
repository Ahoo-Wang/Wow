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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.failed
import me.ahoo.wow.runtime.wait.reachedResult
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.FailureClass
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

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
    fun `an unknown outcome left by a call that timed out is backpressure, so the intake delivers it again`() {
        // The call the command's decision made may have taken effect: delivering the command again makes the same call.
        val open = WowProblemException(
            FrameworkCodes.WAIT_TIMEOUT,
            504,
            RetryAdvice.SAME_REQUEST,
            1.seconds,
            "The payment did not answer in time.",
        )
        classOf(failed(ResultCodes.UNKNOWN, open)).assert().isEqualTo(FailureClass.BACKPRESSURE)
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

    @Test
    fun `a load that overran while its log answered is recoverable, so the intake parks its aggregate alone`() {
        // #10696: neither an outage, which pauses the partition, nor the hung decision its bound ended.
        val overrun = DecideTimeoutException.load(command.ref, 512, 5.seconds)
        val here = intakeFailureOf(command.id, command.ref, failed(ResultCodes.DECIDE_TIMEOUT, overrun))
        // Another node's reply carries only the code.
        val elsewhere = intakeFailureOf(command.id, command.ref, failed(ResultCodes.DECIDE_TIMEOUT))
        for (failure in listOf(here, elsewhere)) {
            failure.assert().isNotInstanceOf(AggregateOwnFailure::class.java)
            RuntimeFailures.DEFAULT.classify(failure, null).assert().isEqualTo(FailureClass.RECOVERABLE)
        }
    }

    @Test
    fun `an intake rejection without a receipt target omits the rejection message from debug logs`(): Unit =
        runBlocking {
            val marker = "MARKER-RECEIPT-SECRET-7733"
            val topics = InMemoryTopics(1)
            val receipts = IntakeReceipts(STOCK, SourceTopics(topics, producer = topics))
            val wire = CommandWire(
                id = command.id,
                requestId = command.requestId,
                type = "stock.item.Reserve",
                ref = command.ref,
                body = JsonNodeFactory.instance.objectNode(),
                replyTo = null,
            )
            val logger = LoggerFactory.getLogger(CommandIntake::class.java) as Logger
            val previous = logger.level
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.level = Level.DEBUG
            logger.addAppender(appender)
            try {
                receipts.rejected(wire, ErrorInfo("stock.item.empty", "Sensitive: $marker"), wait = null)
            } finally {
                logger.detachAppender(appender)
                logger.level = previous
            }
            val debug = appender.list.filter { it.level == Level.DEBUG }
            debug.assert().hasSize(1)
            debug.single().formattedMessage.assert()
                .contains(wire.id, "${command.ref}", "stock.item.empty")
                .doesNotContain(marker)
        }
}

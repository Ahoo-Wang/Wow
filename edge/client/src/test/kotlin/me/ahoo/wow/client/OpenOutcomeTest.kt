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

package me.ahoo.wow.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test

/** What an exchange that an earlier attempt left open ends as when a later attempt fails outside the transport. */
class OpenOutcomeTest {
    private val open =
        Answer.Problem(PeerProblem(503, FrameworkCodes.COMMAND_UNKNOWN, null, null, RetryAdvice.SAME_REQUEST, null))

    @Test
    fun `a fatal error is thrown wherever the failure holds it, not kept as the open outcome's (#11233)`(): Unit =
        runBlocking {
            val fatal = OutOfMemoryError("heap")
            listOf(
                fatal,
                IllegalStateException("The token could not be read.", fatal),
                IllegalStateException("The token could not be read.").apply { addSuppressed(fatal) },
            ).forEach { failure ->
                runCatching { OpenOutcome.endedBy(open, failure) }.exceptionOrNull().assert()
                    .describedAs(failure.toString()).isSameAs(fatal)
            }
        }

    @Test
    fun `any other failure leaves the outcome open`(): Unit = runBlocking {
        listOf(
            IllegalStateException("The token could not be read.", StackOverflowError()),
            // Not the caller's own, which is still active: whoever ended with that error reports it.
            CancellationException("The token's read was cancelled.", OutOfMemoryError("Not followed.")),
            LinkageError("The token's reader."),
        ).forEach { failure ->
            val ended = OpenOutcome.endedBy(open, failure).problem
            ended.code.assert().describedAs(failure.toString()).isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            ended.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        }
    }

    @Test
    fun `with nothing open the failure is thrown as it is`(): Unit = runBlocking {
        val failure = IllegalStateException("The token could not be read.", OutOfMemoryError("heap"))
        runCatching { OpenOutcome.endedBy(null, failure) }.exceptionOrNull().assert().isSameAs(failure)
    }
}

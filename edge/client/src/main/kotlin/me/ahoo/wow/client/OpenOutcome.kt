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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.Fatals

/**
 * How an HTTP exchange preserves an earlier attempt whose outcome is unknown (`SAME_REQUEST`) across subsequent retry
 * attempts (#6806, #10749, #11022).
 */
internal object OpenOutcome {
    /** [answer] when it is a problem [kind] retries; null otherwise. */
    fun retryableOf(answer: Answer<*>, kind: Exchange): Answer.Problem? =
        (answer as? Answer.Problem)?.takeIf { kind.retries(it.problem) }

    /** The first problem that leaves a command's outcome open: [open], else [answer] where that attempt may be done. */
    fun openAfter(open: Answer.Problem?, answer: Answer.Problem, kind: Exchange): Answer.Problem? =
        open ?: answer.takeIf { kind == Exchange.COMMAND && it.problem.mayHaveCommitted }

    /**
     * What a request whose last attempt [answer]ed ends as: that answer, unless an attempt before it left the outcome
     * [open], one a retry with the same request id settles. Then it is open until an answer says what came of it
     * ([PeerProblem.tellsOutcome]): that attempt's problem, still unknown (#6806), also where this one says that it
     * committed nothing itself. One that leaves the outcome unknown itself ([PeerProblem.mayHaveCommitted]), to be
     * asked for again with the same id, ends it as it is. A stream is handed on with what is [open], as its last result
     * is yet to come ([Answer.Ok.open]).
     */
    fun <T> endOf(answer: Answer<T>, open: Answer.Problem?): Answer<T> {
        if (open?.problem?.retry != RetryAdvice.SAME_REQUEST) return answer
        return when (answer) {
            is Answer.Ok -> Answer.Ok(answer.value, open.problem)
            is Answer.Problem -> {
                val unknown = answer.problem.mayHaveCommitted && answer.problem.retry == RetryAdvice.SAME_REQUEST
                if (answer.problem.tellsOutcome || unknown) answer else open
            }
        }
    }

    /**
     * What an exchange whose earlier attempt left [open] ends as when a later attempt fails with [failure] outside the
     * transport's `IOException` handling (for example, a credential or endpoint resolver throwing, #11022): when
     * [open] is an open command outcome (`SAME_REQUEST`), returns it with [failure] attached as suppressed — unless
     * there is a fatal JVM error in it ([Fatals.fatalIn]) or it is the caller's own cancellation, each of which is
     * thrown. So it is for a lookup that did not end ([LookupTimedOut]) and for a context no longer reached
     * (`Misuse.State`): neither says what came of the attempt that was sent.
     *
     * When nothing is open (or for a query), a lookup that did not end is `wow.peer.unavailable`, not retried here, as
     * each retry would wait as long again; any other [failure] is rethrown, a context that was never reached among
     * them, which is the code's mistake.
     */
    suspend fun endedBy(open: Answer.Problem?, failure: Throwable): Answer.Problem {
        if (open?.problem?.retry != RetryAdvice.SAME_REQUEST) {
            if (failure !is LookupTimedOut) throw failure
            return Answer.Problem(
                PeerProblem.of(FrameworkCodes.PEER_UNAVAILABLE, failure.message.orEmpty(), failure),
            )
        }
        Fatals.fatalIn(failure)?.let { throw it }
        currentCoroutineContext().ensureActive()
        return Answer.Problem(open.problem.suppressing(failure))
    }
}

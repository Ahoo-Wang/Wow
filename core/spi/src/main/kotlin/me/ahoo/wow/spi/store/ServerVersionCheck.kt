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

package me.ahoo.wow.spi.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import kotlin.time.Duration

/**
 * The read of a server's version that a backend makes once at its start, which advises and refuses nothing: a read that
 * fails is told to the node's observer ([NodeStepFailed.Step.SERVER_VERSION], the exception's class alone) and to the
 * backend, which logs it, and the start goes on (#11565). An error fatal to the JVM passes ([Fatals]), and so does the
 * cancellation of a caller that suspends ([probeSuspend]).
 *
 * Both probes answer null only for a read that failed: a server that names no version answers an empty text, which each
 * backend tells as a version it does not recognize.
 */
@InternalWowApi
object ServerVersionCheck {
    /** What the blocking [read] of the server of [target] answers, null when it failed: [onFailure] was told why. */
    fun probe(
        target: String,
        observer: Observer = Observer.NONE,
        onFailure: (Exception) -> Unit,
        read: () -> String?,
    ): String? = try {
        read().orEmpty()
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        Fatals.fatalIn(failure)?.let { throw it }
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, target, failure))
        onFailure(failure)
        null
    }

    /**
     * What [read] of the server of [target] answers, within [timeout] when there is one; null when it failed, which
     * [onFailure] was told, or ran out of its time, which [onTimeout] was.
     */
    suspend fun probeSuspend(
        target: String,
        observer: Observer = Observer.NONE,
        timeout: Duration? = null,
        onFailure: (Exception) -> Unit,
        onTimeout: (TimeoutCancellationException) -> Unit = onFailure,
        read: suspend () -> String?,
    ): String? = try {
        val answer = if (timeout != null) withTimeout(timeout) { read() } else read()
        answer.orEmpty()
    } catch (timedOut: TimeoutCancellationException) {
        // The time that ran out may be the caller's, not the read's: that is its cancellation, and no failed probe.
        currentCoroutineContext().ensureActive()
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, target, timedOut))
        onTimeout(timedOut)
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        Fatals.fatalIn(failure)?.let { throw it }
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, target, failure))
        onFailure(failure)
        null
    }
}

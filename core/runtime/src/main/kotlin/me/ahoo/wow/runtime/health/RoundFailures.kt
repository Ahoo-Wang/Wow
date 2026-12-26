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

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.spi.Fatals

/**
 * What failed in one round of a loop that has several parts, by part: one that fails leaves the others to run, and the
 * round fails at its end, naming every part that did ([failure], [throwAll]).
 */
internal class RoundFailures {
    private val failed = LinkedHashMap<String, Exception>()

    /** Runs [block], the [part] of the round, and keeps its failure: what it returned, null when it failed. */
    suspend fun <T : Any> attempt(part: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Thrown once the other parts are done ([throwAll]).
        failure: Exception,
    ) {
        Fatals.fatalIn(failure)?.let { throw it }
        record(part, failure)
        null
    }

    /** Records that [part] failed with [failure] while the rest of the round went on. */
    fun record(part: String, failure: Exception) {
        synchronized(failed) { failed[part] = failure }
    }

    /** What the round failed with, naming every part that did; null when none did. */
    fun failure(): RoundFailure? = synchronized(failed) {
        val entries = failed.entries.toList()
        val first = entries.firstOrNull()?.value ?: return null
        RoundFailure("${entries.joinToString { it.key }} failed", first).also { round ->
            entries.drop(1).forEach { round.addSuppressed(it.value) }
        }
    }

    /** Throws the [failure], when there is one. */
    fun throwAll() {
        failure()?.let { throw it }
    }
}

/**
 * A round of which a part failed while the others went on. Its [message] is Wow's own, the parts' names or their count
 * and nothing of what they failed with, so [LoopReport] logs it; the health shows the class of its [cause], the first
 * failure.
 */
internal class RoundFailure(override val message: String, override val cause: Exception) :
    RuntimeException(message, cause)

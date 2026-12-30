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

package me.ahoo.wow.elasticsearch.events

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How long an [ElasticsearchEventSink] whose events index was refused answers with that refusal instead of asking
 * Elasticsearch again: [FIRST] after the first, twice as long after each one that follows, at most [LONGEST]. Every way
 * into [ElasticsearchEventSink.prepare] shares it (batched writes, lone retries, access stamps, eager preparation), so
 * an index only an operator can mend costs a few metadata requests a minute, not one or more per record.
 *
 * Not safe for concurrent use: the Sink reads and changes it under its preparation lock.
 */
internal class ElasticsearchRefusalBackoff(private val timeSource: TimeSource = TimeSource.Monotonic) {
    private var pause: Duration = Duration.ZERO
    private var until: TimeMark? = null
    private var last: SinkRefusedException? = null

    /** The refusal to answer with now; null once its pause is over, or when there is none. */
    fun active(): SinkRefusedException? = last?.takeIf { until?.hasNotPassedNow() == true }

    /**
     * Backs off after [refused], longer than after the one before it, and returns it. While the pause of the one before
     * lasts, returns that one and backs off no longer: writes in flight together meet one missing index each on its own.
     */
    fun record(refused: SinkRefusedException): SinkRefusedException {
        active()?.let { return it }
        pause = if (pause == Duration.ZERO) FIRST else minOf(pause * 2, LONGEST)
        until = timeSource.markNow() + pause
        last = refused
        return refused
    }

    /** The index is no longer refused: the next refusal starts from [FIRST] again. */
    fun clear() {
        pause = Duration.ZERO
        until = null
        last = null
    }

    /**
     * Runs [block], a preparation under the Sink's lock: what no retry mends, an index that is not as declared or a
     * request the account is not granted, fails as [SinkRefusedException] in the same words, which the next
     * preparations answer with until its backoff is over. An unavailable cluster and a removed index are thrown as
     * they are, and end the backoff: the runtime has its own for them.
     */
    inline fun <T> run(fallbackMessage: () -> String, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: StorageUnavailableException) {
        clear()
        throw unavailable
    } catch (removed: SinkDestinationRemovedException) {
        clear()
        throw removed
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any other failure to prepare is the destination's, not a record's.
        failure: Exception,
    ) {
        throw record(SinkRefusedException(failure.message ?: fallbackMessage(), failure))
    }

    companion object {
        val FIRST: Duration = 1.seconds
        val LONGEST: Duration = 30.seconds
    }
}

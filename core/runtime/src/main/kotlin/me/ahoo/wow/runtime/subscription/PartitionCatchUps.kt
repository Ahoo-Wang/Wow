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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.spi.Fatals
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The largest backlog a partition reads without a catch-up permit ([SubscriptionOptions.maxCatchUps]), in sequences
 * from its furthest-behind worker's cursor to the head it opened behind: an upper bound on its entries, since a
 * placeholder takes a sequence too.
 *
 * What decides it is the gap a planned hand-over or a fail-over leaves, which must fit. A partition starts behind by
 * the commands committed without its lease while it moved, which still run so that a move never stops them: their
 * rate in the partition times how long the move took. In CI's e3-handover step (E3 at 50/s over three nodes, one
 * stopped gracefully, then restarted), the moved partitions on MongoDB started behind by at most 495 (taking over) and
 * 465 (handing back). A gap past it waits for a permit behind the node's other catch-ups, as on a higher rate or a
 * longer move. The page is no larger, because a backlog that fits it is read at once: on a node's first activation
 * over a history migrate-data imported, each partition of an aggregate's log is thousands of entries behind, and waits
 * its turn.
 */
internal const val SMALL_BACKLOG = 512

/**
 * Hooks [WorkerStarts.opening] hands [PartitionRunner.start] for placing untold starts (non-sink workers together,
 * unprepared sinks individually after prepare) and searching for the instants others start at.
 */
internal class PartitionOpening(
    val place: (suspend () -> Unit)? = null,
    val workerPlaces: Map<SubscriptionWorker, suspend () -> Unit> = emptyMap(),
    val searches: List<StartSearch> = emptyList(),
    /** Re-checks the stored checkpoints of the workers given, none of which reads yet, for those on their first read. */
    val syncFirstReads: (suspend (List<SubscriptionWorker>) -> Unit)? = null,
)

/**
 * The workers a partition [started] further behind the source's head, [target], than [SMALL_BACKLOG], and those added
 * as far behind meanwhile: all of them wait for one catch-up permit, until [begun], and [tracked] (the store-bound
 * among them, or sinks alone when no store-bound exists) hold the permit until each caught up (#7953).
 */
internal class CatchUpCohort(
    val target: Long,
    val started: List<SubscriptionWorker>,
    initialTracked: List<SubscriptionWorker>,
) {
    val tracked = CopyOnWriteArrayList(initialTracked)
    val begun = CompletableDeferred<Unit>()
}

/**
 * Prepares [worker]'s [me.ahoo.wow.spi.sink.PreparableSink] before it places its first checkpoint or takes any entry:
 * failures pause this worker's partition and retry with [systemic] backoff until preparation succeeds.
 */
internal suspend fun prepareWorker(worker: SubscriptionWorker, systemic: SystemicFailureOptions) {
    val preparation = worker.subscription.externalSink?.preparation ?: return
    var attempt = 0
    while (!preparation.done) {
        try {
            preparation.ensure()
        } catch (cancelled: CancellationException) {
            Fatals.fatalIn(cancelled)?.let { throw it }
            currentCoroutineContext().ensureActive()
            attempt++
            worker.pause.failedPreparation(cancelled)
            delay(systemic.backoff(attempt))
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            attempt++
            worker.pause.failedPreparation(failure)
            delay(systemic.backoff(attempt))
        }
    }
    if (attempt > 0) {
        worker.pause.prepared()
    }
}

/** How often a partition holding a catch-up permit looks whether it has caught up. */
internal val CAUGHT_UP_CHECK = 100.milliseconds

/** How long a worker that takes nothing keeps its partition's catch-up permit. */
internal val STALLED = 30.seconds

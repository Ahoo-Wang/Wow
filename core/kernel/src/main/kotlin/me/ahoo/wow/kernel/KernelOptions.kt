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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.reservation.KeyReservations
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The tuning of a [Kernel], internal to Wow: the host builds it, [recentRequests], [maxEarlyWait] and
 * [snapshotLoadTimeout] from `wow.state-cache.recent-requests`, `wow.timers.max-early-wait` and the snapshot load
 * timeout of the host's configuration, the rest from Wow's defaults:
 * - [maxAttempts]: the times a command is decided again after a version conflict before it is answered as contended;
 * - [verifyDecidePurity]: whether every decide function is checked not to change the state it was given (the test
 *   DSL turns it on; it costs two serializations of the state per command);
 * - [reservationTtl]: how long an attempt's hold of a key is live;
 * - [maxEarlyWait]: how long a scheduled command due later by the kernel's clock is held for its slot before it fails
 *   as not due, to be sent again;
 * - [recentRequests]: the requests each cached aggregate keeps of those it committed last, so that most commands skip
 *   looking their request id up (0 looks every one up);
 * - [maxReplay]: the most streams a read of a state at a version folds ([Kernel.stateAt]): a state further from its
 *   snapshot, or from version 1 without one, is refused with [ReplayLimitExceededException], which names the
 *   aggregate, instead of replaying a long history on one read. It bounds too the replay of the state before a
 *   retried stream that transferred an aggregate under an access policy: past it, whether the caller may be answered
 *   cannot be decided, and the retry is answered as unknown;
 * - [snapshotLoadTimeout]: how long a cache miss waits for its snapshot
 *   ([SnapshotStore.load][me.ahoo.wow.spi.snapshot.SnapshotStore.load], or the one-round-trip read of the snapshot with
 *   its tail) before it takes it as failed and replays the log: a snapshot is only a cache, so a store that stops
 *   answering costs a replay, not the command's wait;
 * - [logReadTimeout]: how long a read of the event log waits for it, below the wait timeout, so a slow or hung store
 *   fails cleanly within the caller's wait. It means one of two things:
 *     - in the command and `/state` paths (tail, replay, duplicate lookup, version slot, trace), the wait in all. The
 *       reads that load one command's state (its tail's first page, the rest of a longer one, a replay) wait that long
 *       together, not each. A load that runs out of it fails as `wow.command.decide-timeout` (504,
 *       [DecideTimeoutException]) when the log had answered, and as `wow.storage.unavailable` (503,
 *       [me.ahoo.wow.spi.StorageUnavailableException]) when it never did; any other read fails as unavailable;
 *     - when a subscription rebuilds a state, the wait for each answer of the log: a long replay the log keeps
 *       answering is bounded by the handler's own timeout, and a log that stops answering fails as unavailable.
 *
 * Fields may be added.
 */
@InternalWowApi
@Poko
class KernelOptions(
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val verifyDecidePurity: Boolean = false,
    val reservationTtl: Duration = DEFAULT_RESERVATION_TTL,
    val maxEarlyWait: Duration = DEFAULT_MAX_EARLY_WAIT,
    val recentRequests: Int = Kernel.DEFAULT_RECENT_REQUESTS,
    val maxReplay: Int = DEFAULT_MAX_REPLAY,
    val snapshotLoadTimeout: Duration = DEFAULT_SNAPSHOT_LOAD_TIMEOUT,
    val logReadTimeout: Duration = DEFAULT_LOG_READ_TIMEOUT,
) {
    init {
        require(maxAttempts >= 1) { "At least one attempt." }
        require(recentRequests >= 0) { "The recent requests kept per aggregate are never negative." }
        require(!maxEarlyWait.isNegative()) { "The maximum early wait is never negative." }
        require(maxReplay >= 1) { "A replay folds at least one stream." }
        require(snapshotLoadTimeout.isPositive()) { "A snapshot load's timeout is positive." }
        require(logReadTimeout.isPositive()) { "A log read's timeout is positive." }
    }

    @InternalWowApi
    companion object {
        const val DEFAULT_MAX_ATTEMPTS: Int = 3
        val DEFAULT_RESERVATION_TTL: Duration = KeyReservations.DEFAULT_TTL
        val DEFAULT_MAX_EARLY_WAIT: Duration = 5.seconds

        /**
         * How long a cache miss waits for its snapshot by default: far above a healthy read by key, and with the replay
         * and the append still inside the default wait (10 seconds), so a command whose snapshot store is down still
         * answers at its commit.
         */
        val DEFAULT_SNAPSHOT_LOAD_TIMEOUT: Duration = 2.seconds

        /**
         * How long a command's or `/state`'s event log read (tail, replay, duplicate lookup) waits by default: below
         * the default wait timeout (10 seconds), matching the backends' append timeout, so a slow or hung store fails
         * the read within the wait.
         */
        val DEFAULT_LOG_READ_TIMEOUT: Duration = 5.seconds

        /**
         * The most streams a read of a state at a version folds by default: a long history read whole on one request
         * costs memory and time the request is not worth; an aggregate's snapshots keep its reads within it.
         */
        const val DEFAULT_MAX_REPLAY: Int = 10_000
    }
}

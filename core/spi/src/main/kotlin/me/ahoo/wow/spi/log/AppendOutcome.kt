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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException

/**
 * How an append ended: what is known of the stream is a value. An exception says nothing of it, and is read as
 * [Unknown] ([EventLog.append]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. The
 * `else` reads a case as [Unknown]: whether the stream committed is not known, and reading it back tells. That is
 * safe for every case, since it never takes a stream that may have committed as one that did not; a caller that can
 * tell a case answers it as the case says ([Unwritable]: as the failure its [Unwritable.cause] is).
 */
@WowSpi
sealed interface AppendOutcome {
    /**
     * The stream is committed at [position].
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Committed @InternalWowApi constructor(val position: LogPosition) : AppendOutcome {
        companion object {
            /** A Committed of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(position: LogPosition): Committed = Committed(position)
        }
    }

    /**
     * A stream with the same tenant and request id is already committed: [existing]. Of the aggregate type, or, on a
     * backend whose request key is narrower, as MongoDB's, of the partition alone ([EventLog]).
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class AlreadyCommitted @InternalWowApi constructor(val existing: EventStreamRecord) : AppendOutcome {
        companion object {
            /** An AlreadyCommitted of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(existing: EventStreamRecord): AlreadyCommitted = AlreadyCommitted(existing)
        }
    }

    /**
     * Another stream already holds the version; the aggregate is at [currentVersion].
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Conflict @InternalWowApi constructor(val currentVersion: Int) : AppendOutcome {
        companion object {
            /** A Conflict of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(currentVersion: Int): Conflict = Conflict(currentVersion)
        }
    }

    /**
     * Whether the append committed is unknown, for example after a timeout. The version slot decides it: read the
     * stream at the appended version before deciding again.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Unknown @InternalWowApi constructor(val cause: Throwable) : AppendOutcome {
        companion object {
            /** An Unknown of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(cause: Throwable): Unknown = Unknown(cause)
        }
    }

    /**
     * The backend refuses the stream as it is, for good, and nothing was committed: a value it cannot store (a decimal
     * MongoDB cannot keep exactly, a `\u0000` PostgreSQL's `jsonb` does not take), an identifier too long for its
     * index. Appending it again is refused the same way, so it is neither retried nor read back. In a group
     * ([EventLog.appendAll]) it fails that stream alone.
     *
     * [cause] says why, and is a [StorageRefusedException] with the driver's exception as its own cause, never the
     * driver's exception itself: the command fails with it, and a subscription whose handler sent the command on the
     * same node then parks its aggregate at once, where it would spend its retries on a failure it does not know.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Rejected @InternalWowApi constructor(val cause: Throwable) : AppendOutcome {
        companion object {
            /** A Rejected of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(cause: Throwable): Rejected = Rejected(cause)
        }
    }

    /**
     * The stream was surely not appended, and [cause] says why. One of three:
     * - the store was not reached before the stream was sent: no connection, or the time to append it had passed.
     *   [cause] is then a [StorageUnavailableException], and the same append may be taken once the store is back;
     * - the stream was sent, and the store's answer proves that it applied nothing: MongoDB's error label
     *   `NoWritesPerformed`, or PostgreSQL's cancel at its bound of the append's first statement, which rolled back
     *   before anything committed. The same append may be taken again, as after the first;
     * - the store, as it now stands, cannot take the stream: its aggregate's collection or table is one the store
     *   cannot make sure of (one missing where the schema is not made, a grant missing, keys or a format that do not
     *   match). A group ([EventLog.appendAll]) answers each stream of such an aggregate type with it, and goes on with
     *   the others. Unlike [Rejected], the same append may be taken once an operator changes the store.
     *
     * A caller fails with [cause], and nothing is read back. A caller that does not know the case may read it as
     * [Unknown], which is safe ([AppendOutcome]), but never does so when it can tell. A backend answers it only for
     * what it knows: a stream that was sent is [Unknown], unless the store's answer proves that it applied nothing.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Unwritable @InternalWowApi constructor(val cause: Throwable) : AppendOutcome {
        companion object {
            /** An Unwritable of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(cause: Throwable): Unwritable = Unwritable(cause)
        }
    }

    /**
     * The stream's request was voided ([EventLog.voidRequest]) before any stream of it committed, and nothing was
     * committed: the void holds the request key, so no append of the request ever commits. It is final for the
     * request, never retried and never read back; the command is sent again under a new request id. In a group
     * ([EventLog.appendAll]) it fails that stream alone, and the aggregate's later streams follow it
     * ([notAppendedAfter]).
     *
     * [sourceAppendId] is what the void holds ([RequestLookup.Voided.sourceAppendId]), never the refused stream's.
     *
     * Construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Voided @InternalWowApi constructor(val sourceAppendId: String?) : AppendOutcome {
        init {
            require(sourceAppendId == null || sourceAppendId.isNotBlank()) { "A void's sourceAppendId is never blank." }
        }

        companion object {
            /** A Voided of [sourceAppendId], null when the void holds none. */
            @JvmStatic
            fun of(sourceAppendId: String?): Voided = Voided(sourceAppendId)
        }
    }
}

/**
 * The outcome of a stream that came after [failed], of the same aggregate, in one [EventLog.appendAll], when [failed]
 * did not commit ([outcome]): not appended, a conflict at the version [outcome] leaves the aggregate at, the
 * conflict's own when [outcome] is one, else the version before [failed]'s. Only for a stream that no write may have
 * carried: one that a write may have carried keeps its own outcome, and one behind an [AppendOutcome.Unwritable] is
 * unwritable as it is ([EventLog.appendAll]).
 */
@WowSpi
fun notAppendedAfter(failed: EventStreamRecord, outcome: AppendOutcome): AppendOutcome.Conflict =
    outcome as? AppendOutcome.Conflict ?: AppendOutcome.Conflict.of(failed.version - 1)

/**
 * Checks what [EventLog.appendAll] takes of one aggregate: its streams in consecutive versions, in order. A backend
 * that commits a group in one write relies on it to commit them as a prefix.
 */
@WowSpi
fun requireChains(streams: List<Append>) {
    val last = HashMap<AggregateRef, Int>()
    streams.forEach { append ->
        val stream = append.stream
        last.put(stream.ref, stream.version)?.let { previous ->
            require(stream.version == previous + 1) {
                "${stream.ref}'s streams in a group come in consecutive versions: ${stream.version} after $previous."
            }
        }
    }
}

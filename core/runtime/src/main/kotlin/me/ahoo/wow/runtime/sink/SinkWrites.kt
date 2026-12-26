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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.runtime.subscription.LeaderBatches
import me.ahoo.wow.runtime.subscription.RecordBudget
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.TransportUnavailableException
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * How much of a run's records [SinkWrites.write] made durable: the first [done] of them; when [failure] is not null,
 * the next one failed with it and the rest were not written.
 */
internal class Written(val done: Int, val failure: Throwable?)

/**
 * The writes of a sink subscription, of all its partitions together: each lane [write]s the records of a run
 * of one aggregate's entries, and the runs waiting together are written with one [Sink.write], of at most [maxBatch]
 * records, by at most [committers] writes at once, or [catchUp] while the writes are behind, so that a warehouse gets
 * one insert, one part or one `_bulk` for many commits instead of one each, and a broker sink keeps several batches in
 * flight.
 *
 * - **One per sink, [committers] writes in flight (1 by default)**: the batch grows with the load, up to [maxBatch],
 *   whatever partition each run is of. Group commits by partition would only cut it: on a sink that writes one batch
 *   at a time (ClickHouse's one insert), four of them carried half the commits an insert one did, draining a backlog.
 *   A sink whose destination absorbs concurrent batches (a topic producer) sets [committers] and [catchUp] above 1 to
 *   pipeline its sends while keeping the batches large; a paced sink always runs one write at a time.
 * - **Paced** ([Sink.minWriteInterval]): a write starts no sooner than the sink's interval after the previous one
 *   started, unless [maxBatch] records are waiting, and the runs arriving meanwhile join it. Without it, a sink whose
 *   write is fast is written as often as it returns, each write carrying only what arrived during the last: the
 *   ClickHouse sink's inserts took 7 ms under the rc drill's load, 3,250 a minute of a few rows each (#6494). Where the
 *   bytes the records hold are bounded ([RecordBudget]), one starts early too once those built leave no room for
 *   another ([RecordBudget.pressured]): large ones never come to [maxBatch], and a backlog of them would drain one
 *   bound an interval. While there is room it waits, however much of the bound is taken, so each early write is as
 *   large as the bound allows.
 *
 * - **Leader per slot, as [LeaderBatches]**: a run finding fewer than the limit leading, and no leader gathering, leads
 *   one at once; the runs arriving while it runs wait for the next, which a leader writes too, until its own run is
 *   written. Then it hands the lead to the oldest run still waiting. A batch takes whole runs, in the order they came,
 *   and at least one. When [catchUp] exceeds [committers], a full take with runs still waiting raises the limit to
 *   [catchUp], and a take under [retireBelow] lowers it back to [committers].
 * - **Durable before it returns**: a run's write returns once the [Sink.write] covering its records returned, so its
 *   entries are signalled and checkpointed only once their records are durable. The records of one aggregate keep
 *   their order: its lane writes its next run only after this one returned, so two runs of one aggregate are never in
 *   flight together.
 * - **Failures stay each aggregate's**: a batch the sink failed with [StorageUnavailableException],
 *   [TransportUnavailableException], [SinkDestinationRemovedException], [SinkRefusedException], a fatal error or its
 *   own [CancellationException] fails every run of it without isolating runs or records (unavailable and
 *   destination-removed errors pause the partitions; sink refusals fail the whole batch so the sink itself can back off
 *   preparation probes across both batched writes and lone retries). Any other failure of a batch of several runs
 *   writes each run alone, stopping immediately and failing remaining runs if any lone write hits a batch-level
 *   failure; a run that fails alone with its own error is written record by record: it answers the records written
 *   before the one that failed, and that one's failure, so only its aggregate is retried and parked, from that record.
 *   The leader writes them within its own run's timeout: at most [maxBatch] records, as the batch was. A leader that
 *   times out puts the runs it has not ended back, and the next leader goes on from them. The entry that failed is
 *   then handled alone by its lane, with one [Sink.write] of its own outside these batches, so no later batch
 *   carries it.
 */
internal class SinkWrites(
    private val sink: Sink,
    maxBatch: Int,
    interval: Duration = Duration.ZERO,
    time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    committers: Int = 1,
    catchUp: Int = committers,
    retireBelow: Int = if (catchUp > committers) maxBatch / RETIRE_FRACTION else 0,
    /** What bounds the bytes the records hold; null for no bound. */
    budget: RecordBudget? = null,
) : LeaderBatches<Written, SinkWrites.Run>(
    maxBatch,
    committers,
    catchUp,
    retireBelow,
    interval,
    time,
    pressured = { budget?.pressured == true },
) {
    init {
        require(maxBatch >= 1) { "A sink write batch holds at least one record." }
        budget?.onPressure(::recheck)
    }

    /**
     * Writes [records], a run of one aggregate's, with the runs waiting with it; how many are durable. What they hold
     * of the budget, [held], is given back as their write ends, before a leader decides when the next one starts.
     */
    suspend fun write(records: List<StateEventRecord>, held: RecordBudget.Grant? = null): Written =
        if (records.isEmpty()) Written(0, null) else submit(Run(records, held))

    /** Writes [batch] with one [Sink.write], and ends its runs. */
    @Suppress("TooGenericExceptionCaught") // Whatever the sink throws ends the runs of the batch, never the leader.
    override suspend fun writeBatch(batch: List<Run>) {
        // Fatal errors abort immediately before cancellation checks; the leader's own cancellation puts the batch back.
        try {
            sink.write(recordsOf(batch))
            for (i in batch.indices) {
                val run = batch[i]
                run.end(Written(run.records.size, null))
            }
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            currentCoroutineContext().ensureActive()
            handleBatchFailure(batch, failure)
        }
    }

    private fun failBatch(batch: List<Run>, failure: Throwable, from: Int = 0) {
        for (i in from until batch.size) {
            batch[i].end(Written(0, failure))
        }
    }

    private suspend fun handleBatchFailure(batch: List<Run>, failure: Throwable) {
        when {
            isBatchFailure(failure) -> failBatch(batch, failure)
            batch.size > 1 -> isolateRuns(batch)
            else -> batch.single().end(recordByRecord(batch.single().records, failure))
        }
    }

    private suspend fun isolateRuns(batch: List<Run>) {
        for (i in batch.indices) {
            val written = alone(batch[i].records)
            batch[i].end(written)
            val failure = written.failure
            if (failure != null && isBatchFailure(failure)) {
                failBatch(batch, failure, from = i + 1)
                return
            }
        }
    }

    /** Whether [failure] applies to the sink or batch as a whole and must fail remaining runs without isolating them. */
    private fun isBatchFailure(failure: Throwable): Boolean =
        failure is CancellationException ||
            failure is SinkDestinationRemovedException ||
            failure is SinkRefusedException ||
            failure is StorageUnavailableException ||
            failure is TransportUnavailableException

    private fun recordsOf(batch: List<Run>): List<StateEventRecord> {
        if (batch.size == 1) {
            return batch[0].records
        }
        var total = 0
        for (i in batch.indices) {
            total += batch[i].records.size
        }
        return ArrayList<StateEventRecord>(total).apply {
            for (i in batch.indices) {
                addAll(batch[i].records)
            }
        }
    }

    /** [records], one run's, written alone after its batch failed: the failure is then the run's own. */
    @Suppress("TooGenericExceptionCaught") // Any failure of one run's write is that run's.
    private suspend fun alone(records: List<StateEventRecord>): Written = try {
        sink.write(records)
        Written(records.size, null)
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        currentCoroutineContext().ensureActive()
        if (isBatchFailure(failure)) Written(0, failure) else recordByRecord(records, failure)
    }

    /**
     * [records], one run's that failed with [failure], written one at a time until one fails: how many were, and that
     * one's failure. A run of one record failed already.
     */
    @Suppress("TooGenericExceptionCaught") // A record's failure is its answer.
    private suspend fun recordByRecord(records: List<StateEventRecord>, failure: Throwable): Written {
        if (records.size == 1) {
            return Written(0, failure)
        }
        records.forEachIndexed { index, record ->
            try {
                sink.write(listOf(record))
            } catch (own: Throwable) {
                Fatals.fatalIn(own)?.let { throw it }
                currentCoroutineContext().ensureActive()
                return Written(index, own)
            }
        }
        return Written(records.size, null)
    }

    class Run(
        val records: List<StateEventRecord>,
        private val held: RecordBudget.Grant?,
    ) : LeaderBatches.Request<Written>() {
        override val size: Int get() = records.size

        fun end(written: Written) {
            // By the writer, not by the lanes as they go on: until then a leader would take these for no room left.
            held?.close()
            // A cancellation the sink met is its failure, not the waiting lane's own cancellation.
            val failure = written.failure
            result.complete(
                if (failure is CancellationException) {
                    Written(written.done, IllegalStateException(failure.message, failure))
                } else {
                    written
                },
            )
        }

        override fun fail(cause: Throwable) = end(Written(0, cause))
    }

    private companion object {
        /** Caught up once a take is under a quarter of a batch. */
        const val RETIRE_FRACTION = 4
    }
}

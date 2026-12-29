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

package me.ahoo.wow.mongo.log

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.TailPacer
import me.ahoo.wow.spi.log.TailSignal

/**
 * The open tails of a [MongoEventLog] of [partitions] partitions: each reads its partition on, a batch at a time
 * ([reads]), resolves the sequence it waits at ([missingSequencesOf], one a tail) and paces its polls ([pacer]).
 */
internal class MongoTails(
    private val partitions: Int,
    private val reads: MongoTailReads,
    private val pacer: TailPacer,
    private val dispatcher: CoroutineDispatcher,
    private val missingSequencesOf: (Int) -> MongoMissingSequences,
) {
    /** Every entry of [partition] after [after] ([MongoEventLog.tail]). */
    fun entries(partition: Int, after: Long?): Flow<LogEntry> = flow {
        readOn(partition, after, emptySet()) { batch, _ -> batch.entries.forEach { emit(it) } }
    }

    /**
     * The entries of [aggregates], at least one, in [partition] after [after], and how far each read went past the
     * last of them: a run of other aggregates' streams moves the reader's checkpoint as it is passed.
     *
     * Placeholders do not: the tail reads on after them ([TailBatch.through]) but tells the last stream
     * ([TailBatch.streamThrough]). Those behind a partition's last stream lie past its head, where no checkpoint may
     * be, and a tail that starts again before them steps over them once more.
     */
    fun signals(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> = flow {
        readOn(partition, after, aggregates) { batch, last ->
            batch.entries.forEach { emit(it) }
            val delivered = batch.entries.lastOrNull()?.position?.sequence ?: last
            if (batch.streamThrough > delivered) {
                emit(TailSignal.Advanced.of(LogPosition(partition, batch.streamThrough)))
            }
        }
    }

    /** Reads [partition] on from [after] and hands [deliver] each batch with the sequence it was read after. */
    private suspend fun readOn(
        partition: Int,
        after: Long?,
        aggregates: Set<String>,
        deliver: suspend (TailBatch, Long) -> Unit,
    ) {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        var last = after ?: 0L
        var idle = pacer.interval
        var woken = false
        val missingSequences = missingSequencesOf(partition)
        while (true) {
            val mark = pacer.mark(partition)
            val readAfter = last
            val batch = dispatcher.mongo { reads.read(partition, readAfter, aggregates) }
            deliver(batch, readAfter)
            last = batch.through
            // A filtered tail's progress is the run it went through, whether or not it holds an entry asked for.
            val found = batch.entries.isNotEmpty() || aggregates.isNotEmpty() && last > readAfter
            val missing = batch.missing
            // Once it closed a remainder, the tail reads again at once: the placeholder lets it on.
            val closed = missingSequences.met(missing, batch.sealing)
            if (!batch.again && !closed) {
                val pace = pacer.await(partition, mark, found, idle, woken && missing == null)
                idle = pace.idle
                woken = pace.woken
            }
        }
    }
}

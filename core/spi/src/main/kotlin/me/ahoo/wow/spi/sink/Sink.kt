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

package me.ahoo.wow.spi.sink

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.state.StateEventRecord
import kotlin.time.Duration

/**
 * Where a context's committed state events go: the Kafka Sink's topics, a warehouse's
 * tables. The runtime's sink subscription reads the log, builds the [StateEventRecord]s and hands them to [write]; it
 * owns the semantics around the write (checkpoints, retries, parking), so a sink only writes.
 *
 * - **Durable on return**: [write] returns once every record is durable where it goes (a broker's acknowledgement, a
 *   committed insert). The subscription moves its checkpoint only after that, so a crash never loses a record.
 * - **Idempotent by id**: publishing is at least once: a record may be written again after a crash, a
 *   retry or a replay, and an old owner of a partition may run beside the new one. Writing a record whose
 *   [StateEventRecord.id] was written before changes nothing a reader sees beyond a duplicate it drops by that id.
 * - **Order**: the records of one aggregate reach [write] in version order, one batch after the previous one has
 *   returned; a batch may hold records of several aggregates.
 * - **Failure**: [write] throws when not every record is durable; the subscription retries, then parks the
 *   aggregate. Some records of a failed batch may have been written already: the retry writes them again.
 * - **Batches** ([maxBatch]): a sink that takes more than one record at once is handed the records of every
 *   aggregate's commits waiting together, at most [maxBatch]; one that does not say is handed one record a call.
 * - **Paced** ([minWriteInterval]): a batching sink may ask for its writes to start no closer together than an
 *   interval, while there is room for more records; those arriving meanwhile join the next write.
 * - **Raw records**: [write] receives raw committed [StateEventRecord]s (`@Sensitive` and write-only values unmasked),
 *   as a store of the owner's; unlike the transport sink for published streams, a third-party sink writing to an
 *   outside destination publishes raw values unless it masks or strips them itself.
 */
@WowSpi
fun interface Sink {
    suspend fun write(records: List<StateEventRecord>)

    /**
     * The most records one [write] takes, 1 by default. Above 1, the sink subscription hands each aggregate's lane the
     * run of its commits waiting together, at most this many, and writes the runs of all its lanes waiting together
     * with one [write] of at most this many records. A commit whose events were all retired has no record, so a run
     * of this many commits holds at most this many records; the limit counts records. A run is one attempt within the
     * subscription handler's timeout, so this is sized for a write of this many records to fit it: a write that times
     * out costs the timeout, and its aggregate's next attempt writes one record alone.
     */
    val maxBatch: Int get() = 1

    /**
     * The least time between the starts of two [write]s, zero by default: a sink's next write starts no sooner than
     * this after its previous one started, unless [maxBatch] records are waiting, or the records built leave no room
     * for another in the memory the sink's records may take (its share of a tenth of the node's heap), and the records
     * arriving meanwhile join it. An idle sink writes at once; under load, one write per interval carries everything
     * that arrived, each record at most one interval late, as long as an interval's records fit that memory; a
     * backlog, whose batches are full or fill it, drains at the sink's full speed. A store that takes few large writes
     * better than many small ones sets it (a warehouse's insert, each a part per table).
     *
     * Taken only with [maxBatch] above 1. A run of the sink's subscription waits within its handler's timeout, so the
     * node refuses to start a sink whose interval is more than half that timeout.
     */
    val minWriteInterval: Duration get() = Duration.ZERO
}

/**
 * A [Sink] that is handed each record with its state, also where the aggregate's published stream leaves the state out
 * (`@AggregateRoot(publishState = false)`): a store of the service's own that computes values from it, which would
 * read as zero or empty without. What the stream carries to other contexts is not its concern.
 */
@InternalWowApi
interface StateSink

/**
 * A [Sink] whose destination tables or catalog metadata should be prepared eagerly on host startup
 * (for example, creating or validating tables and recording `wow_catalog` metadata for idle aggregates that receive no
 * new events).
 */
@InternalWowApi
interface PreparableSink {
    /**
     * Why the host must not start with this sink's destination as it is: a sentence naming the destination and what to
     * do, or null, the default, when nothing speaks against it. The host asks before the node starts, once its stores'
     * schemas exist. It only reads, and leaves what is missing to [prepare] where that makes it. It throws when it
     * cannot tell (the destination out of reach, a read the account is not granted): the host then warns and starts,
     * and [prepare] meets the destination later.
     */
    suspend fun startupRefusal(): String? = null

    /** Prepares the sink's destination tables and metadata; idempotent and safe to retry on write. */
    suspend fun prepare()

    /**
     * Retries unfinished background preparation (such as describing tables whose catalog rows have not been written
     * yet) without waiting for the write path's recheck interval. Defaults to [prepare].
     */
    suspend fun retryPreparation() = prepare()

    /**
     * Whether every table and catalog entry this sink maintains is settled as of its last preparation; false while
     * background retries should continue.
     */
    val prepared: Boolean get() = true

    /**
     * Unsettled preparation or metadata issues to report in degraded node health, keyed by detail name
     * (counts, states, table/column names, and exception class names only; never raw failure messages).
     * Empty when healthy.
     */
    fun preparationIssues(): Map<String, Any?> = emptyMap()

    /**
     * Non-readiness health issues of this sink to report under `sinks` in `/actuator/health/wow` (for example, a
     * superseded flat view lacking columns expected by this version), keyed by detail name (counts, states, view/table
     * and column names only; never raw failure messages or SQL statements). Empty when healthy.
     */
    fun healthIssues(): Map<String, Any?> = emptyMap()
}

/**
 * Thrown by a [Sink] when a destination table, materialized view or index it writes into is missing while a checkpoint
 * of this sink's generation has already advanced past `0`: the destination was removed under the sink and is not
 * recreated empty. The runtime classifies this as systemic, pausing the partition without parking aggregates, and
 * reports this class name in health; raise `sink.generation` and restart to rebuild from the log.
 */
@InternalWowApi
class SinkDestinationRemovedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Thrown when a [Sink] refuses its destination as a whole (for example, schema or DDL validation failed during
 * preparation) rather than a single record failing. Extending [IllegalStateException] keeps it recoverable so records
 * are retried once the destination is fixed instead of being parked as unrecoverable, while allowing batched sink
 * writes to fail the whole batch immediately without record-by-record isolation and to back off consecutive probes.
 */
@InternalWowApi
class SinkRefusedException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Reads the host's sink checkpoints and per-aggregate sink configuration on behalf of a sink or query backend, so each
 * can tell whether a missing destination table, view or index was removed under an already-advanced checkpoint of the
 * current generation.
 */
@InternalWowApi
interface SinkCheckpoints {
    /**
     * Whether any partition of [type]'s log group holds a saved checkpoint strictly above `0` for the sink subscription
     * `"$processor.${type.name}"`.
     */
    suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean

    /**
     * The running processor name of the sink of [sinkType] (for example `"clickhouse"` or `"elasticsearch"`) writing
     * [type] on this node, or `null` when this node does not run that sink for [type].
     */
    fun processorOf(type: AggregateType, sinkType: String): String? = null

    /**
     * Explicit value of the per-aggregate setting [key] configured for [type] on the sink of [sinkType] on this node
     * (under `wow.aggregates.[<context>.<aggregate>].sinks.<sinkType>.<key>`), or `null` when unset or blank.
     */
    fun settingOf(type: AggregateType, sinkType: String, key: String): String? = null

    /**
     * Whether [ref]'s event log holds a stream at [version] with [commandId] and [commitTime], or `null` when the log
     * cannot be consulted (for example in a standalone sink without a host). Used at startup to detect a sink
     * destination that kept commits from a lost history after the log was restored to an earlier backup.
     */
    suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): Boolean? = null
}

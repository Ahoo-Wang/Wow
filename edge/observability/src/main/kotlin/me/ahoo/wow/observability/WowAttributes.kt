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

package me.ahoo.wow.observability

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Tracer
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.spi.observation.CommandHookFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.subscription.CheckpointGroup

/**
 * The attributes of Wow's spans, named as OpenTelemetry's semantic conventions name attributes: Wow's
 * own under `wow.`, a convention's where one exists (`messaging.*`, `error.type`). The metrics' tags are the same
 * attributes ([WowMetrics]), so a span and a metric of one stage are queried by one name. No attribute's name is
 * another's namespace: the aggregate type is `wow.aggregate.name` beside `wow.aggregate.id`.
 */
internal object WowAttributes {
    /** The instrumentation scope of Wow's spans. */
    const val INSTRUMENTATION: String = "me.ahoo.wow"

    /** The version of the instrumentation scope: Wow's, as its jar names it; null outside a jar. */
    val INSTRUMENTATION_VERSION: String? = WowAttributes::class.java.`package`?.implementationVersion

    const val CONTEXT: String = "wow.context"
    const val AGGREGATE: String = "wow.aggregate.name"
    const val AGGREGATE_ID: String = "wow.aggregate.id"
    const val VERSION: String = "wow.aggregate.version"
    const val DATASET: String = "wow.dataset"
    const val TENANT_ID: String = "wow.tenant.id"
    const val COMMAND: String = "wow.command.name"
    const val COMMAND_ID: String = "wow.command.id"
    const val REQUEST_ID: String = "wow.request.id"
    const val SUBSCRIPTION: String = "wow.subscription"
    const val TIMER_ID: String = "wow.timer.id"
    const val QUERY_TYPE: String = "wow.query.type"
    const val OUTCOME: String = "wow.outcome"
    const val GROUP: String = "wow.group"
    const val INCARNATION: String = "wow.incarnation"

    /** OpenTelemetry's attribute of a failure's type: its full class name on a span. */
    const val ERROR_TYPE: String = "error.type"

    /** OpenTelemetry's messaging attributes of a topic's span. */
    const val MESSAGING_SYSTEM: String = "messaging.system"
    const val MESSAGING_DESTINATION: String = "messaging.destination.name"
    const val MESSAGING_OPERATION_NAME: String = "messaging.operation.name"
    const val MESSAGING_OPERATION: String = "messaging.operation.type"
    const val MESSAGING_BATCH_COUNT: String = "messaging.batch.message_count"

    /** Every attribute of a span above. */
    val NAMES: List<String> = listOf(
        CONTEXT, AGGREGATE, AGGREGATE_ID, VERSION, DATASET, TENANT_ID, COMMAND, COMMAND_ID, REQUEST_ID, SUBSCRIPTION,
        TIMER_ID, QUERY_TYPE, OUTCOME, GROUP, INCARNATION, ERROR_TYPE, MESSAGING_SYSTEM, MESSAGING_DESTINATION,
        MESSAGING_OPERATION_NAME, MESSAGING_OPERATION, MESSAGING_BATCH_COUNT,
    )
}

/**
 * The values of [WowMetrics.GROUP] and [WowMetrics.INCARNATION] of [group], each a part of it as its store keeps it: its
 * name within its service (the service is the resource's `service.name`), and the incarnation of the topic it reads,
 * empty for none, so every meter of a metric carries the same tags.
 */
internal fun groupTags(group: CheckpointGroup): Array<String> = arrayOf(group.group.name, group.incarnation)

/** Wow's tracer of [this]: the scope [WowAttributes.INSTRUMENTATION] at Wow's version. */
internal fun OpenTelemetry.wowTracer(): Tracer = tracerBuilder(WowAttributes.INSTRUMENTATION)
    .apply { WowAttributes.INSTRUMENTATION_VERSION?.let(::setInstrumentationVersion) }
    .build()

/**
 * The catalog of Wow's Micrometer metrics, each a [MetricSpec] that registers it, in OpenTelemetry's form:
 *
 * - a name is `wow.<domain>.<noun>`, lower case, dot-separated, snake_case within a segment, and is no other metric's
 *   namespace;
 * - a duration is `.duration`; a counter of events is a plural noun; no name carries a unit or a `.count`/`.total`
 *   suffix, which an exporter adds (Prometheus' `_seconds`, `_total`);
 * - no name is an error code's;
 * - a metric's tags are its own, each an attribute of Wow's spans ([WowAttributes]) or of a convention whose values
 *   are bounded: never an identifier ([IDENTIFIERS]). A tag whose values the framework names (an outcome, a kind, a
 *   reason) lists them ([MetricSpec.values]), lower case, one word per concept.
 */
@InternalWowApi
object WowMetrics {
    const val STORE: String = "wow.store"
    const val CONTEXT: String = WowAttributes.CONTEXT
    const val AGGREGATE: String = WowAttributes.AGGREGATE
    const val DATASET: String = WowAttributes.DATASET
    const val SUBSCRIPTION: String = WowAttributes.SUBSCRIPTION
    const val OUTCOME: String = WowAttributes.OUTCOME
    const val QUERY_TYPE: String = WowAttributes.QUERY_TYPE
    const val STAGE: String = "wow.stage"
    const val REASON: String = "wow.reason"
    const val CAPABILITY: String = "wow.capability"
    const val KIND: String = "wow.kind"
    const val GROUP: String = WowAttributes.GROUP
    const val INCARNATION: String = WowAttributes.INCARNATION
    const val PARTITION: String = "wow.partition"

    /** OpenTelemetry's attribute of an error's type: the problem code of a refusal. */
    const val ERROR_TYPE: String = WowAttributes.ERROR_TYPE

    /** The topic a message came from. */
    const val TOPIC: String = WowAttributes.MESSAGING_DESTINATION

    const val PARKED_OUTCOME: String = "parked"
    const val SKIPPED_OUTCOME: String = "skipped"
    const val PAUSED_KIND: String = "paused"
    const val RESUMED_KIND: String = "resumed"
    const val THROTTLED_KIND: String = "throttled"
    const val UNTHROTTLED_KIND: String = "unthrottled"

    /** The kinds of a lease group's fence: a stuck reconcile fenced it, or the reconcile moved again. */
    const val FENCED_KIND: String = "fenced"
    const val RECOVERED_KIND: String = "recovered"

    /** The kind of a peer node's bypass notice: bypassed; its returns are the reasons of `PeerRestored`. */
    const val BYPASSED_KIND: String = "bypassed"

    /** The kinds of a shared state's rebuild: its replay was longer than a page and met the replay gate, or not. */
    const val GATED_KIND: String = "gated"
    const val UNGATED_KIND: String = "ungated"

    /** A query's type as its metric and its span name it. */
    val QueryType.tagValue: String get() = name.lowercase()

    /** A wait's stage as its metric names it. */
    val Stage.tagValue: String get() = name.lowercase()

    /** A parked notice's kind as its metric names it. */
    val ParkedNotice.Kind.tagValue: String get() = name.lowercase()

    private val QUERY_OUTCOMES = listOf(
        ObservedOutcome.OK,
        ObservedOutcome.CACHED,
        ObservedOutcome.ERROR,
        ObservedOutcome.CANCELLED
    )
        .map { it.value }

    /**
     * The query types a query metric is recorded for: every one but [QueryType.DESCRIBE], a descriptor's read, which
     * runs no query, so nothing observes it and no metric carries its value. `MetricNamingTest` lists the set, so a
     * case added to [QueryType] is decided here, not taken by accident.
     */
    private val QUERY_TYPES = QueryType.entries.filter { it != QueryType.DESCRIBE }.map { it.tagValue }

    val COMMAND_DURATION: MetricSpec = MetricSpec.timer(
        "wow.command.duration",
        "A command's execution by the kernel, from taking it to its outcome.",
        tags = listOf(CONTEXT, AGGREGATE, OUTCOME),
        values = mapOf(
            OUTCOME to listOf(
                ObservedOutcome.COMMITTED,
                ObservedOutcome.REJECTED,
                ObservedOutcome.DUPLICATE,
                ObservedOutcome.UNCHANGED,
                ObservedOutcome.CONTENDED,
                ObservedOutcome.UNKNOWN,
                ObservedOutcome.OK,
                ObservedOutcome.ERROR,
                ObservedOutcome.CANCELLED,
            ).map { it.value },
        ),
    )

    val COMMAND_REFUSALS: MetricSpec = MetricSpec.counter(
        "wow.command.refusals",
        "The commands that ended before the kernel took them: admission refusals, busy lanes or nodes, a closing " +
            "node, an unavailable store, a wait that timed out while the command queued; by problem code.",
        tags = listOf(CONTEXT, AGGREGATE, ERROR_TYPE),
    )

    val COMMAND_REJECTIONS: MetricSpec = MetricSpec.counter(
        "wow.command.rejections",
        "The commands their aggregate's decision rejected, a business outcome rather than a failure, with or without " +
            "events; by the rejection's code.",
        tags = listOf(CONTEXT, AGGREGATE, ERROR_TYPE),
    )

    val COMMAND_HOOK_FAILURES: MetricSpec = MetricSpec.counter(
        "wow.command.hook.failures",
        "The onAppendFailure compensations and afterAppend actions registered by decide functions that failed, " +
            "by kind. Each action is tried once; a failure is logged with the command and aggregate, and counted here.",
        tags = listOf(CONTEXT, AGGREGATE, KIND),
        values = mapOf(KIND to CommandHookFailed.Kind.entries.map { it.value }),
    )

    val FORWARD_FAILURES: MetricSpec = MetricSpec.counter(
        "wow.command.forward.failures",
        "The forwards that got no settlement from the partition's owner.",
        tags = listOf(CONTEXT, OUTCOME),
        values = mapOf(OUTCOME to ObservedEvent.ForwardFailed.Outcome.entries.map { it.value }),
    )

    val ROUTE_LOOKUPS: MetricSpec = MetricSpec.counter(
        "wow.command.route.lookups",
        "The commands whose route named no owner, by what reading the lease group's routes again found: an owner, " +
            "which they were sent to, or none, or a failed read, so they ran without the lease.",
        tags = listOf(CONTEXT, OUTCOME),
        values = mapOf(OUTCOME to ObservedEvent.RouteLookedUp.Outcome.entries.map { it.value }),
    )

    val ROUTE_READS: MetricSpec = MetricSpec.counter(
        "wow.command.route.reads",
        "The reads of a lease group's routes made before commands whose route named no owner ran without the lease: " +
            "at most one at a time, and one each tenth of a second.",
        tags = listOf(CONTEXT),
    )

    val COMMAND_TOPIC_MISMATCHES: MetricSpec = MetricSpec.counter(
        "wow.command.topic.mismatches",
        "The checks that found a running node's command topic with another partition count than its context's log: " +
            "one each partition refresh until the topic is recovered.",
        tags = listOf(TOPIC),
    )

    val WAIT_TIMEOUTS: MetricSpec = MetricSpec.counter(
        "wow.wait.timeouts",
        "The waits that timed out, by the last stage they reached.",
        tags = listOf(CONTEXT, AGGREGATE, STAGE),
        values = mapOf(STAGE to Stage.entries.map { it.tagValue }),
    )

    val SIGNAL_DROPS: MetricSpec = MetricSpec.counter(
        "wow.wait.signal.drops",
        "The wait signals for another node dropped unsent.",
        tags = listOf(REASON),
        values = mapOf(REASON to ObservedEvent.SignalDropped.Reason.entries.map { it.value }),
    )

    val EXECUTOR_IN_FLIGHT: MetricSpec = MetricSpec.gauge(
        "wow.executor.in_flight",
        "The commands in a context's executor, waiting in their lanes or in the kernel.",
        tags = listOf(CONTEXT),
    )

    val EXECUTOR_LANES: MetricSpec = MetricSpec.gauge(
        "wow.executor.lanes",
        "The aggregates of a context with commands in flight.",
        tags = listOf(CONTEXT),
    )

    val APPEND_QUEUE_DEPTH: MetricSpec = MetricSpec.gauge(
        "wow.log.append_queue.depth",
        "The appends queued on a context's partition append queue.",
        tags = listOf(CONTEXT),
    )

    val TAIL_READS: MetricSpec = MetricSpec.counter(
        "wow.log.tail.reads",
        "The reads of the store a tail of a context's log made because the node's own commits, handed over in " +
            "memory, could not continue it.",
        tags = listOf(CONTEXT, REASON),
        values = mapOf(REASON to ObservedEvent.TailRead.Reason.entries.map { it.value }),
    )

    val STATE_CACHE_LOOKUPS: MetricSpec = MetricSpec.counter(
        "wow.state_cache.lookups",
        "The kernel's lookups of a state in a context's state cache.",
        tags = listOf(CONTEXT, OUTCOME),
        values = mapOf(
            OUTCOME to listOf(ObservedEvent.StateCache.Outcome.HIT, ObservedEvent.StateCache.Outcome.MISS).map { it.value },
        ),
    )

    val STATE_CACHE_EVICTIONS: MetricSpec = MetricSpec.counter(
        "wow.state_cache.evictions",
        "The states evicted from a context's state cache.",
        tags = listOf(CONTEXT),
    )

    val STATE_CACHE_INVALIDATIONS: MetricSpec = MetricSpec.counter(
        "wow.state_cache.invalidations",
        "The states a context's state cache dropped as behind the log: the partition's owner read a later stream " +
            "of the aggregate, which another node committed without the partition's lease. Each spares the next " +
            "command a version conflict.",
        tags = listOf(CONTEXT),
    )

    val SHARED_STATE_REBUILDS: MetricSpec = MetricSpec.counter(
        "wow.shared_state.rebuilds",
        "The rebuilds of a shared state a subscription made from the snapshot and the log, its context's views no " +
            "longer holding it: gated when its replay was longer than a page of the log and met the replay gate, " +
            "else ungated; ran, or refused by the gate (retried as backpressure).",
        tags = listOf(CONTEXT, AGGREGATE, KIND, OUTCOME),
        values = mapOf(
            KIND to listOf(GATED_KIND, UNGATED_KIND),
            OUTCOME to ObservedEvent.StateRebuilt.Outcome.entries.map { it.value },
        ),
    )

    val SHARED_STATE_REBUILD_WAIT: MetricSpec = MetricSpec.timer(
        "wow.shared_state.rebuild.wait",
        "How long a gated rebuild of a shared state waited for the replay gate's permit, by whether it then ran or " +
            "was refused.",
        tags = listOf(CONTEXT, AGGREGATE, OUTCOME),
        values = mapOf(OUTCOME to ObservedEvent.StateRebuilt.Outcome.entries.map { it.value }),
    )

    val STORE_FALLBACKS: MetricSpec = MetricSpec.counter(
        "wow.store.fallbacks",
        "The times a store fell back from an optional capability and did the work the way every store can. A " +
            "failed one is a store that failed where it should not: look at the warning it logged first. A timed-out " +
            "one is a store that gave no answer within its bound: an outage, or, at a steady rate while the store " +
            "answers, a bound too tight for its load.",
        tags = listOf(CONTEXT, CAPABILITY, REASON),
        values = mapOf(
            CAPABILITY to ObservedEvent.StoreFellBack.Capability.entries.map { it.value },
            REASON to ObservedEvent.StoreFellBack.Reason.entries.map { it.value },
        ),
    )

    val SNAPSHOT_LOAD_DURATION: MetricSpec = MetricSpec.timer(
        "wow.snapshot.load.duration",
        "How long a cache-miss snapshot load took, by outcome.",
        tags = listOf(CONTEXT, AGGREGATE, OUTCOME),
        values = mapOf(OUTCOME to ObservedEvent.SnapshotLoaded.Outcome.entries.map { it.value }),
    )

    val FENCE_NOTICES: MetricSpec = MetricSpec.counter(
        "wow.cluster.fence.notices",
        "The lease groups this node fenced, its reconcile having finished no step for the reconcile timeout, so it left " +
            "the members and gave up its leases; and those it recovered. A fence is seen here before the liveness " +
            "check restarts the node: alert on it.",
        tags = listOf(GROUP, KIND),
        values = mapOf(KIND to listOf(FENCED_KIND, RECOVERED_KIND)),
    )

    val PEER_BYPASS_NOTICES: MetricSpec = MetricSpec.counter(
        "wow.peer.bypass.notices",
        "The peer nodes this node's clients passed over, a node of the context having taken a request and not answered " +
            "it within its bound (wow.kind=bypassed), and their returns, by why: a request answered, the peer list read " +
            "again with it or without it, or the time a list is kept passed. A bypass with no return for long is a " +
            "node lost without notice that the list still names.",
        tags = listOf(CONTEXT, KIND),
        values = mapOf(KIND to listOf(BYPASSED_KIND) + ObservedEvent.PeerRestored.Reason.entries.map { it.value }),
    )

    val RESERVATION_LOSSES: MetricSpec = MetricSpec.counter(
        "wow.reservation.losses",
        "The keys commits reserved and no longer hold. Each parks its aggregate until an operator settles it: alert " +
            "on it.",
        tags = listOf(CONTEXT),
    )

    val ACCESS_STAMPED: MetricSpec = MetricSpec.counter(
        "wow.access.stamped",
        "The streams of a type's history stamped with their aggregate's current access attributes, by why: a commit " +
            "that changed them, the type's walk, or a stream the follower read without them or a parking held back.",
        tags = listOf(CONTEXT, AGGREGATE, REASON),
        values = mapOf(REASON to ObservedEvent.AccessStamped.Cause.entries.map { it.value }),
    )

    val ACCESS_STAMP_DURATION: MetricSpec = MetricSpec.timer(
        "wow.access.stamp.duration",
        "How long stamping one aggregate's history took, by why (as wow.access.stamped).",
        tags = listOf(CONTEXT, AGGREGATE, REASON),
        values = mapOf(REASON to ObservedEvent.AccessStamped.Cause.entries.map { it.value }),
    )

    val ACCESS_WALKED: MetricSpec = MetricSpec.counter(
        "wow.access.walked",
        "The aggregates of a type the access walk stamped on this node.",
        tags = listOf(CONTEXT, AGGREGATE),
    )

    val MAINTENANCE_SKIPPED: MetricSpec = MetricSpec.counter(
        "wow.maintenance.skipped",
        "The aggregates of a type the background work on its histories could not read and parked for an operator, " +
            "by the work: the access walk or a snapshot rewrite.",
        tags = listOf(CONTEXT, AGGREGATE, KIND),
        values = mapOf(KIND to ObservedEvent.MaintenanceSkipped.Work.entries.map { it.value }),
    )

    val ACCESS_WALK_PENDING: MetricSpec = MetricSpec.gauge(
        "wow.access.walk.pending",
        "1 until the access walk of a type of this node's access schema has completed, as its log records it, " +
            "else 0, and 1 while the log records another schema's walk, which it keeps while a node of that schema " +
            "is left. Until it completes, the streams it has not reached keep the access attributes they were " +
            "stamped with, if any: an events query under an access policy leaves out those stamped with none, and " +
            "a rule that reads an attribute declared since grants none of the others.",
        tags = listOf(CONTEXT, AGGREGATE),
    )

    val ACCESS_WALK_WALKED: MetricSpec = MetricSpec.gauge(
        "wow.access.walk.walked",
        "The aggregates of a type its access walk of this node's access schema has stamped, as its log records it, " +
            "0 while it records another schema's: every node of one schema reports the same, and it survives " +
            "restarts. Against the type's aggregates, it says how far the walk is.",
        tags = listOf(CONTEXT, AGGREGATE),
    )

    val SUBSCRIPTION_LAG: MetricSpec = MetricSpec.timer(
        "wow.subscription.lag",
        "From a stream's commit to a subscription handling it.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION),
    )

    val POSITION: MetricSpec = MetricSpec.gauge(
        "wow.subscription.position",
        "A subscription's watermark in a partition of the log or topic it reads.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, PARTITION),
    )

    val BACKLOG: MetricSpec = MetricSpec.gauge(
        "wow.subscription.backlog",
        "The entries of a partition of its log or topic after a subscription's watermark.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, PARTITION),
    )

    val PROGRESS: MetricSpec = MetricSpec.gauge(
        "wow.subscription.progress",
        "How far a subscription has come in a partition, its watermark over the log's or topic's head, from 0 to 1: " +
            "a rebuild's progress.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, PARTITION),
    )

    val STALLED: MetricSpec = MetricSpec.gauge(
        "wow.subscription.stalled",
        "How long a subscription's oldest attempt in a partition has run, once that is its stalled-after " +
            "(wow.subscription.stalled-after, 1 minute) or longer, else 0: the partition's checkpoint waits for it.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, PARTITION),
        unit = "seconds",
    )

    val PARKED_AGGREGATES: MetricSpec = MetricSpec.gauge(
        "wow.subscription.parked.aggregates",
        "The entries a subscription has parked, counted up to the sampler's cap.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION),
    )

    val PARKED_NOTICES: MetricSpec = MetricSpec.counter(
        "wow.subscription.parked.notices",
        "The entries parked, and those whose automatic retries are spent.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, KIND),
        values = mapOf(KIND to ParkedNotice.Kind.entries.map { it.tagValue }),
    )

    val PAUSED_PARTITIONS: MetricSpec = MetricSpec.gauge(
        "wow.subscription.paused.partitions",
        "The partitions a subscription has paused on a systemic failure on this node, 0 while it runs them all.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION),
    )

    val PAUSED_NOTICES: MetricSpec = MetricSpec.counter(
        "wow.subscription.paused.notices",
        "The partitions a subscription paused on a systemic failure, and resumed.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, KIND),
        values = mapOf(KIND to listOf(PAUSED_KIND, RESUMED_KIND)),
    )

    val FAILING_PARTITIONS: MetricSpec = MetricSpec.gauge(
        "wow.subscription.failing.partitions",
        "The partitions a subscription cannot read on this node, 0 while it reads them all.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION),
    )

    val THROTTLED_PARTITIONS: MetricSpec = MetricSpec.gauge(
        "wow.subscription.throttled.partitions",
        "The partitions whose live handlings a subscription throttles on backpressure on this node, running fewer " +
            "live handlings at once than its in-flight bound, 0 while live handlings run at full speed.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION),
    )

    val THROTTLED_NOTICES: MetricSpec = MetricSpec.counter(
        "wow.subscription.throttled.notices",
        "The partitions whose live handlings a subscription started throttling on backpressure, and stopped.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, KIND),
        values = mapOf(KIND to listOf(THROTTLED_KIND, UNTHROTTLED_KIND)),
    )

    val BACKPRESSURE_REFUSALS: MetricSpec = MetricSpec.counter(
        "wow.subscription.backpressure.refusals",
        "The attempts of a subscription whose downstream pushed back, each retried with backoff; by the downstream's " +
            "problem code, or the failure's class.",
        tags = listOf(GROUP, INCARNATION, SUBSCRIPTION, ERROR_TYPE),
    )

    val UNDECODABLE_MESSAGES: MetricSpec = MetricSpec.counter(
        "wow.subscription.undecodable.messages",
        "The messages of a topic this version cannot decode: parked when its key names an aggregate, else skipped.",
        tags = listOf(TOPIC, OUTCOME),
        values = mapOf(OUTCOME to listOf(PARKED_OUTCOME, SKIPPED_OUTCOME)),
    )

    val OFFSET_GAPS: MetricSpec = MetricSpec.counter(
        "wow.subscription.offset.gaps",
        "The offsets a read of a topic was to start from that its partition no longer holds: messages lost to the " +
            "topic's retention.",
        tags = listOf(TOPIC),
    )

    val TRIMMED_STARTS: MetricSpec = MetricSpec.counter(
        "wow.subscription.trimmed.starts",
        "The partitions of a topic first read from its beginning, or from an instant, whose first records were " +
            "already deleted, so read from the first one retained: no offset gap, but what was deleted, a command " +
            "say, is never handled.",
        tags = listOf(TOPIC),
    )

    val FATAL_ERRORS: MetricSpec = MetricSpec.counter(
        "wow.node.fatal.errors",
        "The fatal errors of the virtual machine (out of memory, an internal error) the node's own work met, by the " +
            "part of the node that met them and the error's class: the first makes the node fatal, its liveness down " +
            "until the process ends.",
        tags = listOf(KIND, ERROR_TYPE),
        values = mapOf(KIND to ObservedEvent.Fatal.Component.entries.map { it.value }),
    )

    val TIMER_DELAY: MetricSpec = MetricSpec.timer(
        "wow.timer.delay",
        "How late a timer fires after its due time.",
        tags = listOf(CONTEXT),
    )

    val TIMER_OVERDUE: MetricSpec = MetricSpec.gauge(
        "wow.timer.overdue",
        "How long the oldest due timer this node could read has waited to be sent (including retries in backoff), " +
            "0 while none is overdue and reads succeed: a store or a target that fails, or timers that come due " +
            "faster than they are sent. Failing reads omit the series and surface in loops health as reads of <context>.",
        tags = listOf(CONTEXT),
        unit = "seconds",
    )

    val QUERY_DURATION: MetricSpec = MetricSpec.timer(
        "wow.query.duration",
        "A query of an aggregate type's snapshots or events, from its admission to its end.",
        tags = listOf(CONTEXT, AGGREGATE, QUERY_TYPE, OUTCOME),
        values = mapOf(
            QUERY_TYPE to QUERY_TYPES,
            OUTCOME to QUERY_OUTCOMES,
        ),
    )

    val DATASET_QUERY_DURATION: MetricSpec = MetricSpec.timer(
        "wow.query.dataset.duration",
        "A query of a dataset, from its admission to its end.",
        tags = listOf(CONTEXT, DATASET, QUERY_TYPE, OUTCOME),
        values = mapOf(
            QUERY_TYPE to QUERY_TYPES,
            OUTCOME to QUERY_OUTCOMES,
        ),
    )

    val QUERY_LIMIT_CURRENT: MetricSpec = MetricSpec.gauge(
        "wow.query.limit.current",
        "How many queries a store runs at once now, its query bulkhead's limit.",
        tags = listOf(STORE),
    )

    val QUERY_PRESSURE: MetricSpec = MetricSpec.gauge(
        "wow.query.pressure",
        "Whether a store's writes pressed in the last period, 1 or 0.",
        tags = listOf(STORE),
    )

    val QUERY_LIMIT_DECREASES: MetricSpec = MetricSpec.counter(
        "wow.query.limit.decreases",
        "How many times a store's query limit was halved for its writes.",
        tags = listOf(STORE),
    )

    /** Every metric above. */
    val ALL: List<MetricSpec> = listOf(
        COMMAND_DURATION, COMMAND_REFUSALS, COMMAND_REJECTIONS, COMMAND_HOOK_FAILURES, FORWARD_FAILURES, ROUTE_LOOKUPS,
        ROUTE_READS, COMMAND_TOPIC_MISMATCHES, WAIT_TIMEOUTS, SIGNAL_DROPS,
        EXECUTOR_IN_FLIGHT, EXECUTOR_LANES, APPEND_QUEUE_DEPTH, TAIL_READS, STATE_CACHE_LOOKUPS, STATE_CACHE_EVICTIONS,
        STATE_CACHE_INVALIDATIONS, SHARED_STATE_REBUILDS, SHARED_STATE_REBUILD_WAIT, STORE_FALLBACKS,
        SNAPSHOT_LOAD_DURATION, FENCE_NOTICES,
        PEER_BYPASS_NOTICES, RESERVATION_LOSSES, ACCESS_STAMPED, ACCESS_STAMP_DURATION,
        ACCESS_WALKED, MAINTENANCE_SKIPPED, ACCESS_WALK_PENDING, ACCESS_WALK_WALKED,
        SUBSCRIPTION_LAG, POSITION, BACKLOG, PROGRESS, STALLED, PARKED_AGGREGATES,
        PARKED_NOTICES, PAUSED_PARTITIONS, PAUSED_NOTICES, FAILING_PARTITIONS, THROTTLED_PARTITIONS, THROTTLED_NOTICES,
        BACKPRESSURE_REFUSALS, UNDECODABLE_MESSAGES, OFFSET_GAPS, TRIMMED_STARTS, FATAL_ERRORS, TIMER_DELAY,
        TIMER_OVERDUE, QUERY_DURATION, DATASET_QUERY_DURATION,
        QUERY_LIMIT_CURRENT, QUERY_PRESSURE, QUERY_LIMIT_DECREASES,
    )

    /** The attributes of a span no metric carries: one value per aggregate, command, request or timer. */
    val IDENTIFIERS: Set<String> = setOf(
        WowAttributes.AGGREGATE_ID,
        WowAttributes.TENANT_ID,
        WowAttributes.COMMAND,
        WowAttributes.COMMAND_ID,
        WowAttributes.REQUEST_ID,
        WowAttributes.VERSION,
        WowAttributes.TIMER_ID,
    )
}

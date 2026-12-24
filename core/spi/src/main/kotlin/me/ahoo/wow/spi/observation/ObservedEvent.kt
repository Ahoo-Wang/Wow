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

package me.ahoo.wow.spi.observation

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup

/**
 * Something the core noticed that has no duration of its own, told to [Observer.observed]: a refusal, a dropped
 * signal, a partition paused. An observer counts it, logs it or ignores it; the core goes on either way. The core
 * builds each, so their constructors are internal to Wow; an observer matches on the type (`when (event)`) and reads
 * the fields.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 *
 * A field from a closed set is an enum whose [value] is its name in metrics and logs (`queue-full`); a field that is
 * open stays text, and its KDoc says why: an error code (an open vocabulary), a node's address, a failure's
 * description.
 */
@WowSpi
sealed class ObservedEvent {
    /** The fields, by name, for [equals], [hashCode] and [toString]. */
    internal abstract fun fields(): List<Pair<String, Any?>>

    final override fun equals(other: Any?): Boolean =
        this === other || other is ObservedEvent && javaClass == other.javaClass && fields() == other.fields()

    final override fun hashCode(): Int = 31 * javaClass.hashCode() + fields().hashCode()

    final override fun toString(): String =
        "${javaClass.simpleName}(${fields().joinToString { (name, value) -> "$name=$value" }})"

    /**
     * A command of [type] that ended before the kernel took it, with the framework or authorization [code] it was
     * refused with: an admission refusal, a busy lane or node (`wow.command.busy`), a closing node, an unavailable
     * store, a wait that timed out while it queued. [code] is text: error codes are an open vocabulary, an
     * application's authorizer's among them.
     */
    class Refused @InternalWowApi constructor(val type: AggregateType, val code: String) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "code" to code)
    }

    /**
     * A command of [commandType] on [type] that the aggregate's decision rejected with [code], an outcome of the
     * business rather than a failure. [withEvents] is whether the rejection carried events; a committed rejection's
     * events are also observed as any commit's. [code] is text: rejection codes are the application's vocabulary.
     */
    class Rejected @InternalWowApi constructor(
        val type: AggregateType,
        val commandType: String,
        val code: String,
        val withEvents: Boolean,
    ) : ObservedEvent() {
        override fun fields() =
            listOf("type" to type, "commandType" to commandType, "code" to code, "withEvents" to withEvents)
    }

    /** A wait on a command of [type] that timed out (`wow.wait.timeout`), at the [stage] it had reached last. */
    class WaitTimedOut @InternalWowApi constructor(val type: AggregateType, val stage: Stage) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "stage" to stage)
    }

    /**
     * A wait signal for the node [origin] (its node id) that was dropped without being sent, for [reason].
     */
    class SignalDropped @InternalWowApi constructor(val origin: String, val reason: Reason) : ObservedEvent() {
        override fun fields() = listOf("origin" to origin, "reason" to reason)

        /**
         * Why a signal was dropped.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Reason(val value: String) {
            /** The origin's queue was full. */
            QUEUE_FULL("queue-full"),

            /** The sender was closing. */
            CLOSED("closed"),

            /** Its wait was over before it was sent. */
            EXPIRED("expired"),

            /** The origin answered with a refusal. */
            REFUSED("refused"),

            /** The send failed and its retries ran out. */
            FAILED("failed"),
        }
    }

    /** A forward of a command of [type] to its partition's owner that did not get the owner's settlement. */
    class ForwardFailed @InternalWowApi constructor(val type: AggregateType, val outcome: Outcome) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "outcome" to outcome)

        /**
         * What became of the command.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Outcome(val value: String) {
            /** It surely did not reach the owner, and ran here. */
            LOCAL("local"),

            /** The peer had its most forwards in flight: the command was refused busy, and ran nowhere. */
            BUSY("busy"),

            /** It may have reached the owner, and its outcome is unknown. */
            UNKNOWN("unknown"),
        }
    }

    /**
     * A command of [type] whose route named no owner, after this node read its lease group's routes once more before
     * running it without the lease ([outcome]); [read] is whether this command made that read, rather than take one
     * made a moment before by another command. Whatever the outcome, a command whose wait ended by the time the read
     * did is withdrawn, not executed (`wow.wait.timeout`).
     */
    class RouteLookedUp @InternalWowApi constructor(
        val type: AggregateType,
        val outcome: Outcome,
        val read: Boolean,
    ) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "outcome" to outcome, "read" to read)

        /**
         * What the read found for the command's partition.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Outcome(val value: String) {
            /** The routes now name the owner: the command is sent to it. */
            OWNER("owner"),

            /** They name none yet: the command runs here without the lease, as before. */
            NONE("none"),

            /** The read failed or timed out, or one did shortly before: the command runs here without the lease. */
            FAILED("failed"),
        }
    }

    /**
     * A lookup of an aggregate's state in the state cache of [context] by the kernel, a state evicted from it, or one
     * dropped as stale.
     */
    class StateCache @InternalWowApi constructor(val context: String, val outcome: Outcome) : ObservedEvent() {
        override fun fields() = listOf("context" to context, "outcome" to outcome)

        /**
         * What the cache did.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Outcome(val value: String) {
            /** The state was in the cache. */
            HIT("hit"),

            /** It was not: a miss costs a snapshot and a tail read. */
            MISS("miss"),

            /** A state left the cache. */
            EVICTED("evicted"),

            /**
             * A state behind the log left the cache: the owner's tail of its partition read a later stream of the
             * aggregate, which another node committed without the partition's lease.
             */
            STALE("stale"),
        }
    }

    /**
     * A subscription's rebuild of a shared state of [type], once the context's views no longer held it: from the
     * snapshot store and the log. [gated] when its replay was longer than one page of the log and ran under the node's
     * replay gate, which held it [waitMillis] for a permit (0 when it was not gated). [outcome] says whether it ran or
     * the gate refused it, a busy store, which the subscription retries as backpressure.
     */
    class StateRebuilt @InternalWowApi constructor(
        val type: AggregateType,
        val gated: Boolean,
        val outcome: Outcome,
        val waitMillis: Long,
    ) : ObservedEvent() {
        override fun fields() =
            listOf("type" to type, "gated" to gated, "outcome" to outcome, "waitMillis" to waitMillis)

        /**
         * How a rebuild ended at the gate.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Outcome(val value: String) {
            /** It read the log: at once, or once the gate gave it a permit. */
            RAN("ran"),

            /** The gate refused it. */
            REFUSED("refused"),
        }
    }

    /**
     * A committed fact of [context] that lost a key it reserved: another owner holds the key, so confirming it could
     * not get it back. A pending reservation's expiry alone never causes it: a taker voids the holder's request first. Logged as an error too; a count to alert on, since
     * the fact now breaks the uniqueness it reserved for.
     */
    class ReservationLost @InternalWowApi constructor(val context: String) : ObservedEvent() {
        override fun fields() = listOf("context" to context)
    }

    /**
     * [streams] streams of [type]'s history stamped with their aggregate's current access attributes, in [millis],
     * for [cause]: a commit that changed them, the walk of the type, or a stream the follower found without them.
     */
    class AccessStamped @InternalWowApi constructor(
        val type: AggregateType,
        val cause: Cause,
        val streams: Int,
        val millis: Long,
    ) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "cause" to cause, "streams" to streams, "millis" to millis)

        /**
         * Why a history was stamped.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Cause(val value: String) {
            /** A commit changed the attributes: the streams before it take them. */
            CHANGE("change"),

            /** The walk of the type stamped one of its aggregates. */
            WALK("walk"),

            /** The follower read a stream without attributes after the walk's heads, or a retry what a parking held. */
            CATCH_UP("catch-up"),
        }
    }

    /** A page of [aggregates] aggregates of [type] walked, after which the walk is [completed] or not. */
    class AccessWalked @InternalWowApi constructor(
        val type: AggregateType,
        val aggregates: Int,
        val completed: Boolean,
    ) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "aggregates" to aggregates, "completed" to completed)
    }

    /**
     * The background [work] on [type]'s histories skipped one of its aggregates and went on with the others: the
     * aggregate's history did not replay, or a read or write of it failed in a way no retry changes. The aggregate is
     * parked in the failure ledger for an operator to retry or skip; this is told once per parking.
     */
    class MaintenanceSkipped @InternalWowApi constructor(val type: AggregateType, val work: Work) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "work" to work)

        /**
         * The background work that skipped an aggregate.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Work(val value: String) {
            /** The type's access walk, which stamps each aggregate's history with its current attributes. */
            ACCESS_WALK("access-walk"),

            /** The rebuild of a snapshot table, which rewrites each pending snapshot from the log. */
            SNAPSHOT_REWRITE("snapshot-rewrite"),
        }
    }

    /**
     * A store of [context] fell back from an optional [capability] for [reason]; the work went on the way every store
     * can. Counted, never failing.
     */
    class StoreFellBack @InternalWowApi constructor(
        val context: String,
        val capability: Capability,
        val reason: Reason,
    ) : ObservedEvent() {
        override fun fields() = listOf("context" to context, "capability" to capability, "reason" to reason)

        /**
         * The optional store capabilities.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Capability(val value: String) {
            /** A store's one-round-trip read of a snapshot with its log's tail ([me.ahoo.wow.spi.log.SnapshotTailReader]). */
            SNAPSHOT_TAIL_READ("snapshot-tail-read"),

            /** A snapshot store's rebuild control plane ([me.ahoo.wow.spi.snapshot.SnapshotRebuildStore]). */
            SNAPSHOT_REBUILD("snapshot-rebuild"),

            /** A load of an aggregate's snapshot, a cache of its log: when it fails, the log is replayed instead. */
            SNAPSHOT_LOAD("snapshot-load"),
        }

        /**
         * Why a store fell back.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Reason(val value: String) {
            /** The capability failed; the work was done the other way. */
            FAILED("failed"),

            /** The store does not have the capability. */
            UNSUPPORTED("unsupported"),

            /**
             * The capability gave no answer within its bound (a snapshot load's `wow.snapshot.load-timeout`); the work
             * was done the other way, and the call was cancelled.
             */
            TIMED_OUT("timed-out"),

            /**
             * The capability was not called: its store does not answer lately (a snapshot store whose loads failed
             * or timed out three times in a row, or whose health probe failed), so the work was done the other way at
             * once, until the store's probe answers again.
             */
            SKIPPED("skipped"),
        }
    }

    /**
     * A cache-miss snapshot load of [type] finished in [durationNanos] nanoseconds with [outcome]: found a snapshot, or
     * one to discard, or none, timed out at `wow.snapshot.load-timeout`, was skipped by the store's gate, or failed.
     */
    class SnapshotLoaded @InternalWowApi constructor(
        val type: AggregateType,
        val outcome: Outcome,
        val durationNanos: Long,
    ) : ObservedEvent() {
        override fun fields() = listOf("type" to type, "outcome" to outcome, "durationNanos" to durationNanos)

        /**
         * How a snapshot load finished.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Outcome(val value: String) {
            /** A snapshot was returned by the store. */
            HIT("hit"),

            /** A snapshot was returned that this node does not go on from, by its state revision or its fingerprint. */
            DISCARDED("discarded"),

            /** The store answered with no snapshot for the aggregate. */
            MISS("miss"),

            /** The load gave no answer within `wow.snapshot.load-timeout` and fell back to the log. */
            TIMED_OUT("timed-out"),

            /** The load was skipped by the store's failure gate and fell back to the log. */
            SKIPPED("skipped"),

            /** The load failed and fell back to the log. */
            FAILED("failed"),
        }
    }

    /**
     * This node fenced the lease [group] (its service and its name within it): its reconcile finished no step for one
     * partition for [stalledMillis], so the node left the group's members and gives up its leases, each
     * once its partition's commands in flight end, for the other members to take ([OwnershipRecovered]).
     */
    class OwnershipFenced @InternalWowApi constructor(
        val group: LeaseGroup,
        val stalledMillis: Long
    ) : ObservedEvent() {
        override fun fields() = listOf("group" to group, "stalledMillis" to stalledMillis)
    }

    /**
     * This node's reconcile of the lease [group] finished a step again after [fencedMillis] fenced ([OwnershipFenced]):
     * the node is one of the group's members again, and takes its share of the partitions back.
     */
    class OwnershipRecovered @InternalWowApi constructor(
        val group: LeaseGroup,
        val fencedMillis: Long
    ) : ObservedEvent() {
        override fun fields() = listOf("group" to group, "fencedMillis" to fencedMillis)
    }

    /**
     * A client of this node sent a request to [target], a node of [context]'s peer service (its base URL, text: an
     * address), and the node took it and did not answer it within the request's bound: the requests to [context] that
     * follow go to its other nodes, until it answers a request, the peer list is read again or it lapses
     * ([PeerRestored]). No probe is sent, and the unanswered request is not sent again.
     */
    class PeerBypassed @InternalWowApi constructor(val context: String, val target: String) : ObservedEvent() {
        override fun fields() = listOf("context" to context, "target" to target)
    }

    /**
     * [target], a node of [context]'s peer service bypassed for [bypassedMillis] ([PeerBypassed]), is back in the
     * rotation, or gone from it, as [reason] says.
     */
    class PeerRestored @InternalWowApi constructor(
        val context: String,
        val target: String,
        val bypassedMillis: Long,
        val reason: Reason,
    ) : ObservedEvent() {
        override fun fields() =
            listOf("context" to context, "target" to target, "bypassedMillis" to bypassedMillis, "reason" to reason)

        /**
         * Why a bypassed node is back.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Reason(val value: String) {
            /** It answered a request, any whole response: it is back in the rotation. */
            ANSWERED("answered"),

            /** The peer list was read again and still lists it: it is back in the rotation. */
            RELISTED("relisted"),

            /** The peer list no longer lists it: it is gone from the rotation. */
            UNLISTED("unlisted"),

            /** Its bypass outlived the time a peer list is kept, with no list read again: it is back in the rotation. */
            LAPSED("lapsed"),
        }
    }

    /**
     * [subscription] of the subscription [group] (its service, its name and its incarnation) paused [partition] on a
     * systemic failure, [reason] describing it (the failure's own words, so text): it handles nothing there but one probe
     * at a time, spending no aggregate's retries and parking none, until a handling succeeds ([PartitionResumed]), or until a while passes with no failure
     * classified systemic (`wow.subscription.systemic.max-inferred-pause`).
     */
    class PartitionPaused @InternalWowApi constructor(
        val group: CheckpointGroup,
        val subscription: String,
        val partition: Int,
        val reason: String,
    ) : ObservedEvent() {
        override fun fields() =
            listOf(
                "group" to group,
                "subscription" to subscription,
                "partition" to partition,
                "reason" to reason
            )
    }

    /** [subscription] of the subscription [group] resumed [partition], paused for [pausedMillis] ([PartitionPaused]). */
    class PartitionResumed @InternalWowApi constructor(
        val group: CheckpointGroup,
        val subscription: String,
        val partition: Int,
        val pausedMillis: Long,
    ) : ObservedEvent() {
        override fun fields() = listOf(
            "group" to group,
            "subscription" to subscription,
            "partition" to partition,
            "pausedMillis" to pausedMillis,
        )
    }

    /**
     * [subscription] of the subscription [group] started throttling [partition] on backpressure ([throttled] true),
     * running fewer handlings at once, or stopped, back at its in-flight bound ([throttled] false).
     */
    class PartitionThrottled @InternalWowApi constructor(
        val group: CheckpointGroup,
        val subscription: String,
        val partition: Int,
        val throttled: Boolean,
    ) : ObservedEvent() {
        override fun fields() =
            listOf(
                "group" to group,
                "subscription" to subscription,
                "partition" to partition,
                "throttled" to throttled
            )
    }

    /**
     * [subscription] of the subscription [group] retries an entry in [partition] whose downstream pushed back with
     * [code] (`wow.command.busy`, `wow.wait.timeout`, `wow.query.busy`, or the failure's class): text, as error codes
     * are an open vocabulary.
     */
    class Backpressured @InternalWowApi constructor(
        val group: CheckpointGroup,
        val subscription: String,
        val partition: Int,
        val code: String,
    ) : ObservedEvent() {
        override fun fields() =
            listOf("group" to group, "subscription" to subscription, "partition" to partition, "code" to code)
    }

    /**
     * A tail of [partition] of [context]'s log read the store: the node hands its own commits to its tails in memory,
     * so a tail reads the store only when memory cannot continue it, for [reason].
     */
    class TailRead @InternalWowApi constructor(
        val context: String,
        val partition: Int,
        val reason: Reason,
    ) : ObservedEvent() {
        override fun fields() = listOf("context" to context, "partition" to partition, "reason" to reason)

        /**
         * Why a tail read the store.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Reason(val value: String) {
            /** A tail opened behind the head. */
            START("start"),

            /** A sequence another node appended, or whose outcome was unknown. */
            GAP("gap"),

            /** A tail too slow for its hand-overs. */
            OVERFLOW("overflow"),

            /**
             * Entries other nodes appended, in a partition the node's probe named: one call of the log for every tail of
             * the node, every half probe interval ([me.ahoo.wow.spi.log.EventLog.appendedElsewhere]).
             */
            IDLE("idle"),

            /**
             * A probe of the head on schedule shortly after the tail opened, whatever this node commits: entries other
             * nodes appended without the lease while their routes did not name this node yet.
             */
            SCHEDULED("scheduled"),

            /**
             * A tail idle for a probe interval whose partition's head is past it, though the probe did not name the
             * partition: the backstop's exact read of the heads ([me.ahoo.wow.spi.log.EventLog.heads]) every few seconds.
             */
            BACKSTOP("backstop"),
        }
    }

    /**
     * A read of [partition] of [topic] was to start from an offset the partition no longer holds (the topic's
     * retention deleted it, or the topic was created again): messages were lost to its subscriptions, an error to
     * alert on whatever the transport did about it.
     */
    class OffsetGap @InternalWowApi constructor(val topic: String, val partition: Int) : ObservedEvent() {
        override fun fields() = listOf("topic" to topic, "partition" to partition)
    }

    /**
     * A message at [offset] of [partition] of [topic] this version cannot decode: [parked] when its key names an
     * aggregate, whose subscriptions park it there; otherwise passed over, the checkpoint moving past it.
     */
    class Undecodable @InternalWowApi constructor(
        val topic: String,
        val partition: Int,
        val offset: Long,
        val parked: Boolean,
    ) : ObservedEvent() {
        override fun fields() =
            listOf("topic" to topic, "partition" to partition, "offset" to offset, "parked" to parked)
    }

    /**
     * A fatal error of the virtual machine (an [OutOfMemoryError], an [InternalError], an [UnknownError]; a
     * [StackOverflowError] is a failure of the work that met it, not this) that the node's [component] met in its work on
     * [name]: the subscription with its group, the context, the lease group. The
     * node is fatal from then on, its liveness `DOWN` until the process ends. [name] is text, the application's names;
     * [error] is the error's class, its full name.
     */
    class Fatal @InternalWowApi constructor(
        val component: Component,
        val name: String,
        val error: String,
    ) : ObservedEvent() {
        override fun fields() = listOf("component" to component, "name" to name, "error" to error)

        /**
         * The part of the node whose work met the error.
         *
         * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
         */
        enum class Component(val value: String) {
            /** A subscription's handling of an entry, in any of the node's subscription runtimes. */
            SUBSCRIPTION("subscription"),

            /** The sending of a timer, or the loop that reads and fires the timers. */
            TIMER("timer"),

            /** The execution of a command. */
            EXECUTOR("executor"),

            /** The ownership of a lease group: its reconcile, renewals, routes or a topic's join. */
            OWNERSHIP("ownership"),

            /** The node's membership in its service: its heartbeat and its read of the members. */
            MEMBERSHIP("membership"),

            /** A context's queue of appends to its log. */
            APPEND_QUEUE("append-queue"),

            /** The publisher of the failure ledger to the ops context. */
            LEDGER("ledger"),

            /** Any other work of the node: its background jobs, its detached commands. */
            NODE("node"),
        }
    }
}

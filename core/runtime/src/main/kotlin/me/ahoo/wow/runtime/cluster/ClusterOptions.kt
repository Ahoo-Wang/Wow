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

package me.ahoo.wow.runtime.cluster

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The lease group of the partitions of [topic] that [service]'s subscriptions read, `topic:<topic>` within the
 * service. A bounded context's own group is `LeaseGroup.of(service, context)`: the nodes of the service share the
 * partitions of the context's log, and command routing and every subscription of the context share their owners.
 *
 * The names a node gives its groups, each within its service: `<context>` for a context's log, whose checkpoints each
 * of its log groups keeps in its own store, `topic:<topic>` for a topic ([topicGroup]), `topic-partitions:<topic>` for
 * the number of partitions each subscription of the topic has reached ([topicPartitionsGroup]), `intake:<context>` for
 * the checkpoints of the context's command intake ([intakeGroup]), `snapshot-stores:<context>` for which subscription
 * writes which of the context's snapshot tables ([snapshotStoresGroup]), and its maintenance's own, which add
 * `#<what>` to the context's (`#access-walk/<aggregate>`, `#snapshot-rebuild/<store>/<aggregate>`). `<context>#<store>`
 * is only the name a non-default log group is shown as ([shownLogGroup]), never stored. Its memberships narrower than
 * the service's are named the same way, a member record's membership within the service, not a group
 * ([me.ahoo.wow.spi.subscription.Member.membership]): `<context>#model`.
 * A name is compared for equality only, never parsed.
 */
@InternalWowApi
fun topicGroup(service: String, topic: String): LeaseGroup = LeaseGroup.of(service, "topic:$topic")

/**
 * The group in which each of [service]'s subscriptions of [topic] keeps how many of its partitions it has reached,
 * `topic-partitions:<topic>` within the service: apart from the topic's own group ([topicGroup]), whose checkpoints
 * are offsets of the topic. It holds checkpoints alone, never a lease.
 */
internal fun topicPartitionsGroup(service: String, topic: String): LeaseGroup =
    LeaseGroup.of(service, "topic-partitions:$topic")

/**
 * The group in which [service] keeps which subscription writes which snapshot table of [context],
 * `snapshot-stores:<context>` within the service (#10376): apart from the context's log group, whose subscriptions'
 * checkpoints are positions in the log. It holds counts as checkpoints ([me.ahoo.wow.runtime.snapshot.SnapshotWriters]),
 * in the default log group's store, never a lease, and no subscription runs in it.
 */
internal fun snapshotStoresGroup(service: String, context: String): LeaseGroup =
    LeaseGroup.of(service, "snapshot-stores:$context")

/**
 * The group [context]'s command intake keeps its checkpoints and the incarnations of its command topic in,
 * `intake:<context>` within [service] (#8613): apart from the context's log group, whose subscriptions' checkpoints are
 * positions in the log, not offsets of the topic. The intake runs in the log group's ownership: its leases are the log
 * group's, and its partitions the log's.
 */
@InternalWowApi
fun intakeGroup(service: String, context: String): LeaseGroup = LeaseGroup.of(service, "intake:$context")

/**
 * The name operators see for a [context]'s log group on [store]: the context's own for its [default] one, else
 * `<context>#<store>`; never stored. Every log group keeps its checkpoints under the context's name alone, in its own
 * store, so a store renamed over the same database keeps its log group's positions (#11118).
 */
@InternalWowApi
fun shownLogGroup(context: LeaseGroup, store: String, default: Boolean): CheckpointGroup =
    CheckpointGroup.of(if (default) context else LeaseGroup.of(context.service, "${context.name}#$store"))

/**
 * The tuning of partition ownership and the cluster channel on one node.
 *
 * - [leaseTtl], renewed every [renewInterval]: how long a partition stays with a node that stopped renewing. A
 *   renewal round renews the held leases with one call, and a lease group's acquisitions and the releases its
 *   hand-offs end with run at most [leaseParallelism] at a time, one bound for both: a round must stay well inside
 *   `leaseTtl − renewInterval`. A lease left unrenewed that long is taken as lost, so
 *   [renewInterval] is less than half of [leaseTtl]: otherwise every lease would be lost between two
 *   rounds.
 * - [memberTtl], refreshed every [heartbeatInterval]: how long a node stays a member after its last heartbeat.
 *   [heartbeatInterval] is less than half of [memberTtl], so a heartbeat late by up to another interval
 *   keeps the node a member.
 * - [reconcileInterval]: how often a node compares the partitions it holds with its HRW target; a change of the
 *   members it notices reconciles at once.
 * - [routeRefreshInterval]: how often the route table is read from the leases and members; a failed forward refreshes
 *   it at once.
 * - [forwardTimeout]: an explicit upper bound on how long a forward waits for the owner's reply, capped by the
 *   command's own deadline; null (the default) means no separate cap, so a waited command follows its wait deadline
 *   (or inherited execution deadline) and a command without a wait uses the node's default wait (`wow.wait.default-timeout`).
 *   A forward sent and not answered by its deadline is reported unknown, not run locally; only a forward the owner
 *   surely did not receive runs locally. Setting this below callers' waits makes slow commands answer unknown sooner
 *   on non-owner nodes.
 * - [maxInFlightPerNode]: the forwards this node may have outstanding to one peer; one more is refused busy, not run
 *   locally.
 * - [drainTimeout]: how long a hand-off waits for the partition's commands in flight before it moves on.
 * - [reconcileTimeout]: how long one reconcile may go without finishing a step for one partition (an acquisition, a
 *   hand-off) before the node takes itself as stuck: it fences the group, leaving the members until the reconcile
 *   moves again and giving up its leases, so the others take the partitions it cannot run. Well above what one step
 *   takes: a hand-off's drain, then the stop of each runtime; longer than [drainTimeout], and longer than [leaseTtl],
 *   so a fence never comes before the node would take an unrenewed lease as lost.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
@InternalWowApi
@Poko
class ClusterOptions @InternalWowApi constructor(
    val leaseTtl: Duration = 10.seconds,
    val renewInterval: Duration = 3.seconds,
    val memberTtl: Duration = 10.seconds,
    val heartbeatInterval: Duration = 3.seconds,
    val reconcileInterval: Duration = 1.seconds,
    val routeRefreshInterval: Duration = 1.seconds,
    val forwardTimeout: Duration? = null,
    val maxInFlightPerNode: Int = 1_024,
    val drainTimeout: Duration = 10.seconds,
    val leaseParallelism: Int = 16,
    val reconcileTimeout: Duration = 1.minutes,
) {
    init {
        require(renewInterval.isPositive() && renewInterval < leaseTtl) { "A lease is renewed before it expires." }
        // A lease unrenewed for leaseTtl - renewInterval is taken as lost: a round must come before that.
        require(renewInterval * 2 < leaseTtl) {
            "The renew interval $renewInterval must be less than half the lease TTL $leaseTtl: a lease unrenewed for " +
                "leaseTtl - renewInterval is taken as lost, so a longer interval loses every lease between two rounds."
        }
        require(heartbeatInterval.isPositive() && heartbeatInterval < memberTtl) {
            "A member heartbeats before its membership expires."
        }
        // Heartbeats follow one another, each after the interval and the call: one slow call must not
        // let the membership expire and move the partitions away.
        require(heartbeatInterval * 2 < memberTtl) {
            "The heartbeat interval $heartbeatInterval must be less than half the member TTL $memberTtl: a node " +
                "whose heartbeat is late once would otherwise drop out of the members and lose its partitions."
        }
        require(reconcileInterval.isPositive()) { "The reconcile interval is positive." }
        require(routeRefreshInterval.isPositive()) { "The route refresh interval is positive." }
        require(forwardTimeout == null || forwardTimeout.isPositive()) { "The forward timeout is positive." }
        require(maxInFlightPerNode >= 1) { "A peer takes at least one forward." }
        require(!drainTimeout.isNegative()) { "The drain timeout is never negative." }
        require(leaseParallelism >= 1) { "At least one lease call runs at a time." }
        require(reconcileTimeout.isPositive()) { "The reconcile timeout is positive." }
        // A reconcile hands partitions off, each waiting up to the drain timeout.
        require(reconcileTimeout > drainTimeout) {
            "The reconcile timeout $reconcileTimeout must be longer than the drain timeout $drainTimeout: a " +
                "hand-off waits up to the drain timeout, and a node reconciling longer takes itself as stuck and " +
                "leaves the members."
        }
        // A stuck reconcile gives up the node's leases: not before an unrenewed one would be taken as lost.
        require(reconcileTimeout > leaseTtl) {
            "The reconcile timeout $reconcileTimeout must be longer than the lease TTL $leaseTtl: a node whose " +
                "reconcile finishes no step for the reconcile timeout gives up its leases, which must not come " +
                "sooner than a lease left unrenewed expires. Raise the reconcile timeout above $leaseTtl, or lower " +
                "the lease TTL below $reconcileTimeout."
        }
    }
}

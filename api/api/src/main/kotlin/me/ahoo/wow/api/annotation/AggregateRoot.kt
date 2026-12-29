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

package me.ahoo.wow.api.annotation

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import kotlin.reflect.KClass

/**
 * An aggregate root: the compiler turns it into an aggregate model, with its command functions
 * ([OnCommand] or named `onCommand`), its state's sourcing functions ([OnSourcing] or named `onSourcing`) and its
 * [AfterCommand] hooks. The aggregate is named by its [Name], or by its simple name in `snake_case`.
 *
 * [lifecycle] lists the lifecycle commands (`me.ahoo.wow.api.lifecycle`) the aggregate handles, every
 * one by default; an empty list enables none. The compiler rejects a class that is not a lifecycle
 * command, passes the list to the model's `lifecycle(...)` and writes it into the Manifest.
 *
 * The aggregate's state events are a stream its context publishes for other contexts, as the
 * Manifest's `published` lists it: [published] false keeps the aggregate out of it; [publishState] false publishes
 * its events without the state after each commit, for a state too large to send (the Manifest writes it as the
 * published entry's `includeState`); [topic] names the
 * Kafka topic, `wow.<context>.<aggregate>.state` when empty. A topic is at most 249 characters of `a-z`, `A-Z`,
 * `0-9`, `.`, `_` and `-`, and neither `.` nor `..`.
 *
 * The stream carries the state and the events' bodies masked as a read masks them (`@Sensitive` of `wow-query-api`):
 * every `CONFIDENTIAL` value, and every `DISPLAY` value unless [revealsDisplay] is true. [revealsDisplay] declares that
 * the stream reveals its `DISPLAY` values raw, to every reader of the topic, other contexts, other services and
 * external consumers alike, for as long as the topic retains them; the Manifest's `published` and the peer contract
 * carry it, so a consumer knows what it receives. The service's `wow.query.sensitivity.display-shared` off masks them
 * all the same. The compiler rejects it on an aggregate that is not published, and the build on one whose published
 * state and events hold no `DISPLAY` value. Turning it off later is a breaking change of the contract.
 *
 * [ownership] says who the aggregate belongs to besides its tenant: [Ownership.OWNER] by default, the
 * owner of the command that creates it; [Ownership.TENANT] for a resource every caller of the tenant reads, such as a
 * product, whose owner is not recorded and whose reads are not restricted by owner. The compiler passes it to the
 * model and writes it into the Manifest, where query admission reads it.
 *
 * [idSource] says where the aggregate's id comes from: [AggregateIdSource.ASSIGNED] by default, the request's or one
 * admission generates; [AggregateIdSource.OWNER] for an aggregate whose id is its owner's, one per owner, such as a
 * buyer's basket. Its routes for an owner-level caller name no id and mean "mine"; the routes by id are for the callers
 * with no owner. The compiler requires [Ownership.OWNER] for it, leaves `TransferOwner` out of the default
 * [lifecycle] and rejects it when listed, and writes the source into the Manifest.
 *
 * [snapshot] false turns the aggregate's snapshots off: no snapshot subscription writes them, the
 * Manifest marks them disabled and lists no snapshot query, and a wait has no snapshot stage for it: a caller that asks
 * for none waits until its command is committed, and a wait that asks for the snapshot is rejected at admission. Its
 * state is rebuilt from the log; keep its streams short.
 *
 * [stateRevision] is the revision of the state's structure as snapshots hold it, 1 by default, as an
 * event's `@Revision`. Raise it when the snapshots already written no longer read as the state, or no longer hold
 * what the state now derives: an `evolve` or `@Upgrade` whose meaning changed, a field renamed or retyped, or a field
 * added that the history must compute. The service then rebuilds the stored snapshots from the log in place, in the
 * background. Any other field added needs no new revision for the service to run, but a snapshot stays without it until
 * its aggregate commits again, or until a load past the cache replays the log in its place, which has that one snapshot
 * written again in the background; a query takes the field as null until then. So a nullable field added with a `null`
 * default keeps the snapshots readable, but any change of the state's JSON shape (the Manifest's `state.fingerprint`)
 * at an unchanged revision has snapshot queries report `Wow-Freshness: behind` until every snapshot of the earlier
 * shape is written again. The Manifest compatibility gate names each added never-null or computed field, each renamed
 * state field, and each type narrowed from null at an unchanged revision, with the revision to write; where it names
 * none of these but the state's fingerprint moved, it warns of that, with the revision to write too. Whether a nullable
 * added field should hold more than null there is yours to say. The revision covers the service's own snapshots only:
 * the state is also the snapshot query's fields and, unless the stream leaves it out, the payload of the published
 * stream, so the Manifest compatibility gate reports a field removed, retyped or made required, or a required one added
 * (a never-null property of the class body is one), as breaking whatever the revision, unless the aggregate has neither
 * (a new major version, or a new field beside the old one, then).
 *
 * [accessRevision] is the revision of how the aggregate's access attributes (`@Access`) are derived from its state, 1
 * by default. Raise it when the attributes its history carries are no longer what the state derives, while each
 * attribute keeps its name, type and multiplicity: a member that derives its value another way, or an `evolve` or
 * `@Upgrade` that changes what it reads. Once no node of the earlier revision is left, the service walks the
 * aggregate's history again in the background, as it does when the declared attributes change: it stamps each
 * aggregate's streams, and the Elasticsearch events index, with the attributes of its current state, and rewrites its
 * snapshots; a rollback walks it again. Wow cannot see that a derivation changed: without a new revision the history
 * keeps the earlier values until each aggregate commits again. The revision is the service's own: the Manifest does
 * not hold it, and its compatibility gate sees no change of it.
 *
 * [retiredEvents] lists the events the aggregate no longer has (as 9.x's `DroppedEvent`): delete the
 * event's class and its sourcing function, and list its name here, so its history still loads. Each is the name the
 * log stores the event under, as the model named it (its `@Name`, or one of its `@Alias` names when the records hold
 * that one): a name without a dot is within the aggregate, `context.aggregate.Name` in the log; one with dots is the
 * full stored name. A record of a retired event is skipped, never read: rebuilding the state applies nothing for it,
 * though its stream still counts as a version, and a subscription passes over it. A record under a name that is
 * neither an event's nor retired still fails to read. The compiler rejects a blank name, one listed twice, and one
 * that is the name or a former name of one of the aggregate's events or commands. The Manifest writes the list as the
 * aggregate's `retired`.
 */
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
annotation class AggregateRoot(
    val lifecycle: Array<KClass<*>> = [
        DeleteAggregate::class,
        RestoreAggregate::class,
        TransferOwner::class,
        TransferSpace::class,
    ],
    val published: Boolean = true,
    val publishState: Boolean = true,
    val topic: String = "",
    val revealsDisplay: Boolean = false,
    val ownership: Ownership = Ownership.OWNER,
    val idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
    val snapshot: Boolean = true,
    val stateRevision: Int = 1,
    val retiredEvents: Array<String> = [],
    val accessRevision: Int = 1,
)

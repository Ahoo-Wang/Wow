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

package me.ahoo.wow.ops.api.topology

/*
 * The static topology records ops maps from each listed service's Manifest (and its own), without `$defs` JSON
 * Schemas. The ops context owns its own wire types here, as it does for `ParkedEntry`, so stored topology snapshots
 * stay decoupled from internal manifest classes and ignore future fields leniently.
 */

/** An HTTP route of a command. */
data class TopologyRoute(val method: String, val path: String)

/** A command accepted by an aggregate, or mounted under its routes. */
data class TopologyCommand(
    val name: String,
    val creation: String = "none",
    val produces: List<String>? = null,
    val routes: List<TopologyRoute> = emptyList(),
    val mounted: Boolean = false,
    val transformsTo: List<String>? = null,
    val description: String? = null,
    val system: Boolean = false,
    val internal: Boolean = false,
)

/** A domain event produced by an aggregate. */
data class TopologyEvent(
    val name: String,
    val revision: Int = 1,
    val description: String? = null,
)

/** An aggregate root of a bounded context, with the commands it accepts and the events it produces. */
data class TopologyAggregate(
    val name: String,
    val description: String? = null,
    val commands: List<TopologyCommand> = emptyList(),
    val events: List<TopologyEvent> = emptyList(),
    val queries: List<String> = emptyList(),
    val schedules: List<String>? = null,
    val ownership: String = "owner",
)

/** What a subscription reads: the [context], [aggregates] and [events] it subscribes to. */
data class TopologySource(
    val context: String? = null,
    val aggregates: List<String> = emptyList(),
    val events: List<String> = emptyList(),
)

/** A schedule job of an `@OnSchedule` handler. */
data class TopologyJob(
    val name: String,
    val cron: String,
    val timeZone: String = "UTC",
    val scope: String = "system",
)

/**
 * A subscription handler of a processor (`SAGA`, `PROJECTION`, or `REACTOR`): what events, receipts or jobs trigger it,
 * and which commands it derives, calls or schedules.
 */
data class TopologySubscription(
    val name: String,
    val kind: String,
    val processor: String,
    val function: String,
    val source: TopologySource = TopologySource(),
    val derives: List<String>? = null,
    val calls: List<String>? = null,
    val schedules: List<String>? = null,
    val rejected: List<String>? = null,
    val committed: List<String>? = null,
    val job: TopologyJob? = null,
)

/** A published state-event stream of an aggregate for cross-context consumption. */
data class TopologyPublished(
    val aggregate: String,
    val topic: String,
    val includeState: Boolean = true,
)

/** The static topology of one bounded context: its aggregates, processors, and published event streams. */
data class TopologyContext(
    val name: String,
    val description: String? = null,
    val aggregates: List<TopologyAggregate> = emptyList(),
    val subscriptions: List<TopologySubscription> = emptyList(),
    val published: List<TopologyPublished> = emptyList(),
)

/** Whether a context's topology is active in the topology view or has been removed by an operator. */
object TopologyStatus {
    const val ACTIVE: String = "active"
    const val REMOVED: String = "removed"
}

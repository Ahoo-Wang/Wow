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

package me.ahoo.wow.migrate

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.lifecycle.Lifecycle
import tools.jackson.core.JacksonException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * `migration-map.json`, format 1 (principle 5, §6): what the `wow-migrate` Skill wrote while rewriting a
 * 9.x domain, and what the data tool checks against the event types the 9.x store holds and the V10 Manifest before it
 * imports anything ([MappingCheck]).
 *
 * ```json
 * {
 *   "format": 1,
 *   "headers": { "app_id": "app" },
 *   "aggregates": [
 *     {
 *       "from": "example-service.order",
 *       "to": "example.order",
 *       "commands": [ { "from": "create_order", "to": "CreateOrder" } ],
 *       "events": [
 *         { "from": "order_created", "fromRevision": "0.0.1", "to": "OrderCreated", "toRevision": 1,
 *           "upgrade": "upgradeOrderCreatedFrom1" },
 *         { "from": "owner_transferred", "to": "wow.lifecycle.OwnerTransferred", "fields": { "toOwnerId": "ownerId" } },
 *         { "from": "order_cancelled", "to": "OrderCancelled", "lifecycle": { "to": "wow.lifecycle.AggregateDeleted" } },
 *         { "from": "order_archived", "to": "OrderArchived", "retire": true },
 *         { "from": "order_noted", "drop": true }
 *       ],
 *       "state": { "fields": { "orderStatus": "status" }, "ignore": ["payable", "items.totalPrice"] },
 *       "reservations": [ { "from": "order_no", "namespace": "order.no", "tenancy": "SYSTEM", "ownerId": "orderId" } ]
 *     }
 *   ],
 *   "subscriptions": [
 *     { "from": "example-service.CartSaga" },
 *     { "from": "example-service.OrderSaga", "to": "OrderSaga", "functions": { "onEvent": "onOrderCreated" } }
 *   ],
 *   "excluded": [
 *     { "aggregate": "example-service.audit", "reason": "Another V10 store takes it" },
 *     { "aggregate": "example-service.order", "stream": "(empty)", "reason": "A 9.x defect: an order without an id" }
 *   ]
 * }
 * ```
 *
 * - [aggregates] maps each 9.x aggregate, `contextName.aggregateName` as the 9.x stream records them, to its V10
 *   aggregate type, `context.aggregate`: one entry each, as two would leave one of them unread.
 * - [headers] lists the 9.x stream headers kept as request facts, by their 9.x key, with their V10 name, one 9.x key
 *   each, as two would keep one value of a stream recording both. Every other header is dropped: 9.x framework
 *   headers ([NineXHeaders.FRAMEWORK]) become fields of their own or go, and a request fact not listed here is not
 *   recorded: the check warns of each the store holds.
 * - [subscriptions] maps the 9.x processors whose failed executions the 9.x compensation service still holds to the
 *   V10 subscriptions that park them ([SubscriptionMapping]).
 * - [exceptions] are what `draft-map` could not match ([MapDrafter]), one line each, for a person to resolve and then
 *   delete: the check warns of each it still finds, and reads nothing else from them.
 * - [excluded] are the 9.x aggregates, single instances' streams and `PrepareKey`s the map leaves out on purpose
 *   ([Exclusion]): the check warns of each with its reason, and the import reads none of them. `draft-map` never
 *   writes one: a person decides it.
 *
 * A file of another [format] is refused, as is a property this format does not define. [AggregateMapping.state] joined
 * format 1 with the state comparison (.2) as an optional property, not a new format: a map without it reads
 * as before, and only `compare` reads it. [AggregateMapping.reservations] and [EventMapping.retire] joined format 1 the
 * same way, and so did [subscriptions] (.4), [EventMapping.lifecycle], [exceptions] and [excluded].
 */
internal data class MigrationMap(
    val format: Int,
    val aggregates: List<AggregateMapping>,
    val headers: Map<String, String> = emptyMap(),
    val subscriptions: List<SubscriptionMapping> = emptyList(),
    val exceptions: List<String> = emptyList(),
    val excluded: List<Exclusion> = emptyList(),
) {
    init {
        require(format == FORMAT) {
            "migration-map.json format $format is not supported; this tool reads format $FORMAT."
        }
        val framework = headers.keys.filter(NineXHeaders::isFramework)
        require(framework.isEmpty()) {
            "migration-map.json keeps the 9.x framework headers $framework as request facts."
        }
        require(headers.values.none { it.isBlank() }) { "migration-map.json renames a header to a blank name." }
        val reserved = headers.values.filter(::isReservedHeader)
        require(reserved.isEmpty()) {
            "migration-map.json renames a 9.x header into V10's reserved framework namespace (wow., wow-): $reserved."
        }
        // Two entries that become one would leave one unread, whichever every command took: refused, as the tag keys.
        requireUnique(aggregates.map { it.source() }) {
            "migration-map.json maps the 9.x aggregates $it twice: one entry each."
        }
        requireUnique(aggregates.flatMap { aggregate -> aggregate.reservations.map { it.from } }) {
            "migration-map.json maps the 9.x PrepareKeys $it twice: one entry each."
        }
        requireUnique(subscriptions.map { it.source() }) {
            "migration-map.json maps the 9.x processors $it twice: one entry each."
        }
        requireUnique(excluded.map { it.subject() }) {
            "migration-map.json excludes $it twice: one entry each."
        }
        checkExclusionsAgainstMapped()
        require(headers.merged().isEmpty()) {
            "migration-map.json renames several 9.x headers to one request fact: ${headers.merged()}."
        }
    }

    private fun checkExclusionsAgainstMapped() {
        val mappedAggregates = aggregates.mapTo(HashSet()) { it.source() }
        val mappedPrepareKeys = aggregates.flatMap { it.reservations }.mapTo(HashSet()) { it.from }
        val overlap = excluded.filter { exclusion ->
            exclusion.stream == null && (
                exclusion.source() in mappedAggregates || exclusion.prepareKey in mappedPrepareKeys
                )
        }.map { it.subject() }
        require(overlap.isEmpty()) { "migration-map.json both maps and excludes $overlap." }
    }

    companion object {
        /** The format this tool reads and the Skill writes. */
        const val FORMAT: Int = 1

        private val RESERVED_HEADER_PREFIXES = listOf("wow-", "wow.")

        private fun isReservedHeader(header: String): Boolean =
            RESERVED_HEADER_PREFIXES.any { header.startsWith(it, ignoreCase = true) }

        /** Reads a `migration-map.json` from its [text]. */
        fun read(text: String): MigrationMap = MigrationJson.strict.readValue(text, MigrationMap::class.java)

        /** Reads a `migration-map.json` from [path], naming the file in a [MigrationException] when it cannot. */
        fun read(path: Path): MigrationMap = try {
            read(Files.readString(path))
        } catch (failure: IOException) {
            throw MigrationException("Could not read $path: ${failure.message ?: failure.javaClass.simpleName}.")
                .apply { initCause(failure) }
        } catch (failure: JacksonException) {
            val detail = (failure.cause as? IllegalArgumentException)?.message ?: failure.originalMessage
            throw MigrationException("$path is not valid: $detail").apply { initCause(failure) }
        }
    }
}

/**
 * A 9.x [aggregate] (`contextName.aggregateName`) or [prepareKey] the map leaves out on purpose, for the [reason] a
 * person gives: it names one of them. A 9.x store whose aggregates go to several V10 stores is migrated by one map per
 * V10 store, each excluding what another one takes.
 *
 * With [stream], it leaves out the streams of one instance of [aggregate] alone, named by its 9.x aggregate id in
 * every tenant: an instance V10 cannot take, such as one whose id it refuses ([RefusedIds]), a 9.x data defect. The
 * empty id is named [RefusedIds.EMPTY], and an id that is that very text by a `\` before it ([RefusedIds.nameOf]), as the
 * check's problem prints each.
 */
internal data class Exclusion(
    val aggregate: String? = null,
    val prepareKey: String? = null,
    val reason: String = "",
    val stream: String? = null,
) {
    init {
        require((aggregate == null) != (prepareKey == null)) {
            "An excluded entry names an aggregate or a prepareKey, one of them: $this"
        }
        require(aggregate == null || aggregate.lastIndexOf('.') in 1 until aggregate.length - 1) {
            "A 9.x aggregate is named contextName.aggregateName: $aggregate"
        }
        require(prepareKey == null || prepareKey.isNotBlank()) { "An excluded PrepareKey has a name." }
        require(stream == null || aggregate != null) { "An excluded stream names its aggregate: $this" }
        require(stream == null || stream.isNotEmpty()) {
            "An excluded stream of $aggregate names its 9.x aggregate id; the empty one is ${RefusedIds.EMPTY}."
        }
        require(reason.isNotBlank()) { "The excluded ${subject()} needs a reason." }
    }

    /** The 9.x aggregate it leaves out, or one instance of; null for a `PrepareKey`. */
    fun source(): NineXAggregate? = aggregate?.lastIndexOf('.')?.let {
        NineXAggregate(aggregate.substring(0, it), aggregate.substring(it + 1))
    }

    /** The 9.x aggregate and the instance id, as [stream] names it, whose streams it leaves out; null for any other. */
    fun excludedStream(): Pair<NineXAggregate, String>? = stream?.let { name -> source()?.let { it to name } }

    /** What it leaves out, as a message names it. */
    fun subject(): String = when {
        stream != null -> "9.x stream $aggregate ${RefusedIds.quoted(stream)}"
        aggregate != null -> "9.x aggregate $aggregate"
        else -> "9.x PrepareKey $prepareKey"
    }
}

/**
 * What the import records as the owner of a 9.x stream that records none, of an aggregate whose id is its owner's in
 * V10 ([AggregateMapping.missingOwner]).
 */
internal enum class MissingOwner(val wire: String) {
    /**
     * The instance's id, as V10 records the owner of every such aggregate ([AggregatePlan.importedScope]): the stream
     * carries the header [FILLED_OWNER_HEADER] with this value, which says so.
     */
    @JsonProperty("aggregate-id")
    AGGREGATE_ID("aggregate-id"),
}

/** The header a stream whose owner the import filled ([MissingOwner]) carries, its value how it was filled. */
internal const val FILLED_OWNER_HEADER: String = "wow.migrate.owner"

/** The way out a problem of a stream that records no owner gives besides the others: the map fills it. */
internal const val MISSING_OWNER_WAY: String =
    " let the map fill a missing owner with the id (\"missingOwner\": \"aggregate-id\" on its mapping),"

/**
 * One 9.x aggregate [from] (`contextName.aggregateName`) imported as the V10 aggregate type [to]
 * (`context.aggregate`).
 *
 * - [commands] map the 9.x command names a stream records (its `upstream_name` header) to V10 command names. A stream
 *   records the type of the command that produced it, so every command found in the store needs one.
 * - [defaultCommand] is the V10 command name of a stream that records no command name; without it, such a stream
 *   fails the check.
 * - [events] map the 9.x event names (and revisions) to V10 event names and revisions, retire or drop them.
 * - [state] says how a 9.x snapshot's state reads as the V10 state when `compare` compares them ([StateMapping]);
 *   by default field for field.
 * - [reservations] map the 9.x `PrepareKey`s whose values name an instance of this aggregate to V10 reservation
 *   namespaces ([ReservationMapping]): every `PrepareKey` the store holds needs one.
 * - [tags] map the 9.x tag keys the aggregate's tags events wrote and its snapshots hold to V10 access attributes
 *   ([TagMapping]), or leave one out for a reason: every key the store holds needs one. The tags event itself maps to
 *   the V10 domain event that sets them ([EventMapping.tags]).
 * - [missingOwner] is what the import records as the owner of a stream that records none, for an aggregate whose id
 *   is its owner's in V10 ([MissingOwner]): unset, such a stream fails the check, as one that records another owner
 *   always does. A person writes it, never `draft-map`: it gives the data an owner.
 *
 * A V10 name without a dot is the simple name in [to]'s namespace (`OrderCreated` is `example.order.OrderCreated`);
 * one with a dot is a system name such as `wow.lifecycle.AggregateDeleted`.
 */
internal data class AggregateMapping(
    val from: String,
    val to: String,
    val commands: List<CommandMapping> = emptyList(),
    val events: List<EventMapping> = emptyList(),
    val defaultCommand: String? = null,
    val state: StateMapping = StateMapping(),
    val reservations: List<ReservationMapping> = emptyList(),
    val tags: List<TagMapping> = emptyList(),
    val missingOwner: MissingOwner? = null,
) {
    init {
        val dot = from.lastIndexOf('.')
        require(dot in 1 until from.length - 1) { "A 9.x aggregate is named contextName.aggregateName: $from" }
        tags.groupBy { it.key }.filterValues { it.size > 1 }.keys.forEach {
            throw IllegalArgumentException("$from maps the 9.x tag key $it twice.")
        }
        tags.filter { it.to != null }.groupBy { it.to }.filterValues { it.size > 1 }.forEach { (to, keys) ->
            throw IllegalArgumentException("$from maps the 9.x tag keys ${keys.map { it.key }} all to $to.")
        }
        val written = tags.filter { it.written }.mapNotNull { it.to }.toSet()
        events.filter { it.tags }.forEach { event ->
            val onto = event.fields.entries.filter { it.value in written }.sortedBy { it.key }
            require(onto.isEmpty()) {
                "$from: the tags event ${event.from} renames 9.x fields to the attributes its tags are written as: " +
                    "${onto.joinToString { "${it.key} to ${it.value}" }}."
            }
        }
        val toDot = to.indexOf('.')
        require(toDot in 1 until to.length - 1) { "A V10 aggregate type is named context.aggregate: $to" }
        require(defaultCommand == null || defaultCommand.isNotBlank()) { "$from has a blank default command." }
        requireUnique(commands.map { it.from }) { "$from maps the 9.x commands $it twice: one entry each." }
        requireUnique(events.map { "${it.from}@${it.fromRevision ?: "*"}" }) {
            "$from maps the 9.x events $it twice: one entry each."
        }
        requireUnique(reservations.map { it.from }) { "$from maps the 9.x PrepareKeys $it twice: one entry each." }
    }

    /** The 9.x aggregate. */
    fun source(): NineXAggregate = from.lastIndexOf('.').let {
        NineXAggregate(from.substring(0, it), from.substring(it + 1))
    }

    /** The mapping of the 9.x tag [key]; null when [tags] has none. */
    fun tagOf(key: String): TagMapping? = tags.firstOrNull { it.key == key }
}

/** The 9.x command [from] imported as the V10 command [to]. */
internal data class CommandMapping(val from: String, val to: String) {
    init {
        require(from.isNotBlank()) { "A command mapping names its 9.x command." }
        require(to.isNotBlank()) { "The command mapping of $from names its V10 command." }
    }
}

/**
 * The 9.x event [from], of the 9.x revision [fromRevision] (any revision when null), imported as the V10 event [to]
 * of the revision [toRevision]; imported under the retired name [to] when [retire] is set; or left out of its stream
 * when [drop] is set.
 *
 * - [retire] is for an event the V10 aggregate retired (the 9.x `DroppedEvent`): the record is written
 *   as stored under the name [to], which the aggregate lists in `@AggregateRoot(retiredEvents)` (the Manifest's
 *   `retired`), so loading skips it and its stream still counts as a version. The mapping check fails when [to] is
 *   not retired there.
 * - [tags] is for 9.x's tags event (`default_resource_tags_applied`, or an event implementing `ResourceTagsApplied`):
 *   its payload's `tags` become fields of the V10 event [to], one per applied key of [AggregateMapping.tags], named as
 *   the access attribute, each value converted by the attribute's Manifest entry ([TagValues]). Every such attribute
 *   is written, an absent key as none (null, or an empty list), as 9.x replaced the whole map; the payload's other
 *   fields are kept, renamed by [fields]. An attribute the tags are written as is theirs alone: [AggregateMapping]
 *   refuses a rename onto one, and a stream whose payload holds a field of that name fails, as one value would
 *   overwrite the other. `draft-map` sets it on the 9.x tags event, so the import never guesses.
 * - [drop] leaves the event out of its stream. A stream whose every event is dropped would leave its version empty,
 *   which the log cannot hold: the mapping check counts such streams and fails before anything is imported; map
 *   those events with [retire] instead.
 *
 * - [toRevision] is the revision the 9.x payload has in V10: a 9.x shape is revision 1, and when the V10 class moved
 *   on, its `@Upgrade` functions read it up to the current revision. It is at most the Manifest's revision.
 * - [fields] renames top-level payload fields, 9.x name to V10 name: for system events whose shape V10 fixes, such as
 *   the 9.x `OwnerTransferred.toOwnerId`, which is `wow.lifecycle.OwnerTransferred.ownerId`. A domain event's shape
 *   changes belong to its upgrade functions, not here.
 * - [upgrade] names the V10 upgrade function the Skill wrote for it; recorded for the report, not run by the tool.
 * - [lifecycle] is the system lifecycle event written right after it in the same stream ([LifecycleMapping]): for a
 *   9.x domain event that implements a lifecycle event (`UserDeleted : AggregateDeleted`, a view's
 *   `ViewAudienceChanged : OwnerTransferred`), which V10 composes from the domain event and the lifecycle one.
 */
internal data class EventMapping(
    val from: String,
    val fromRevision: String? = null,
    val to: String? = null,
    val toRevision: Int = 1,
    val drop: Boolean = false,
    val retire: Boolean = false,
    val fields: Map<String, String> = emptyMap(),
    val upgrade: String? = null,
    val lifecycle: LifecycleMapping? = null,
    val tags: Boolean = false,
) {
    init {
        require(from.isNotBlank()) { "An event mapping names its 9.x event." }
        require(!tags || to != null && !retire) {
            "The event mapping of $from writes the 9.x tags into the V10 event it names: it neither drops nor retires it."
        }
        require(lifecycle == null || !drop && !retire) {
            "The event mapping of $from writes the lifecycle event ${lifecycle?.to} beside an event it drops or retires."
        }
        require(!(drop && retire)) { "The event mapping of $from both drops and retires it." }
        require(drop == (to == null)) { "The event mapping of $from either names its V10 event or drops it." }
        require(to == null || to.isNotBlank()) { "The event mapping of $from names a blank V10 event." }
        require(toRevision >= 1) { "The event mapping of $from has a V10 revision below 1." }
        require(!drop || fields.isEmpty()) { "The event mapping of $from drops it and renames its fields." }
        require(!retire || fields.isEmpty()) { "The event mapping of $from retires it and renames its fields." }
        require(fields.merged().isEmpty()) {
            "The event mapping of $from renames several 9.x fields to one V10 field: ${fields.merged()}."
        }
        // Its body is the 9.x payload as stored, renamed by [fields]: a lifecycle event it is written as reads its
        // fields from it, which nothing else checks before the import appends it (#10033).
        val missing = LifecycleMapping.REQUIRED[to.takeUnless { retire }]?.minus(fields.values.toSet()).orEmpty()
        require(missing.isEmpty()) {
            "The event mapping of $from writes $to, whose body needs $missing: name the 9.x field each comes from " +
                "in \"fields\" (${missing.joinToString { "\"<9.x field>\": \"$it\"" }}), or " +
                "${missing.joinToString { "\"$it\": \"$it\"" }} when its payload holds it under that name."
        }
    }
}

/**
 * The fields these renames give more than one 9.x name, each with those names (`amount from amount, oldAmount`); empty
 * when every rename has a field of its own. A swap (`a` to `b`, `b` to `a`) has none.
 */
internal fun Map<String, String>.merged(): String =
    entries.groupBy({ it.value }, { it.key })
        .filterValues { it.size > 1 }
        .entries.sortedBy { it.key }
        .joinToString("; ") { (to, from) -> "$to from ${from.sorted().joinToString()}" }

/** Refuses [keys] that appear more than once, passing the duplicates to [message]. */
private inline fun <T> requireUnique(keys: List<T>, message: (Set<T>) -> String) {
    val duplicates = keys.groupBy { it }.filterValues { it.size > 1 }.keys
    require(duplicates.isEmpty()) { message(duplicates) }
}

/**
 * The system lifecycle event [to] a 9.x event that implemented one is composed with in V10: written right after the
 * mapped event, in the same stream, so V10 marks the aggregate deleted or restored, or moves its owner or space, as
 * 9.x did. [to] is one of `wow.lifecycle.AggregateDeleted`, `AggregateRestored` (9.x `AggregateRecovered`),
 * `OwnerTransferred` and `SpaceTransferred`. 9.x `ResourceTagsApplied` has no lifecycle event any more: its tags
 * become fields of the V10 domain event its mapping names ([EventMapping.tags]).
 *
 * [fields] build its payload from the 9.x payload, 9.x name to V10 name (`"toOwnerId": "ownerId"`): it holds those
 * fields alone, and each must be in the 9.x payload. The fields the lifecycle event needs ([REQUIRED]) must be among
 * the V10 names.
 */
internal data class LifecycleMapping(val to: String, val fields: Map<String, String> = emptyMap()) {
    init {
        require(to in REQUIRED) { "A lifecycle mapping writes one of ${REQUIRED.keys}, not $to." }
        val missing = REQUIRED.getValue(to) - fields.values.toSet()
        require(missing.isEmpty()) { "The lifecycle mapping to $to names no 9.x field for $missing." }
        require(fields.keys.none { it.isBlank() } && fields.values.none { it.isBlank() }) {
            "The lifecycle mapping to $to names a blank field."
        }
        require(fields.merged().isEmpty()) {
            "The lifecycle mapping to $to renames several 9.x fields to one field: ${fields.merged()}."
        }
    }

    companion object {
        /** The lifecycle events a mapping may write, with the payload fields each needs. */
        val REQUIRED: Map<String, Set<String>> = mapOf(
            Lifecycle.AGGREGATE_DELETED to emptySet(),
            Lifecycle.AGGREGATE_RESTORED to emptySet(),
            Lifecycle.OWNER_TRANSFERRED to setOf("ownerId"),
            Lifecycle.SPACE_TRANSFERRED to setOf("spaceId"),
        )
    }
}

/**
 * The 9.x `PrepareKey` named [from] (its MongoDB collection `prepare_<from>`) imported as V10 reservations in
 * [namespace], owned by instances of the enclosing aggregate:
 *
 * - each confirmed 9.x key (one prepared forever) becomes a confirmed reservation; a pending key (prepared with a time
 *   to live) or an expired one is not imported;
 * - its owner is the instance whose id the 9.x value holds: the value itself when [ownerId] is null, else the string
 *   at the dotted path [ownerId] in it (`userId`, `owner.id`). 9.x keys have no tenant, so the owner's tenant is the
 *   one its 9.x streams record;
 * - [tenancy] is where the key is unique in V10: [ReservationTenancy.TENANT], within the owner's tenant (the default
 *   of `DecideScope.reserve`), or [ReservationTenancy.SYSTEM], across the owner type's tenants, as every 9.x key was. It
 *   must be the tenancy the V10 decide function reserves the key with.
 */
internal data class ReservationMapping(
    val from: String,
    val namespace: String,
    val tenancy: ReservationTenancy = ReservationTenancy.TENANT,
    val ownerId: String? = null,
) {
    init {
        require(from.isNotBlank()) { "A reservation mapping names its 9.x PrepareKey." }
        require(namespace.isNotBlank()) { "The reservation mapping of $from names its V10 namespace." }
        require(ownerId == null || ownerId.split('.').none { it.isBlank() }) {
            "The reservation mapping of $from gives the owner id as a dotted path of names: $ownerId"
        }
    }
}

/**
 * How a 9.x snapshot's state reads as the V10 state, for the state comparison only ([StateDiff]; the import does not
 * read it):
 *
 * - [fields] renames top-level fields of the 9.x state, 9.x name to V10 name, where the Skill renamed a state
 *   property;
 * - [ignore] lists fields left out of the comparison on both sides, by their V10 name: a dotted path (`items.price`)
 *   goes into objects, and through an array into each of its elements. It is for a field only one side has by design
 *   (a 9.x property V10 dropped, a V10 property 9.x never had), an explained difference (step 4), not for
 *   hiding values that differ.
 */
internal data class StateMapping(val fields: Map<String, String> = emptyMap(), val ignore: List<String> = emptyList()) {
    init {
        require(fields.keys.none { it.isBlank() } && fields.values.none { it.isBlank() }) {
            "A state field mapping names both fields."
        }
        require(fields.merged().isEmpty()) {
            "A state field mapping renames several 9.x fields to one V10 field: ${fields.merged()}."
        }
        require(ignore.none { path -> path.split('.').any { it.isBlank() } }) {
            "An ignored state field is a dotted path of names: $ignore"
        }
    }
}

/**
 * The 9.x processor [from] (`contextName.processorName`, as a 9.x `ExecutionFailed` records its function) whose
 * failed executions are imported as parked entries of V10 subscriptions (.4). A V10
 * subscription is named `<processor>.<function>`; the 9.x function `f` of this processor is parked for:
 *
 * - `functions[f]` when it holds a dot: the whole V10 subscription name (`OrderSaga.onOrderCreated`), for a function
 *   that moved to another processor;
 * - else `<to>.<functions[f] or f>`, [to] defaulting to the 9.x processor name: a processor and its functions keep
 *   their 9.x names unless the map renames them.
 *
 * The mapping check fails when a resulting subscription is not in the Manifest.
 */
internal data class SubscriptionMapping(
    val from: String,
    val to: String? = null,
    val functions: Map<String, String> = emptyMap(),
) {
    init {
        val dot = from.lastIndexOf('.')
        require(dot in 1 until from.length - 1) { "A 9.x processor is named contextName.processorName: $from" }
        require(to == null || (to.isNotBlank() && '.' !in to)) { "$from maps to the V10 processor name $to." }
        require(functions.keys.none { it.isBlank() } && functions.values.none { it.isBlank() }) {
            "A function mapping of $from names both functions."
        }
        val invalid = functions.values.filter { name ->
            '.' in name && name.split('.').let { it.size != 2 || it.any(String::isBlank) }
        }
        require(invalid.isEmpty()) {
            "A function of $from maps to a V10 function name or a subscription name, processor.function: $functions"
        }
    }

    /** The 9.x processor. */
    fun source(): NineXProcessor {
        val dot = from.lastIndexOf('.')
        return NineXProcessor(from.substring(0, dot), from.substring(dot + 1))
    }

    /** The V10 subscription the 9.x [function] of this processor is parked for. */
    fun subscriptionOf(function: String): String {
        val name = functions[function] ?: function
        return if ('.' in name) name else "${to ?: source().processor}.$name"
    }
}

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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest

// The comparison of an aggregate with its baseline, as [ManifestCompatibility] states it: its state, commands,
// events, access attributes, query models and published stream.

/** [scope] is the aggregate's `context.aggregate`, which qualifies the names its events are stored under. */
internal fun Changes.compareAggregate(
    path: String,
    baseline: AggregateManifest,
    current: AggregateManifest,
    exposure: Exposure,
    scope: String,
) {
    val same = { left: String, right: String -> sameStoredName(scope, left, right) }
    compareState(path, baseline, current, exposure)
    if (baseline.snapshot.enabled != current.snapshot.enabled) {
        if (current.snapshot.enabled) {
            additive("$path.snapshot", "snapshots enabled")
        } else {
            breaking("$path.snapshot", "snapshots disabled")
        }
    }
    if (baseline.ownership != current.ownership) {
        breaking("$path.ownership", "ownership changed from ${baseline.ownership} to ${current.ownership}")
    }
    val owned = when {
        baseline.idSource == current.idSource -> null
        current.idSource == AggregateIdSource.OWNER -> Side.CURRENT
        else -> Side.BASELINE
    }
    if (owned != null) {
        breaking("$path.idSource", "id source changed from ${baseline.idSource} to ${current.idSource}")
    }
    compareNamed(
        "$path.commands",
        baseline.commands,
        current.commands,
        { it.name },
        "command",
        { entry, old, new -> compareCommand(entry, old, new, owned, scope, same) },
        { it.aliases },
        same,
        removed = { entry, old -> removedCommand(entry, scope, old) },
    )
    compareNamed(
        "$path.events",
        baseline.events,
        current.events,
        { it.name },
        "event",
        { entry, old, new -> compareEvent(entry, old, new, exposure, current.retired, scope, same) },
        { it.aliases },
        same,
        renamed = { entry, old, new -> renamedEvent(entry, old, new, exposure) },
        removed = { entry, old -> removedEvent(entry, old, current.retired, same) },
    )
    compareRetired("$path.retired", baseline.retired, current.retired, same)
    compareNamed("$path.queries", baseline.queries, current.queries, { it.model }, "query model", this::compareQuery)
    compareNamed(
        "$path.access",
        baseline.access,
        current.access,
        { it.name },
        "access attribute",
        this::compareAccess,
    )
}

/** An access attribute's values are stored, indexed and compared by policies: retyping it breaks them. */
private fun Changes.compareAccess(path: String, baseline: AccessAttributeManifest, current: AccessAttributeManifest) {
    if (baseline.type != current.type) {
        breaking(path, "access attribute type changed from ${baseline.type} to ${current.type}")
    }
    if (baseline.multiple != current.multiple) {
        breaking(path, if (current.multiple) "access attribute made multiple" else "access attribute made single")
    }
}

/**
 * The state schema, compared as the service's stored snapshots ([SchemaDirection.STORED]) and as what its readers read
 * ([readerBreaks]). Every aggregate's state has readers besides the service ([Exposure.state]): the state read's
 * clients at least. So a breaking change breaks whatever the state revision: a raised one rebuilds the stored
 * snapshots from the log, not what the readers were built against. A lowered revision breaks. A constraint counts
 * for the readers alone, as no stored snapshot is checked against one. No state change leaves history unreadable: a
 * snapshot is a cache, and one that no longer reads is dropped and the state replayed from the log (#8431), so what
 * the comparison of stored records finds unreadable is breaking here.
 */
private fun Changes.compareState(
    path: String,
    baseline: AggregateManifest,
    current: AggregateManifest,
    exposure: Exposure
) {
    val schemaChanges = schemas.compare(
        "$path.state",
        baseline.state.schema,
        current.state.schema,
        queryRoot = true,
        direction = SchemaDirection.STORED,
    ).map { if (it.kind == ChangeKind.UNREADABLE) it.copy(kind = ChangeKind.BREAKING) else it }
    val old = baseline.snapshot.stateRevision
    val new = current.snapshot.stateRevision
    val readers = exposure.state.joinToString(" and ")
    when {
        new < old -> {
            breaking("$path.snapshot.stateRevision", "state revision lowered from $old to $new")
            list += schemaChanges
        }

        new > old -> {
            additive("$path.snapshot.stateRevision", "state revision raised from $old to $new")
            list += schemaChanges.map {
                if (it.kind != ChangeKind.BREAKING) {
                    it
                } else {
                    it.copy(
                        description = "${it.description}: snapshots are rebuilt at state revision $new, but " +
                            "$readers read the state",
                    )
                }
            }
        }

        else -> list += schemaChanges.map {
            if (it.kind != ChangeKind.BREAKING) {
                it
            } else {
                it.copy(
                    description = "${it.description}: $readers read the state, which a new state revision " +
                        "does not change",
                )
            }
        }
    }
    readerBreaks("$path.state", baseline.state.schema, current.state.schema, schemaChanges, exposure.state)
}

/** Whether this path is [ancestor] or within it: a field, an item or a value of it. */
internal fun String.isUnder(ancestor: String): Boolean =
    this == ancestor || listOf(".", "[", "{").any { startsWith(ancestor + it) }

/**
 * What breaks the [readers] of an output (state, events, the published stream), which read what the service writes
 * now with what they were built against: the changes a reader breaks on ([SchemaDirection.OUTPUT]), such as a
 * field made optional, an enum value added or a number widened, that [own] does not already report as breaking. One
 * [own] reports unreadable is the service's alone, so its readers' break is reported beside it.
 * A revision only rebuilds or upgrades the service's own records, so it keeps none of these. Each takes the place of
 * the same change found additive for the service's own records: at its path, with its description, which the break
 * follows with what its reader loses (`range changed from int32 (an Int) to int64 (a Long): an Int cannot hold…`).
 */
private fun Changes.readerBreaks(
    path: String,
    baseline: String,
    current: String,
    own: List<ManifestChange>,
    readers: List<String>,
) {
    val ownBreaks = own.filter { it.kind == ChangeKind.BREAKING }.map { it.path }.toSet()
    val outputs = schemas.compare(path, baseline, current, path.endsWith(".state"), SchemaDirection.OUTPUT)
    // A write-only mark removed gives the readers a property the service's own records always held: theirs alone.
    list += outputs.filter { it.kind == ChangeKind.ADDITIVE && it.description == WRITE_ONLY_REMOVED }
    val breaks = outputs
        // A change under one that already breaks the service's own records is reported there.
        .filter { change -> change.kind == ChangeKind.BREAKING && ownBreaks.none { change.path.isUnder(it) } }
    list.removeAll { change ->
        change.kind == ChangeKind.ADDITIVE && breaks.any {
            it.path == change.path &&
                (it.description == change.description || it.description.startsWith("${change.description}: "))
        }
    }
    list += breaks.map { it.copy(description = "${it.description}: ${readers.joinToString(" and ")} read it") }
}

/** A context's own command, a schedule job's: compared as an aggregate's, with no id source to change. */
internal fun Changes.compareContextCommand(path: String, baseline: CommandManifest, current: CommandManifest) =
    compareCommand(path, baseline, current, owned = null, scope = null, same = ::sameName)

/**
 * A command; [owned] is the side whose aggregate's id is its owner's when the id source changed: its routes by no
 * id that the other side lacks are that change's, already reported.
 */
private fun Changes.compareCommand(
    path: String,
    baseline: CommandManifest,
    current: CommandManifest,
    owned: Side?,
    scope: String?,
    same: (String, String) -> Boolean,
) {
    compareAliases("$path.aliases", baseline.aliases, current.aliases, same)
    list += schemas.compare("$path.schema", baseline.schema, current.schema, commandBody = true)
    if (scope != null && isStored(scope, baseline)) {
        compareScheduledCommandAliases("$path.aliases", scope, baseline, current.aliases, same)
        compareScheduledCommandSchema("$path.schema", scope, baseline, current)
    }
    if (scope != null) {
        compareStoredCommandFields("$path.schema", scope, baseline, current)
    }
    compareInternal("$path.internal", baseline.internal, current.internal)
    compareMounted("$path.mounted", baseline.mounted, current.mounted)
    compareTransformsTo("$path.transformsTo", baseline.transformsTo, current.transformsTo)
    compareSystem("$path.system", baseline.system, current.system)
    compareOccurredAt("$path.occurredAtProperty", baseline.occurredAtProperty, current.occurredAtProperty)
    compareIdProperty("$path.idProperty", baseline.idProperty, current.idProperty)
    if (baseline.creation != current.creation) {
        val change = "creation changed from ${baseline.creation} to ${current.creation}"
        if (current.creation == Creation.ALLOWED) {
            additive("$path.creation", change)
        } else {
            breaking("$path.creation", change)
        }
    }
    val oldProduces = baseline.produces
    val newProduces = current.produces
    if (oldProduces != null && newProduces != null) {
        compareValues("$path.produces", oldProduces, newProduces, "produced event")
    } else if (oldProduces != newProduces) {
        additive(
            "$path.produces",
            if (newProduces == null) "produced events no longer declared" else "produced events declared"
        )
    }
    // The route is a parameter, not a receiver: an extension's `path` would read this function's.
    fun isOwn(route: RouteManifest, others: List<RouteManifest>) =
        CommandRoutes.idVariable(route.path) == null && route !in others
    compareRoutes(
        "$path.routes",
        if (owned == Side.BASELINE) baseline.routes.filterNot { isOwn(it, current.routes) } else baseline.routes,
        if (owned == Side.CURRENT) current.routes.filterNot { isOwn(it, baseline.routes) } else current.routes,
    )
}

/**
 * The body field a command's aggregate id is read from (`@AggregateId`), which clients name it by
 * (`CommandIndex.idPropertyOf`, the HTTP reference): one added is additive, since a sender that names none is routed as
 * before; one removed or moved to another field is breaking, since a sender's body names the aggregate by a field the
 * command no longer reads, and a creation without it takes a generated id (#6842).
 */
private fun Changes.compareIdProperty(path: String, baseline: String?, current: String?) {
    when {
        baseline == current -> Unit
        baseline == null -> additive(path, "the body names the command's aggregate, by $current")
        current == null -> breaking(path, "the body no longer names the command's aggregate, by $baseline")
        else -> breaking(path, "the body names the command's aggregate by $current, not $baseline")
    }
}

/**
 * A creation command's declaration of when it occurred (`@OccurredAt`): one added is additive, since a sender that
 * gives no time keeps the clock's; one removed or moved to another property is breaking, since an importer's times
 * would then be ignored, or read from a property it does not send.
 */
private fun Changes.compareOccurredAt(path: String, baseline: String?, current: String?) {
    when {
        baseline == current -> Unit
        baseline == null -> additive(path, "the command declares when it occurred, by $current")
        current == null -> breaking(
            path,
            "the command no longer declares when it occurred: an importer's times are ignored"
        )
        else -> breaking(path, "the command declares when it occurred by $current, not $baseline")
    }
}

/** A command made internal, whose public routes go, or made public, whose public routes come. */
private fun Changes.compareInternal(path: String, baseline: Boolean, current: Boolean) {
    if (current && !baseline) {
        breaking(path, "the command was made internal: the public port no longer serves its routes")
    } else if (baseline && !current) {
        additive(path, "the command was made public: the public port serves its routes")
    }
}

/**
 * A decided command made mounted (`@MountedCommand`), or back (#9035): breaks both ways because a client waiting on
 * its results now waits on transformed target commands (or vice versa) and generated client routing changes.
 */
private fun Changes.compareMounted(path: String, baseline: Boolean, current: Boolean) {
    if (baseline == current) return
    if (current) {
        breaking(
            path,
            "the command was made mounted: a transformer now turns it into another command instead of the aggregate " +
                "deciding it",
        )
    } else {
        breaking(
            path,
            "the command is no longer mounted: the aggregate now decides it directly instead of transforming it",
        )
    }
}

/** A command switching between system and domain breaks its routing and contract (#9035). */
private fun Changes.compareSystem(path: String, baseline: Boolean, current: Boolean) {
    if (baseline == current) return
    breaking(
        path,
        if (current) "the command became a system command" else "the command is no longer a system command",
    )
}

/**
 * The commands a mounted command transforms into (`@MountedCommand(transformsTo)`, #9035), compared by their wire
 * names through [ReferencedCommands]: a target removed breaks a client waiting for it, a target added is additive, and
 * declaring or dropping the list is additive (as for `produces` and `derives`).
 */
private fun Changes.compareTransformsTo(path: String, baseline: List<String>?, current: List<String>?) {
    val oldTargets = baseline?.let(commands::recorded)
    val newTargets = current?.let(commands::built)
    if (oldTargets != null && newTargets != null) {
        compareCommands(path, oldTargets, newTargets, "transformed command")
    } else if (oldTargets != newTargets) {
        additive(
            path,
            if (newTargets == null) "transformed commands no longer declared" else "transformed commands declared",
        )
    }
}

/**
 * An event, compared as the service's stored records ([SchemaDirection.STORED]) and as what its readers read
 * ([readerBreaks]). Every aggregate's events have readers besides the service ([Exposure.events]): the state trace's
 * clients at least. So a structural change of an event breaks within its line, its revision raised or not: the
 * revision and its `@Upgrade` keep the service's own history readable, and a new event beside the old one keeps the
 * contract. A constraint counts for the readers alone, as no stored record is checked against one.
 *
 * What leaves the service's own records unreadable, no version allows (#8431): at the same revision, a shape its
 * class refuses to read a stored record of (a type or a range narrowed, an enum value removed, a field made required);
 * a revision lowered, since no model reads a record above its own revision; a former name removed and not retired.
 * A raised revision reads its records through its `@Upgrade`s, which the compiler requires from each earlier one.
 */
private fun Changes.compareEvent(
    path: String,
    baseline: EventManifest,
    current: EventManifest,
    exposure: Exposure,
    retired: List<String>,
    scope: String,
    same: (String, String) -> Boolean,
) {
    compareEventAliases("$path.aliases", baseline.aliases, current.aliases, retired, same)
    val schemaChanges =
        schemas.compare("$path.schema", baseline.schema, current.schema, direction = SchemaDirection.STORED)
    val readers = exposure.events.joinToString(" and ")
    val own = when {
        current.revision < baseline.revision -> {
            unreadable(
                "$path.revision",
                "revision lowered from ${baseline.revision} to ${current.revision}: its records stored at revision " +
                    "${baseline.revision} no longer load, as no model reads a record above its own revision. Keep " +
                    "the revision at ${baseline.revision} or above",
            )
            schemaChanges
        }

        current.revision > baseline.revision -> {
            additive("$path.revision", "revision raised from ${baseline.revision} to ${current.revision}")
            // The compiler requires an @Upgrade from each earlier revision: the old records still read.
            schemaChanges.map {
                if (it.kind == ChangeKind.ADDITIVE) {
                    it
                } else {
                    it.copy(
                        kind = ChangeKind.BREAKING,
                        description = "${it.description}: the service upgrades its records from revision " +
                            "${baseline.revision}, but $readers read the event at its current revision",
                    )
                }
            }
        }

        else -> schemaChanges.map {
            when (it.kind) {
                ChangeKind.ADDITIVE -> it
                ChangeKind.UNREADABLE -> it.copy(
                    description = "${it.description}: its records stored at revision ${baseline.revision} no " +
                        "longer read as written. Raise the event's @Revision, with its @Upgrade from revision " +
                        "${baseline.revision}",
                )

                ChangeKind.BREAKING -> it.copy(
                    description = "${it.description}: $readers read the event, which a new revision does not change",
                )
            }
        }
    }
    list += own
    checkEventTombstones(path, baseline, current, scope)
    // An unreadable change is the service's own; what the same change breaks for its readers is reported beside it.
    readerBreaks("$path.schema", baseline.schema, current.schema, own, exposure.events)
    if (current.revision == baseline.revision) {
        sensitiveAdded(path, baseline, current, exposure.topics)
        writeOnlyRemoved(path, baseline, current, exposure.topics)
    }
}

/** Checks [current] against any removed-field tombstones recorded for [baseline] at the same revision (#8486). */
private fun Changes.checkEventTombstones(
    path: String,
    baseline: EventManifest,
    current: EventManifest,
    scope: String,
) {
    val tombstoneBreaks = EventTombstones.check(
        path,
        baseline,
        current,
        eventTombstones["$scope.${baseline.name}"],
        schemas.baselineDefs,
        schemas.currentDefs,
        schemas.baselineSource,
        schemas.currentSource,
    )
    if (tombstoneBreaks.isEmpty()) return
    // Re-adding a tombstoned field with an incompatible shape is unreadable, not an additive optional field.
    list.removeAll { change ->
        change.kind == ChangeKind.ADDITIVE &&
            tombstoneBreaks.any { it.path == change.path || it.path.isUnder(change.path) }
    }
    list += tombstoneBreaks
}

/**
 * A `@Sensitive` value an event of a published stream holds that its baseline did not, at the same revision
 * ([SensitiveLeaves]): breaking, each by its path. The stream is written by whichever node owns the aggregate's
 * partition, and during a rolling upgrade that is a node of the baseline's code as often as of the current's: it reads
 * the newer event at the revision it knows, ignores the property it does not declare, and publishes the body as
 * stored, the value raw, since its schema marks nothing there to mask. A raised revision is the way out: a node does
 * not publish an event of a revision it does not know, it retries the entry and parks the aggregate. A stream in the
 * baseline counts as much as one in the current Manifest: the older nodes are the baseline's code.
 */
private fun Changes.sensitiveAdded(
    path: String,
    baseline: EventManifest,
    current: EventManifest,
    topics: List<String>,
) {
    if (topics.isEmpty()) return
    val added = SensitiveLeaves(schemas.currentDefs).of(current.schema) -
        SensitiveLeaves(schemas.baselineDefs).of(baseline.schema)
    added.forEach { leaf ->
        breaking(
            if (leaf.isEmpty()) "$path.schema" else "$path.schema.$leaf",
            "a @Sensitive value added to the event ${current.name} (${leaf.ifEmpty { "its body" }}) at revision " +
                "${current.revision}, which the published stream ${topics.joinToString(", ")} carries: during a " +
                "rolling upgrade a node of the older code publishes this event with the value raw, as it does not " +
                "know to mask it. Raise the event's @Revision, with its @Upgrade from revision ${baseline.revision}: " +
                "an older node does not publish an event of a revision it does not know",
        )
    }
}

/**
 * A property of an event of a published stream that its baseline marked write-only and the current one holds without
 * the mark, or that the current one adds write-only, at the same revision ([SensitiveLeaves.writeOnly]): breaking,
 * each by its path (#7711). During a rolling upgrade a node of
 * the baseline's code publishes the newer nodes' events too, and removes from each the property its schema still
 * marks write-only: their subscribers never get it, for good. A raised revision is the way out, as for a
 * `@Sensitive` value added ([sensitiveAdded]): a node does not publish an event of a revision it does not know.
 */
private fun Changes.writeOnlyRemoved(
    path: String,
    baseline: EventManifest,
    current: EventManifest,
    topics: List<String>,
) {
    if (topics.isEmpty()) return
    val before = SensitiveLeaves(schemas.baselineDefs).writeOnly(baseline.schema)
    val after = SensitiveLeaves(schemas.currentDefs).writeOnly(current.schema)
    // Write-only now and not before, added or marked (through any allOf member), to an event an older node
    // publishes: it publishes the value as the newer events hold it.
    after.filter { (place, writeOnly) -> writeOnly && before[place] != true }.keys.forEach { place ->
        val what = if (place in before) "a write-only mark added to" else "a write-only property added to"
        breaking(
            "$path.schema.$place",
            "$what the event ${current.name} ($place) at revision ${current.revision}, which " +
                "the published stream ${topics.joinToString(", ")} carries: during a rolling upgrade a node of the " +
                "older code publishes it as the newer nodes' events hold it. Raise the event's @Revision, with its " +
                "@Upgrade from revision ${baseline.revision}: an older node does not publish an event of a revision " +
                "it does not know",
        )
    }
    before.filter { (place, writeOnly) -> writeOnly && after[place] == false }.keys.forEach { place ->
        breaking(
            "$path.schema.$place",
            "a write-only mark removed from the event ${current.name} ($place) at revision ${current.revision}, which " +
                "the published stream ${topics.joinToString(", ")} carries: during a rolling upgrade a node of the " +
                "older code removes the property from this event as it publishes it, for good. Raise the event's " +
                "@Revision, with its @Upgrade from revision ${baseline.revision}: an older node does not publish an " +
                "event of a revision it does not know",
        )
    }
}

/**
 * An event renamed with its former name kept as an alias (`@Alias`). The alias keeps the service's own log readable:
 * a record stored under the former name is read as the event. It does nothing for the aggregate's readers outside the
 * service ([Exposure]), which read the event by its name, so the rename breaks them, and every aggregate has some:
 * - the published stream carries each event under its current name, a record stored under the former one too, and a
 *   subscriber on the earlier contract knows the event by the former name alone: it decodes the new one as an event
 *   of no class of its contract, and its handler of the event passes the commit over;
 * - the events query answers each event under its current name, its history included, which a client generated from
 *   the earlier contract does not know;
 * - the state trace, which every aggregate has, answers each commit's events by their names, those committed after
 *   the rename under the new one.
 */
private fun Changes.renamedEvent(path: String, baseline: EventManifest, current: EventManifest, exposure: Exposure) {
    val renamed = renamedText("event", baseline.name, current.name)
    val lost = listOfNotNull(
        STREAM_RENAMED.takeIf { exposure.topics.isNotEmpty() },
        QUERY_RENAMED.takeIf { exposure.eventsQuery },
        TRACE_RENAMED,
    )
    breaking(
        path,
        "$renamed: the alias keeps the service's own log readable, not its readers'. ${lost.joinToString(" ")} Each " +
            "consumer takes the new contract first; to rename the class alone, keep the event's name with " +
            "@Name(\"${baseline.name}\")",
    )
}

private const val STREAM_RENAMED = "The published stream carries it under the new name, which a subscriber on the " +
    "earlier contract does not know: it stops receiving the event."

private const val QUERY_RENAMED = "The events query answers it, its history included, under the new name, which a " +
    "client on the earlier contract does not know."

private const val TRACE_RENAMED = "The state trace answers each event committed from now on under the new name, " +
    "which a client on the earlier contract does not know."

private fun Changes.compareQuery(path: String, baseline: QueryManifest, current: QueryManifest) {
    compareRoutes("$path.routes", baseline.routes, current.routes)
}

/**
 * Who besides the service reads an aggregate's state and events, in the baseline or now: the clients of its state
 * read (`GET …/{id}/state`) and of its state trace (`GET …/{id}/state/trace`, each commit's events), which every
 * aggregate has, of its snapshot and events query models, and the subscribers of its published stream, which carries
 * its events and, unless it leaves it out, its state, on [topics]. So neither [state] nor [events] is ever empty.
 * [eventsQuery] is whether the events query's clients are among the readers of its [events].
 */
internal class Exposure(
    val state: List<String>,
    val events: List<String>,
    val topics: List<String>,
    val eventsQuery: Boolean,
) {
    companion object {
        fun of(aggregate: String, baseline: ContextManifest, current: ContextManifest): Exposure {
            val manifests = listOf(baseline, current)
            val queries = manifests.flatMap { context ->
                context.aggregates.filter { it.name == aggregate }.flatMap { it.queries }.map { it.model }
            }.toSet()
            val published = manifests.flatMap { context -> context.published.filter { it.aggregate == aggregate } }
            val stream = "the subscribers of its published stream".takeIf { published.isNotEmpty() }
            val stateStream = stream.takeIf { published.any { it.includeState } }
            val eventsQuery = QueryRoutes.EVENTS in queries
            return Exposure(
                state = listOfNotNull(
                    "the state read's clients",
                    "the snapshot query's clients".takeIf { QueryRoutes.SNAPSHOT in queries },
                    stateStream,
                ),
                events = listOfNotNull(
                    "the state trace's clients",
                    "the events query's clients".takeIf { eventsQuery },
                    stream,
                ),
                topics = published.map { it.topic }.distinct(),
                eventsQuery = eventsQuery,
            )
        }
    }
}

internal fun Changes.comparePublished(path: String, baseline: PublishedManifest, current: PublishedManifest) {
    if (baseline.topic != current.topic) {
        breaking("$path.topic", "topic changed from ${baseline.topic} to ${current.topic}")
    }
    if (baseline.includeState != current.includeState) {
        if (current.includeState) {
            additive("$path.includeState", "the state is now included")
        } else {
            breaking("$path.includeState", "the state is no longer included")
        }
    }
    if (baseline.revealsDisplay != current.revealsDisplay) {
        if (current.revealsDisplay) {
            additive("$path.revealsDisplay", "the DISPLAY values are now published raw")
        } else {
            breaking("$path.revealsDisplay", "the DISPLAY values are now published masked")
        }
    }
}

/** One side of a comparison. */
private enum class Side { BASELINE, CURRENT }

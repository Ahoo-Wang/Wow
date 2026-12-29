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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.codegen.ReferencedCommands
import me.ahoo.wow.manifest.tools.sameName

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
        removed = { entry, old ->
            removedCommand(entry, scope, old, removedCommandHint(old, baseline.commands, current.commands, same))
        },
    )
    compareNamed(
        "$path.events",
        baseline.events,
        current.events,
        { it.name },
        "event",
        { entry, old, new -> compareEvent(entry, baseline, current, old, new, exposure, scope, same) },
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
 * the comparison of stored records finds unreadable is breaking here. Only a raised revision has every snapshot written
 * again, so a field added, renamed or narrowed from `null` without one says what the stored snapshots keep and which
 * revision to write ([snapshotsStay], [snapshotsKeepName], [snapshotsKeepNull], #10332, #10798). Where none of these
 * names a revision but the state's fingerprint moved ([reshaped]) at an unchanged one, with snapshots enabled on both
 * sides, an additive change at the state revision warns that the stored snapshots keep the earlier shape
 * ([snapshotsKeepShape]).
 */
private fun Changes.compareState(
    path: String,
    baseline: AggregateManifest,
    current: AggregateManifest,
    exposure: Exposure
) {
    val old = baseline.snapshot.stateRevision
    val new = current.snapshot.stateRevision
    val stay = old == new && baseline.snapshot.enabled && current.snapshot.enabled
    val schemaChanges = schemas.compare(
        "$path.state",
        baseline.state.schema,
        current.state.schema,
        queryRoot = true,
        direction = SchemaDirection.STORED,
        rewriteRevision = (new + 1).takeIf { stay },
    ).map { if (it.kind == ChangeKind.UNREADABLE) it.copy(kind = ChangeKind.BREAKING) else it }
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
            when {
                it.kind != ChangeKind.BREAKING -> it
                // It names the state revision to write, for the snapshots: the change is a break at that one too.
                it.namesRewrite ->
                    it.copy(description = "${it.description}; the change stays breaking, as $readers read the state")
                else -> it.copy(
                    description = "${it.description}: $readers read the state, which a new state revision " +
                        "does not change",
                )
            }
        }
    }
    if (stay && reshaped(baseline.state, current.state) && schemaChanges.none { it.namesRewrite }) {
        additive("$path.snapshot.stateRevision", snapshotsKeepShape(new + 1))
    }
    readerBreaks("$path.state", baseline.state.schema, current.state.schema, schemaChanges, exposure.state)
}

/** Whether the state's JSON shape changed: its fingerprint moved, where both sides carry one. */
private fun reshaped(baseline: StateManifest, current: StateManifest): Boolean =
    baseline.fingerprint != null && current.fingerprint != null && baseline.fingerprint != current.fingerprint

/** The mark of a change that names the state revision to write: [BaselineGate] warns of each one it records. */
private const val REWRITE = "write @AggregateRoot(stateRevision = "

/** Whether this change names the `@AggregateRoot(stateRevision)` that rewrites stored snapshots. */
internal val ManifestChange.namesRewrite: Boolean get() = REWRITE in description

private fun rewrite(stateRevision: Int): String = "$REWRITE$stateRevision) to have them written again"

/**
 * What a state's field leaves behind when it is added without a new state revision, and is never null, required or
 * computed: for how long, what a query makes of it, and the [stateRevision] to write to have the snapshots written again.
 */
internal fun snapshotsStay(stateRevision: Int): String =
    "stored snapshots stay without it until their aggregates commit again or are loaded past the cache, and a query " +
        "takes it as null there: one by its value misses them; ${rewrite(stateRevision)}"

/**
 * What a state's field renamed with `@QueryAlias` leaves behind when the state revision stays: stored snapshots keep
 * the old name until rewritten, and admission maps the alias to the new path (#10798).
 */
internal fun snapshotsKeepName(stateRevision: Int): String =
    "stored snapshots keep the old name until their aggregates commit again or are loaded past the cache, and a " +
        "query by either name takes the field as null there: one by its value misses them; ${rewrite(stateRevision)}"

/**
 * What a state's value narrowed from `null` leaves behind when the state revision stays: nullability is no part of the
 * state fingerprint except for primitives (`Int?` to `Int`, etc.), so a load past the cache rewrites a snapshot only
 * where the state's shape changes too (#10798).
 */
internal fun snapshotsKeepNull(stateRevision: Int): String =
    "stored snapshots that hold null keep it until their aggregates commit again, or, where the state's shape changes " +
        "too, are loaded past the cache, and a query by its value misses them; ${rewrite(stateRevision)}"

/**
 * What a state's changed JSON shape leaves behind when the state revision stays and no field-level change already
 * names a revision: stored snapshots keep the earlier shape until rewritten, and snapshot queries report
 * `Wow-Freshness: behind` while any is left.
 */
internal fun snapshotsKeepShape(stateRevision: Int): String =
    "the state's JSON shape changed at state revision ${stateRevision - 1}: stored snapshots keep the earlier shape " +
        "until their aggregates commit again or are loaded past the cache, and snapshot queries answer " +
        "Wow-Freshness: behind while any is left; leave it if that will do, or ${rewrite(stateRevision)}"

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
    list += schemas.compare(
        "$path.schema",
        baseline.schema,
        current.schema,
        commandBody = true,
        scheduled = isScheduledNow(scope, current),
    )
    if (scope != null && isStored(scope, baseline)) {
        compareScheduledCommandAliases("$path.aliases", scope, baseline, current.aliases, same)
        compareScheduledCommandSchema("$path.schema", scope, baseline, current)
    }
    if (scope != null) {
        compareDerivedCommandName("$path.aliases", scope, baseline, current)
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
        !CommandRoutes.hasId(route.path) && route !in others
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
 * a revision lowered, since no model reads a record above its own revision; a former name removed and not retired. So
 * does, at the same revision, a stored name read otherwise, or a field added that an older node leaves out ([EventRead]).
 * A raised revision reads its records through its `@Upgrade`s, which the compiler requires from each earlier one.
 */
@Suppress("LongParameterList") // Event comparison needs both aggregates for events-query field sharing (#10390).
private fun Changes.compareEvent(
    path: String,
    baselineAggregate: AggregateManifest,
    currentAggregate: AggregateManifest,
    baseline: EventManifest,
    current: EventManifest,
    exposure: Exposure,
    scope: String,
    same: (String, String) -> Boolean,
) {
    compareEventAliases("$path.aliases", baseline.aliases, current.aliases, currentAggregate.retired, same)
    val event = reads(HeldBy.records(baseline.revision)).takeIf { current.revision == baseline.revision }
    val schemaChanges = schemas.compare(
        "$path.schema",
        baseline.schema,
        current.schema,
        direction = SchemaDirection.STORED,
        event = event,
        lostNames = nextLostNames,
    )
    val own = classifyEventChanges(
        path,
        baselineAggregate,
        currentAggregate,
        baseline,
        current,
        exposure,
        scope,
        schemaChanges,
    )
    list += own
    floorRaised(path, scope, baseline, current, exposure.topics)
    // An unreadable change is the service's own; what the same change breaks for its readers is reported beside it.
    readerBreaks("$path.schema", baseline.schema, current.schema, own, exposure.events)
    if (current.revision == baseline.revision) {
        sensitiveAdded(path, baseline, current, exposure.topics)
        writeOnlyRemoved(path, baseline, current, exposure.topics)
    }
}

@Suppress("LongParameterList") // Revision classification reports published-stream and events-query impact (#10390).
private fun Changes.classifyEventChanges(
    path: String,
    baselineAggregate: AggregateManifest,
    currentAggregate: AggregateManifest,
    baseline: EventManifest,
    current: EventManifest,
    exposure: Exposure,
    scope: String,
    schemaChanges: List<ManifestChange>,
): List<ManifestChange> {
    val readers = exposure.events.joinToString(" and ")
    return when {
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
            val raised = "revision raised from ${baseline.revision} to ${current.revision}"
            additive(
                "$path.revision",
                raisedText(raised, scope, current, exposure.topics) +
                    eventsQueryLostText(baselineAggregate, currentAggregate, baseline, current),
            )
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
            when (it.kind.takeUnless { _ -> it.pinned }) {
                null, ChangeKind.ADDITIVE -> it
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
}

private fun Changes.compareQuery(path: String, baseline: QueryManifest, current: QueryManifest) {
    compareRoutes("$path.routes", baseline.routes, current.routes)
}

/** One side of a comparison. */
private enum class Side { BASELINE, CURRENT }

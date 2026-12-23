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

import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.renamedText
import me.ahoo.wow.manifest.tools.schema.SensitiveLeaves

// Published-stream and event exposure compatibility helpers shared by AggregateCompatibility.

/**
 * A `@Sensitive` value an event of a published stream holds that its baseline did not, at the same revision
 * ([SensitiveLeaves]): breaking, each by its path. The stream is written by whichever node owns the aggregate's
 * partition, and during a rolling upgrade that is a node of the baseline's code as often as of the current's: it reads
 * the newer event at the revision it knows, ignores the property it does not declare, and publishes the body as
 * stored, the value raw, since its schema marks nothing there to mask. A raised revision is the way out: a node does
 * not publish an event of a revision it does not know, it retries the entry and parks the aggregate. A stream in the
 * baseline counts as much as one in the current Manifest: the older nodes are the baseline's code.
 */
internal fun Changes.sensitiveAdded(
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
 * [change], an additive one of the event [current] at its baseline's revision: breaking when it is a field added beside
 * a `@JsonUnwrapped` member ([SchemaCompatibility.UNWRAPPED_ADDED], #10399). An older node leaves a field it does not
 * know out of the state it computes, which a newer node may not go on from. Jackson tells of such a field but in an
 * object whose class has an unwrapped member and is read through its constructor, so there nobody knows that the state
 * lacks it. The schema does not say how the class is read, so one read through its setters is asked for the same.
 */
internal fun unheardField(change: ManifestChange, current: EventManifest): ManifestChange {
    if (change.description != SchemaCompatibility.UNWRAPPED_ADDED) return change
    return change.copy(
        kind = ChangeKind.BREAKING,
        description = "${change.description}, at revision ${current.revision}: during a rolling upgrade a node of the " +
            "older code computes the aggregate's state without it, and Jackson does not tell the node that it left the " +
            "field out, so nothing keeps the newer nodes from going on from that state. Raise the event's @Revision, " +
            "with an @Upgrade from revision ${current.revision} that returns the record as it is: an older node then " +
            "stops at the event",
    )
}

/**
 * A property of an event of a published stream that its baseline marked write-only and the current one holds without
 * the mark, or that the current one adds write-only, at the same revision ([SensitiveLeaves.writeOnly]): breaking,
 * each by its path (#7711). During a rolling upgrade a node of
 * the baseline's code publishes the newer nodes' events too, and removes from each the property its schema still
 * marks write-only: their subscribers never get it, for good. A raised revision is the way out, as for a
 * `@Sensitive` value added ([sensitiveAdded]): a node does not publish an event of a revision it does not know.
 */
internal fun Changes.writeOnlyRemoved(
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
internal fun Changes.renamedEvent(path: String, baseline: EventManifest, current: EventManifest, exposure: Exposure) {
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

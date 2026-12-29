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

import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.codegen.FrameworkText
import me.ahoo.wow.manifest.tools.codegen.ReferencedCommands
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventFloors
import me.ahoo.wow.manifest.tools.compat.Exposure
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.compat.ScheduledCommands
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.compat.compareAggregate
import me.ahoo.wow.manifest.tools.compat.compareContextCommand
import me.ahoo.wow.manifest.tools.compat.comparePublished
import me.ahoo.wow.manifest.tools.compat.compareServiceRoute
import me.ahoo.wow.manifest.tools.compat.compareSubscription
import me.ahoo.wow.manifest.tools.compat.removedSubscription

/** Result of comparing a baseline with a built Manifest: the [report] and the [lostNames] carried forward (#10491). */
internal data class BaselineComparison(val report: CompatibilityReport, val lostNames: LostNames)

/** Whether a difference between two Manifests keeps the contract, and whether it keeps the service's own history. */
enum class ChangeKind {
    /** Old clients, old records and old subscribers keep working: something was added or widened. */
    ADDITIVE,

    /**
     * Something a client, a peer or a subscriber outside the service relies on was removed, renamed or narrowed. The
     * service's next major version may break it ([Baseline.allowsBreaking]).
     */
    BREAKING,

    /**
     * The service's own stored history no longer reads: a record of an event the aggregate no longer reads by any name,
     * at a revision above the one it reads, or of a shape its class refuses at the revision it was written at, or an
     * aggregate's log no longer read at all. No version reads it again, so no version allows it: what the service
     * changes instead keeps the history readable (a retired name, an alias, a new revision with its upgrade, the name
     * kept). A change may break a client too, which is then a [BREAKING] change of its own beside it.
     */
    UNREADABLE,
}

/**
 * One difference between a baseline Manifest and the current one: where it is ([path], keyed by names, as
 * `contexts[shop].aggregates[cart].commands[AddItem].schema.items[].quantity`), whether it keeps the contract
 * ([kind]), and what changed. No flag records a [pinned] one, of what a stored event reads at its revision, or a
 * command that timers hold (#10338).
 */
data class ManifestChange(
    val kind: ChangeKind,
    val path: String,
    val description: String,
    val pinned: Boolean = false,
) {
    override fun toString(): String = "$kind $path: $description"
}

/**
 * The comparison of a service's Manifest with its baseline, the committed Manifest of its contract. A breaking or an
 * unreadable change fails the gate ([failed]); a change that breaks the contract on purpose, for a new major version,
 * is recorded as the new baseline instead, and one that leaves history unreadable only when the person recording it
 * gives that history up.
 */
data class CompatibilityReport(val changes: List<ManifestChange>) {
    /** What leaves the service's own stored history unreadable: no version allows it. */
    val unreadable: List<ManifestChange> get() = changes.filter { it.kind == ChangeKind.UNREADABLE }

    /** What breaks a client, a peer or a subscriber: the service's next major version may. */
    val breaking: List<ManifestChange> get() = changes.filter { it.kind == ChangeKind.BREAKING }

    val additive: List<ManifestChange> get() = changes.filter { it.kind == ChangeKind.ADDITIVE }

    /** Whether the gate fails: a breaking or an unreadable change. */
    val failed: Boolean get() = unreadable.isNotEmpty() || breaking.isNotEmpty()

    /** The report as text: a summary line, then each change on its own line, the unreadable and breaking ones first. */
    fun render(): String = buildString {
        append(
            "Manifest against its baseline: ${unreadable.size} unreadable, ${breaking.size} breaking, " +
                "${additive.size} additive\n",
        )
        (unreadable + breaking + additive).forEach { append(it).append('\n') }
    }
}

/**
 * Compares two Manifests and classifies every difference of the wire contract as [ChangeKind.ADDITIVE] or
 * [ChangeKind.BREAKING], and every one that leaves the service's own stored history unreadable as
 * [ChangeKind.UNREADABLE], which no version allows (#8431). Entries are matched by name: a removed context, aggregate,
 * command, event, route, lifecycle command, job command, query model, subscription, published stream or error code is
 * breaking, an added one additive. A context or an aggregate removed also leaves its stored history unread: its name,
 * which has no alias, is the storage key of its log and snapshots, so one renamed loads each existing aggregate as
 * empty. A context's own commands ([ContextManifest.commands], those of its schedule jobs) are compared
 * as an aggregate's are. A command or an event renamed with its former name in its `aliases` keeps matching, so the
 * rest of it is compared:
 *
 * - A command's rename is additive: a sender on the earlier contract sends the former name, which the service reads
 *   as the command, and the receipt it asked for names the command as it was sent. The routes the old name gave are
 *   reported removed, since a route follows the name.
 * - An event's rename breaks its readers outside the service, whom every aggregate has: the state trace's clients,
 *   the events query's and the published stream's subscribers all meet the event under its new name, which a reader on
 *   the earlier contract does not know. The alias keeps only the service's own log readable.
 *
 * - An event removed and listed in the aggregate's `retired` events (`@AggregateRoot(retiredEvents)`) is
 *   retired, which is additive, when each of its stored names (its name and aliases) is retired; one removed without
 *   that leaves its history unreadable. So does an event's alias removed and not retired, and a name no longer
 *   retired; one newly retired is additive.
 *
 * - Schemas follow [SchemaCompatibility]: a removed field, a narrowed type, a newly required field or a removed enum
 *   value break; an optional field or an enum value added does not, but for one added to a command's body, or to a
 *   value type it reaches, whose schema admits no `null`: the node that admits the command writes its default, which
 *   a node of the release before refuses during a rollout (#7534). A state and an event are outputs as well
 *   ([SchemaDirection.OUTPUT]): their readers (the state read's and the state trace's clients, the query models',
 *   the published stream's subscribers) read what the service writes now, so a field made optional or nullable, a
 *   type widened or an enum value added breaks, whatever the revision, which only rebuilds or upgrades the service's
 *   own records. The state schema is the snapshot query's fields,
 *   so the same rules hold for it. A field renamed with its old path in `x-wow-alias` (`@QueryAlias`) breaks as one
 *   removed does: the stored and published JSON carries the new name, and unless `@AggregateRoot(stateRevision)` is
 *   raised stored snapshots keep the old name until rewritten, so queries by either name miss them.
 * - A revision covers only the service's own storage, never a contract others read, and every aggregate's state and
 *   events have readers besides the service. A state schema that breaks breaks the state read's clients
 *   (`GET …/{id}/state`), the snapshot query's (its `state.*` fields) and the subscribers of the aggregate's published
 *   stream when it carries the state, whatever the state revision: raising it (`@AggregateRoot(stateRevision)`) only
 *   rebuilds the stored snapshots from the log. Likewise an event schema that breaks breaks the state trace's clients
 *   (`GET …/{id}/state/trace`), the events query's and the published stream's subscribers, which read events at their
 *   current revision: raising the revision (with an `@Upgrade` from each earlier one) only reads the service's own old
 *   records. So no revision turns a breaking change additive. A lowered revision leaves the records stored at the
 *   higher one unreadable, and so does an event's shape at the same revision that its class refuses a stored record
 *   of (a type or a range narrowed, an enum value removed, a field made required): no version reads them again. Wow's
 *   JSON leaves out a name a class does not have, without a word, so what an event reads is fixed at its revision too
 *   (`EventRead`, #10338): a field removed or an object closed is unreadable, but for one its class gives up or renames
 *   whole, and so is a field added that a node of the release before would leave out unknown. A state's shape never leaves anything unreadable: a snapshot that no longer reads is
 *   dropped and the state replayed from the log.
 * - A service route ([ServiceRouteManifest]) is matched by its name: removing it, or changing its method or path,
 *   breaks. The paths are compared with their variables unnamed, and a path variable is matched by its position in the
 *   path: one renamed there breaks, since a caller that fills the path by name and the OpenAPI document use its name,
 *   and variables that trade places break (a caller that fills the path by position means another thing). Any other
 *   parameter is matched by where it is read from and its name (`query:limit`). A parameter removed or made required
 *   breaks, and so does a required one added; one moved between the path and the query is one removed and one added; a
 *   parameter's schema and the route's request are inputs and its response an output ([SchemaDirection]); a route that
 *   no longer takes or answers a body, or newly does, breaks. Its refusal codes and its `deprecated` flag are
 *   documentation for a client, so changing either is additive.
 * - Command creation that accepts more (`NONE` or `REQUIRED` to `ALLOWED`) is additive, any other change breaking; a
 *   produced event removed breaks a client waiting for it. A decided command made `mounted`, or back, breaks, and a
 *   target removed from a mounted command's `transformsTo` breaks (compared by wire name through [ReferencedCommands],
 *   like `derives`); changing `system` breaks (already decided by the reserved name prefix on generated Manifests).
 * - A command made internal (`@InternalCommand`) breaks: the public port no longer serves its routes, which its public
 *   clients send. One made public again is additive: the internal port, and the services that call it, keep its
 *   routes either way.
 * - Changing an aggregate's id source (`@AggregateRoot(idSource)`) either way breaks: a route by no id, the caller's own
 *   aggregate's for one whose id is its owner's, means another aggregate, and the ids its clients send or keep change
 *   meaning. The routes by no id the change adds or removes are part of it, reported once with it; any other route
 *   follows the rules above.
 * - An aggregate's access attribute (`@Access`) removed or renamed breaks the access policies and the stored records
 *   that name it, and so does one whose type changes or that changes between one value and several; one added is
 *   additive.
 * - Disabling snapshots, changing the ownership, a published stream's topic, or dropping its state breaks; so does a
 *   subscription changing its kind, function or source stream, no longer deriving a command, an `@OnRejected` /
 *   `@OnCommitted` handler no longer taking a command's receipts, or a schedule job removed, renamed or changing its
 *   `job.scope` (`SYSTEM` / `TENANT` / `SHARDED`, whose stored job instances belong to the old scope and which nodes of
 *   two releases run under different scopes during a rolling upgrade, #9035); a removed `@OnCommitted` handler is a
 *   removed subscription, and an added one additive. A subscription's `source.events` and a shared-subscription member
 *   handler's `events` are additive both ways: they filter the stream whose checkpoint the subscription already holds,
 *   while `derives` and `calls` guard the commands sent. The commands a subscription refers to (`derives`, `calls`,
 *   `rejected`, `committed`) and a mounted command's `transformsTo` are compared by their names on the wire, not by
 *   their classes ([ReferencedCommands]): a class moved
 *   under the same name is no change, a name changed is one removed and one added, and a recorded name a command of
 *   the service, or of a peer whose contract is on the build's class path, keeps as an alias is that command; a
 *   recorded class reference is compared under the name those contracts give it. Of a context whose contract is not
 *   there the gate cannot tell a rename from a removal, which the description says.
 * - A context error's `retry` advice narrowed or removed (`SAME_REQUEST` or `NEW_REQUEST` to `NONE`, or `NEW_REQUEST`
 *   to `SAME_REQUEST`) breaks clients following the earlier contract; widening it (`NONE` to retryable, or
 *   `SAME_REQUEST` to `NEW_REQUEST`) or changing `retryAfter` with the same retry advice is additive (#9035). Top-level
 *   framework `wow.*` errors' `retry` and `retryAfter` are left to [FrameworkText] (#9045) so framework wording/advice
 *   updates do not break service baselines.
 * - A marker of `requires` added breaks, on the Manifest, on a context or on an aggregate, a new context's or
 *   aggregate's included: a reader that does not understand it refuses the whole Manifest. One removed is additive.
 * - Descriptions, query indexes, retry budgets, start positions, schedule job rule defaults (`job.cron`,
 *   `job.timeZone`, `job.misfire`, overridable by host configuration), and internal read metadata
 *   (`source.eventSchemas`, `source.nullableState`) are not wire contract and are not compared. Nor is the state
 *   fingerprint (of its JSON's shape) wire contract, but one that moves at an unchanged `stateRevision` with snapshots
 *   enabled, where no field-level change already names a revision, is an additive notice: snapshots not written again
 *   keep the earlier shape, and snapshot queries answer `Wow-Freshness: behind` while any is left.
 *   An aggregate's, a subscription's or a shared handler's `schedules` are not compared
 *   as wire contract either, but every command the baseline schedules has its body persisted by pending timers, so
 *   removing it, dropping one of its aliases, or narrowing its stored body schema is [ChangeKind.UNREADABLE] (#8482),
 *   and so is a field its body lost back at a shape the stored value does not read as (#8837). What its class reads is
 *   fixed as an event's is, for good, since a command has no revision: a stored name that it neither reads as before nor
 *   gives up or renames whole is unreadable too (`EventRead`, #10338); a field added to a command the current build
 *   schedules warns that an earlier node leaves it out until the rollout finishes (#10339). A command that leaves
 *   `schedules` keeps an entry in the baseline (`storedCommands`) for the timers stored while it was scheduled, and the
 *   same holds of it from then on (#8943, #10491).
 */
object ManifestCompatibility {
    /**
     * The changes from [baseline] to [current]. [peers] are the peer contracts on the build's class path, read for
     * the commands a subscription refers to alone ([ReferencedCommands]): what a peer's contract itself changed is
     * its own gate's to compare.
     */
    fun compare(baseline: Manifest, current: Manifest, peers: List<Manifest> = emptyList()): CompatibilityReport =
        compare(baseline, current, peers, "baseline", "current")

    internal fun compare(
        baseline: Manifest,
        current: Manifest,
        peers: List<Manifest>,
        baselineSource: String,
        currentSource: String,
        lostNames: LostNames = LostNames.EMPTY,
        storedCommands: Set<String> = emptySet(),
        schemas: Boolean = true,
        floors: EventFloors? = null,
        untold: Boolean = false,
    ): CompatibilityReport = compareForBaseline(
        baseline,
        current,
        peers,
        baselineSource,
        currentSource,
        lostNames,
        storedCommands,
        schemas,
        floors,
        untold,
    ).report

    @Suppress("LongParameterList") // Both sides, peer contracts, baseline state, and comparison options.
    internal fun compareForBaseline(
        baseline: Manifest,
        current: Manifest,
        peers: List<Manifest>,
        baselineSource: String,
        currentSource: String,
        lostNames: LostNames = LostNames.EMPTY,
        storedCommands: Set<String> = emptySet(),
        schemas: Boolean = true,
        floors: EventFloors? = null,
        untold: Boolean = false,
    ): BaselineComparison {
        // Without [schemas], each side's `$defs` schemas compare as the empty schema; references are named as ever.
        fun compared(defs: Map<String, Any?>) = if (schemas) defs else defs.mapValues { emptyMap<String, Any?>() }
        val changes = Changes(
            SchemaCompatibility(compared(baseline.defs), compared(current.defs), baselineSource, currentSource),
            ReferencedCommands(baseline, current, peers),
            ScheduledCommands(baseline, peers),
            ScheduledCommands(current, peers),
            lostNames,
            storedCommands,
            floors,
            untold,
            compareSchemas = schemas,
        )
        changes.compareManifest(baseline, current)
        if (schemas) {
            changes.list += LostNames.unmatchedRefusals(
                baseline,
                lostNames,
                changes.nextLostNames.usedClasses,
                changes.nextLostNames.usedSubtypes,
            )
        }
        return BaselineComparison(CompatibilityReport(changes.list), changes.nextLostNames.build())
    }
}

internal class Changes(
    val schemas: SchemaCompatibility,
    val commands: ReferencedCommands,
    val scheduled: ScheduledCommands,
    val scheduledNow: ScheduledCommands,
    val lostNames: LostNames = LostNames.EMPTY,
    val storedCommands: Set<String> = emptySet(),
    /** The earliest revisions typed consumers read of the events, as the gate reads them; null judges none (#7644). */
    val floors: EventFloors? = null,
    /** Whether the baseline does not say how a class is read (`EventRead.untold`). */
    val untold: Boolean = false,
    /** Whether `$defs` schemas are compared (false across uncompared schema generator revisions). */
    val compareSchemas: Boolean = true,
) {
    val list = mutableListOf<ManifestChange>()

    /** Unnamed lost names carried forward or newly collected during this comparison (#10491). */
    val nextLostNames = LostNames.Collector()

    fun breaking(path: String, description: String) {
        list += ManifestChange(ChangeKind.BREAKING, path, description)
    }

    fun additive(path: String, description: String) {
        list += ManifestChange(ChangeKind.ADDITIVE, path, description)
    }

    fun unreadable(path: String, description: String) {
        list += ManifestChange(ChangeKind.UNREADABLE, path, description)
    }

    fun compareManifest(baseline: Manifest, current: Manifest) {
        if (baseline.format != current.format) {
            breaking("format", "the Manifest format changed from ${baseline.format} to ${current.format}")
        }
        val baselineService = baseline.service?.name
        val currentService = current.service?.name
        if (baselineService != null && currentService != null && baselineService != currentService) {
            breaking("service", "the service was renamed from $baselineService to $currentService")
        }
        compareRequires("requires", baseline.requires, current.requires)
        compareErrors("errors", baseline.errors, current.errors, compareRetry = false)
        compareNamed(
            "contexts",
            baseline.contexts,
            current.contexts,
            { it.name },
            "context",
            ::compareContext,
            added = { path, context ->
                additive(path, "context added")
                compareRequires("$path.requires", emptyList(), context.requires)
                context.aggregates.forEach { aggregate ->
                    compareRequires("$path.aggregates[${aggregate.name}].requires", emptyList(), aggregate.requires)
                }
            },
            removed = ::removedContext,
        )
    }

    /**
     * A context removed: its clients' break, and its aggregates' stored history no longer read, which no version
     * allows (#8431). Its name has no alias and is the storage key of its aggregates' logs, so a rename is a removal.
     */
    private fun removedContext(path: String, context: ContextManifest) {
        breaking(path, "context removed")
        if (context.aggregates.isEmpty()) return
        unreadable(
            path,
            "context removed: the stored history of its aggregates ${context.aggregates.joinToString { it.name }} is " +
                "no longer read. A context's name has no alias: it is the storage key of its aggregates' logs and " +
                "snapshots, so a context renamed loads each existing aggregate as empty, with no error, and its next " +
                "creation command creates it anew. To rename the code, keep the context's name with " +
                "@BoundedContext(name = \"${context.name}\")",
        )
    }

    /**
     * An aggregate removed: its clients' break, and its stored history no longer read, which no version allows
     * (#8431). Its name has no alias and is the storage key of its log, so a rename is a removal.
     */
    private fun removedAggregate(path: String, aggregate: AggregateManifest) {
        breaking(path, "aggregate removed")
        unreadable(
            path,
            "aggregate removed: its stored history is no longer read. An aggregate's name has no alias: it is the " +
                "storage key of its log and snapshots, so an aggregate renamed loads each existing one as empty, with " +
                "no error, and its next creation command creates it anew. To rename the class, keep the aggregate's " +
                "name with @Name(\"${aggregate.name}\")",
        )
    }

    /**
     * The markers of `requires` at [path]: one added breaks, since a reader that does not understand it refuses the
     * whole Manifest (a new context's or aggregate's too, against none); one removed is additive.
     */
    fun compareRequires(path: String, baseline: List<String>, current: List<String>) {
        (current - baseline.toSet()).distinct().forEach {
            breaking(path, "marker $it added, which a reader of the recorded Manifest refuses the whole Manifest for")
        }
        (baseline - current.toSet()).distinct().forEach { additive(path, "marker $it removed") }
    }

    /**
     * Matches [baseline] and [current] entries by [name] (and by the former names [aliases] gives a current entry),
     * reporting the removed ones as breaking and the added ones as additive, and [compare]s each matched pair. An entry
     * matched by a former name is reported by [renamed], at the baseline's path with its old and its new form: additive
     * unless the caller says whom the rename breaks.
     */
    fun <T> compareNamed(
        path: String,
        baseline: List<T>,
        current: List<T>,
        name: (T) -> String,
        noun: String,
        compare: (String, T, T) -> Unit,
        aliases: (T) -> List<String> = { emptyList() },
        same: (String, String) -> Boolean = ::sameName,
        renamed: (String, T, T) -> Unit = { entryPath, old, new ->
            additive(entryPath, renamedText(noun, name(old), name(new)))
        },
        added: (String, T) -> Unit = { entryPath, _ -> additive(entryPath, "$noun added") },
        removed: (String, T) -> Unit = { entryPath, _ -> breaking(entryPath, "$noun removed") },
    ) {
        val matched = mutableSetOf<String>()
        baseline.forEach { old ->
            val oldName = name(old)
            val byName = current.firstOrNull { name(it) == oldName }
            // An alias by the full name (`shop.cart.AddItem`) keeps the simple one, as AliasCheck and the kernel take it.
            val aliased = byName ?: current.firstOrNull { entry -> aliases(entry).any { same(oldName, it) } }
            val entryPath = "$path[$oldName]"
            when {
                byName != null -> compare(entryPath, old, byName)
                aliased != null -> {
                    renamed(entryPath, old, aliased)
                    compare("$path[${name(aliased)}]", old, aliased)
                }

                else -> removed(entryPath, old)
            }
            matched += name(aliased ?: return@forEach)
        }
        current.filter { name(it) !in matched }.forEach { added("$path[${name(it)}]", it) }
    }

    /**
     * A command's or an event's former names: one removed breaks and one added is additive, while one rewritten between
     * its simple and its full name ([sameName]) is the same name, and no change (#6843).
     */
    fun compareAliases(
        path: String,
        baseline: List<String>,
        current: List<String>,
        same: (String, String) -> Boolean = ::sameName,
    ) {
        baseline.filter { old -> current.none { same(old, it) } }.forEach { breaking(path, "alias $it removed") }
        current.filter { new -> baseline.none { same(new, it) } }.forEach { additive(path, "alias $it added") }
    }

    /** Values of a set-like list: a removed one breaks, an added one is additive. */
    fun compareValues(path: String, baseline: Collection<String>, current: Collection<String>, noun: String) {
        (baseline - current.toSet()).forEach { breaking(path, "$noun $it removed") }
        (current - baseline.toSet()).forEach { additive(path, "$noun $it added") }
    }

    fun compareErrors(
        path: String,
        baseline: List<ErrorManifest>,
        current: List<ErrorManifest>,
        compareRetry: Boolean,
    ) {
        compareNamed(path, baseline, current, { it.code }, "error code", { entry, old, new ->
            if (old.status != new.status) breaking(entry, "status changed from ${old.status} to ${new.status}")
            if (compareRetry) compareErrorRetry(entry, old, new)
        })
    }

    private fun compareErrorRetry(entry: String, old: ErrorManifest, new: ErrorManifest) {
        if (old.retry != new.retry) {
            val widened = old.retry == RetryAdvice.NONE ||
                (old.retry == RetryAdvice.SAME_REQUEST && new.retry == RetryAdvice.NEW_REQUEST)
            val detail = new.retryAfter?.let { " (retry-after ${it}s)" }.orEmpty()
            val text = "retry advice changed from ${old.retry} to ${new.retry}$detail"
            if (widened) additive("$entry.retry", text) else breaking("$entry.retry", text)
        } else if (old.retryAfter != new.retryAfter) {
            additive("$entry.retryAfter", "retry-after changed from ${old.retryAfter}s to ${new.retryAfter}s")
        }
    }

    fun compareRoutes(path: String, baseline: List<RouteManifest>, current: List<RouteManifest>) {
        compareValues(path, baseline.map(::route), current.map(::route), "route")
    }

    fun route(route: RouteManifest): String = "${route.method} ${route.path}"

    fun compareContext(path: String, baseline: ContextManifest, current: ContextManifest) {
        compareRequires("$path.requires", baseline.requires, current.requires)
        compareNamed(
            "$path.aggregates",
            baseline.aggregates,
            current.aggregates,
            { it.name },
            "aggregate",
            { entry, old, new ->
                compareRequires("$entry.requires", old.requires, new.requires)
                val exposure = Exposure.of(old.name, baseline, current)
                compareAggregate(entry, old, new, exposure, "${baseline.name}.${old.name}")
            },
            added = { entry, aggregate ->
                additive(entry, "aggregate added")
                compareRequires("$entry.requires", emptyList(), aggregate.requires)
            },
            removed = ::removedAggregate,
        )
        compareNamed(
            "$path.subscriptions",
            baseline.subscriptions,
            current.subscriptions,
            { it.name },
            "subscription",
            this::compareSubscription,
        ) { entryPath, old -> removedSubscription(entryPath, old, baseline.subscriptions, current.subscriptions) }
        compareNamed(
            "$path.published",
            baseline.published,
            current.published,
            { it.aggregate },
            "published stream",
            this::comparePublished,
        )
        compareErrors("$path.errors", baseline.errors, current.errors, compareRetry = true)
        // Its own commands, those of its schedule jobs, are sent by clients as an aggregate's are; a system
        // command has no alias.
        compareNamed(
            "$path.commands",
            baseline.commands,
            current.commands,
            { it.name },
            "command",
            this::compareContextCommand,
        )
        compareNamed(
            "$path.routes",
            baseline.routes,
            current.routes,
            { it.name },
            "service route",
            { entry, old, new -> compareServiceRoute(entry, old, new) },
        )
    }
}

/**
 * Whether two names of a type within an aggregate, its name or an alias, are the same: equal, or one the full name the
 * other is the simple name of (`shop.cart.AddItem`, `AddItem`), as AliasCheck and the kernel take an alias.
 */
internal fun sameName(left: String, right: String): Boolean =
    left == right || left.endsWith(".$right") || right.endsWith(".$left")

/** What a rename that keeps the former name as an alias is reported as: `command renamed to PutItem, which keeps …`. */
internal fun renamedText(noun: String, old: String, new: String): String =
    "$noun renamed to $new, which keeps $old as an alias"

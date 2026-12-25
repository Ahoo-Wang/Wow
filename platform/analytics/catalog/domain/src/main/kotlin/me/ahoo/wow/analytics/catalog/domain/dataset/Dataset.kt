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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRefused
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevised
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.DropDatasetViews
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RefuseDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.schedule.ScheduleRule

/**
 * A wide table over the catalog's sources (-2), named as its queries read it,
 * `<context>.<name>`: an analyst drafts and revises its definition, which the catalog checks against its sources
 * as they are each time ([DatasetBinder]), and publishes it, each version compiled into its own view
 * ([DatasetCompiler]) which the publication creates in the warehouse; queries read the current version until the
 * dataset is switched back to another or retired, whose views are dropped once the retention ends.
 */
@AggregateRoot(lifecycle = [], ownership = Ownership.TENANT)
@Description("A wide table over the catalog's sources: its definition, its versions and where each is published")
class Dataset(private val state: DatasetState) {
    @OnCommand
    suspend fun onDraft(
        command: Command<DraftDataset>,
        sources: DatasetSources,
        known: KnownAggregates
    ): DatasetDrafted {
        val body = command.body
        listOf(body.context, body.name).firstOrNull { !NAME.matches(it) }?.let {
            reject(SourceRejections.INVALID, "$it is not a dataset name: a letter, then letters, digits, _ and -.")
        }
        val id = AnalyticsCatalogContext.datasetIdOf(body.context, body.name)
        if (command.ref.id != id) {
            reject(
                SourceRejections.INVALID,
                "The dataset ${body.name} of ${body.context} is $id, not ${command.ref.id}."
            )
        }
        if (AggregateType(body.context, body.name) in OWN_AGGREGATES || known.taken(body.context, body.name)) {
            reject(
                DatasetRejections.NAME_TAKEN,
                "${body.name} is an aggregate of ${body.context}: a dataset takes a name no aggregate has.",
            )
        }
        rejectUnbound(body.definition, sources)
        return DatasetDrafted(body.context, body.name, body.definition, sourcesOf(body.definition), body.title)
    }

    /**
     * Replaces the definition and title, checked as a draft's are. A dataset that needs revision says, from then on,
     * what is wrong with the revised definition rather than with the one it replaced: none of it once the revision
     * compiles, which a publication then serves.
     */
    @OnCommand(produces = [DatasetRevised::class, DatasetNeedsRevision::class])
    suspend fun onRevise(command: ReviseDataset, sources: DatasetSources, policy: DatasetPolicy): Decision {
        if (command.definition == state.definition && command.title == state.title) {
            return Decision.NoOp
        }
        rejectUnbound(command.definition, sources)
        val revised = DatasetRevised(command.definition, sourcesOf(command.definition), command.title)
        if (state.status != DatasetStatus.NEEDS_REVISION) return Decision.events(revised)
        val problems = when (val compiled = compiled(command.definition, sources, policy)) {
            is DatasetCompilation.Invalid -> compiled.problems
            is DatasetCompilation.Compiled -> emptyList()
        }
        if (problems == state.problems) return Decision.events(revised)
        return Decision.events(revised, DatasetNeedsRevision(problems, state.stillServing))
    }

    // Decision: a publication or a request for its approval, two kinds of event.
    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    @OnCommand(
        produces = [
            DatasetPublished::class, DatasetPublicationRequested::class, DatasetDistributionConfigured::class,
        ],
        schedules = [DropDatasetViews::class]
    )
    suspend fun onPublish(
        command: PublishDataset,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
        scope: DecideScope,
    ): Decision {
        val definition = checkNotNull(state.definition)
        val artifact = when (val compiled = compiled(definition, sources, policy)) {
            is DatasetCompilation.Invalid ->
                return Decision.reject(DatasetRejections.DEFINITION_INVALID, compiled.problems.joinToString(" "))
            is DatasetCompilation.Compiled -> compiled.artifact
        }
        val published = state.published()
        if (state.status == DatasetStatus.PUBLISHED && published?.definition == definition &&
            same(published.artifact, artifact)
        ) {
            return eventsOf(pinsHeld(published, sources, policy))
        }
        val reasons = artifact.approvals + listOfNotNull(EVERY_PUBLICATION.takeIf { policy.approvePublications })
        if (reasons.isNotEmpty()) return requested(artifact, definition, reasons, warehouse)
        return served(published(artifact, definition, warehouse, scope), sources, policy)
    }

    /** Requests approval for [definition] and [reasons], refusing [artifact] first if a key is invalid. */
    private suspend fun requested(
        artifact: DatasetArtifact,
        definition: DatasetDefinition,
        reasons: List<String>,
        warehouse: DatasetWarehouse,
    ): Decision {
        DatasetKeys.requireDescribedKeys(artifact, warehouse)
        if (state.requested == definition && state.requestReasons == reasons) return Decision.NoOp
        return Decision.events(DatasetPublicationRequested(definition, reasons))
    }

    /**
     * Publishes the requested definition as it compiles against the sources now, for the reasons the request gave: one
     * it did not give (a value it reads marked sensitive since, or at another level) is refused, as the request says
     * nothing of it. Publishing again, or switching back again, requests it with the reasons it has by then.
     */
    // Decision: the publication, and the pins it moves.
    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    @OnCommand(
        produces = [DatasetPublished::class, DatasetDistributionConfigured::class],
        schedules = [DropDatasetViews::class],
    )
    suspend fun onApprovePublication(
        command: ApproveDatasetPublication,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
        scope: DecideScope,
    ): Decision {
        val requested = state.requested ?: reject(
            DatasetRejections.NOT_REQUESTED,
            "No publication of ${state.context}.${state.name} awaits an approver.",
        )
        return when (val compiled = compiled(requested, sources, policy)) {
            is DatasetCompilation.Invalid ->
                reject(DatasetRejections.DEFINITION_INVALID, compiled.problems.joinToString(" "))

            is DatasetCompilation.Compiled -> {
                val unseen = compiled.artifact.approvals - state.requestReasons.toSet()
                if (unseen.isNotEmpty()) {
                    val again = if (requested == state.definition) "Publish it" else "Switch the dataset back to it"
                    reject(
                        DatasetRejections.NOT_REQUESTED,
                        "The publication of ${state.context}.${state.name} was requested without a reason it takes an " +
                            "approver for now: ${unseen.joinToString(" ")} $again again, as an editor, to request it for that.",
                    )
                }
                served(published(compiled.artifact, requested, warehouse, scope), sources, policy)
            }
        }
    }

    @OnCommand
    fun onRefusePublication(command: RefuseDatasetPublication): DatasetPublicationRefused {
        if (state.requested == null) {
            reject(
                DatasetRejections.NOT_REQUESTED,
                "No publication of ${state.context}.${state.name} awaits an approver.",
            )
        }
        if (command.reason.isBlank()) reject(SourceRejections.INVALID, "A refusal says why.")
        return DatasetPublicationRefused(command.reason)
    }

    /**
     * Updates the dataset's distribution policy (targets, channels, app overrides) without touching or recompiling
     * warehouse views. Every referenced channel/override version must be an already-compiled version, and
     * one a channel or an application is newly pinned to must be served as a publication of it would be today ([requireHeld]).
     */
    @OnCommand
    suspend fun onConfigureDistribution(
        command: ConfigureDatasetDistribution,
        sources: DatasetSources,
        policy: DatasetPolicy,
    ): DatasetDistributionConfigured? {
        val distribution = command.distribution
        validateDistribution(distribution)
        if (distribution == state.distribution) return null
        val held = state.distribution
        val pinned = (distribution.channels.entries - held.channels.entries) +
            (distribution.appOverrides.entries - held.appOverrides.entries)
        pinned.map { it.value }.distinct().forEach { requireHeld(it, sources, policy) }
        return DatasetDistributionConfigured(distribution)
    }

    /**
     * Points [PromoteDatasetChannel.channel] to compiled [PromoteDatasetChannel.version] without recompiling
     * warehouse views, enabling zero-conflict canary rollout and instant rollback. The version must be served as a
     * publication of it would be today ([requireHeld]).
     */
    @OnCommand
    suspend fun onPromoteChannel(
        command: PromoteDatasetChannel,
        sources: DatasetSources,
        policy: DatasetPolicy,
    ): DatasetChannelPromoted? {
        if (!NAME.matches(command.channel)) {
            reject(
                SourceRejections.INVALID,
                "${command.channel} is not a channel name: a letter, then letters, digits, _ and -.",
            )
        }
        if (state.status == DatasetStatus.DRAFT || state.versions.isEmpty()) {
            reject(
                DatasetRejections.NOT_PUBLISHED,
                "${state.context}.${state.name} was never published: there is no version to promote.",
            )
        }
        if (state.status == DatasetStatus.RETIRED) {
            reject(
                DatasetRejections.NOT_PUBLISHED,
                "${state.context}.${state.name} is retired: publish it again before promoting a channel.",
            )
        }
        requireCompiledVersion(command.version)
        val previous = state.distribution.channels[command.channel]
        if (previous == command.version) return null
        requireHeld(command.version, sources, policy)
        return DatasetChannelPromoted(command.channel, command.version, previous)
    }

    private fun validateDistribution(distribution: DatasetDistribution) {
        val targets = distribution.targets
        if (targets.apps.any { it.isBlank() } ||
            targets.contexts.any { it.isBlank() } ||
            targets.tags.any { it.isBlank() }
        ) {
            reject(
                SourceRejections.INVALID,
                "Distribution targets (apps, contexts, tags) must not contain blank values.",
            )
        }
        distribution.channels.forEach { (channel, version) ->
            if (!NAME.matches(channel)) {
                reject(
                    SourceRejections.INVALID,
                    "$channel is not a channel name: a letter, then letters, digits, _ and -.",
                )
            }
            requireCompiledVersion(version)
        }
        distribution.appOverrides.forEach { (app, version) ->
            if (app.isBlank()) {
                reject(SourceRejections.INVALID, "Distribution appOverrides must not contain a blank app name.")
            }
            requireCompiledVersion(version)
        }
    }

    private fun requireCompiledVersion(version: Int) {
        if (state.version(version) == null) {
            reject(
                SourceRejections.INVALID,
                "Version $version of ${state.context}.${state.name} was never published.",
            )
        }
    }

    /**
     * Rejects serving [version], another one than the current, when it would give a value or a row that a publication
     * of its definition would not give today ([DatasetExposure]): a channel or an override serves a version as a
     * rollback to it would.
     */
    private suspend fun requireHeld(version: Int, sources: DatasetSources, policy: DatasetPolicy) {
        if (version == state.current) return
        val pinned = checkNotNull(state.version(version))
        val compiled = compiled(pinned.definition, sources, policy, pinned.artifact.title)
        val problems = DatasetExposure.unpinnable(pinned.artifact, compiled)
        if (problems.isNotEmpty()) {
            reject(
                DatasetRejections.DEFINITION_INVALID,
                "Version $version of ${state.context}.${state.name} would not be published as it is today: " +
                    problems.joinToString(" "),
            )
        }
    }

    /** [published] decided, with the pins it moves ([pinsHeld]). */
    private suspend fun served(published: DatasetPublished, sources: DatasetSources, policy: DatasetPolicy): Decision =
        eventsOf(published, pinsHeld(DatasetVersion(published.artifact, published.definition), sources, policy))

    private fun eventsOf(vararg events: Any?): Decision {
        val decided = events.filterNotNull()
        return if (decided.isEmpty()) Decision.NoOp else Decision.events(*decided.toTypedArray())
    }

    /**
     * The distribution once no channel and no override gives a version that its sources protect more today, or hold in
     * other types ([DatasetExposure]): each such pin gives [serving] instead, the version the dataset serves from
     * now on. Null when that changes nothing, and while the dataset serves none: its pins are held once it serves one.
     * A version whose definition does not compile for now (its source under review, its table gone) stays, as the
     * current one goes on serving then ([DatasetExposure.exposed]).
     */
    private suspend fun pinsHeld(
        serving: DatasetVersion?,
        sources: DatasetSources,
        policy: DatasetPolicy,
    ): DatasetDistributionConfigured? {
        val served = serving?.artifact?.version ?: return null
        val distribution = state.distribution
        val exposed = (pinnedVersions(distribution) - served).mapNotNull { state.version(it) }.filter { pinned ->
            val compiled = compiled(pinned.definition, sources, policy, pinned.artifact.title)
            DatasetExposure.exposed(pinned.artifact, compiled)
        }.mapTo(HashSet()) { it.artifact.version }
        if (exposed.isEmpty()) return null
        fun held(pins: Map<String, Int>) = pins.mapValues { if (it.value in exposed) served else it.value }
        return DatasetDistributionConfigured(
            distribution.copy(channels = held(distribution.channels), appOverrides = held(distribution.appOverrides)),
        )
    }

    /**
     * Compiles the published definition again after a source changed. The same compilation changes nothing (or clears a
     * revision it needed). Another one is published as the next version only when its contract holds: the view gives the
     * same columns, by name and type, as the published one, from source columns of the types they had, and it takes no
     * new approval, so only its masking or its rendering differs. Anything else marks the dataset as needing revision;
     * the published version goes on serving while its view still gives the columns it was published with and its sources
     * neither protect more nor hold another type ([DatasetExposure.exposed]), and is refused otherwise. The versions its
     * channels and overrides give are held to their sources too ([pinsHeld]).
     */
    // Decision: a publication, a revision needed or one cleared, and the pins that changes, four kinds of event.
    @Suppress("UnusedParameter") // No body.
    @OnCommand(
        produces = [
            DatasetPublished::class, DatasetNeedsRevision::class, DatasetRevisionCleared::class,
            DatasetDistributionConfigured::class,
        ],
    )
    suspend fun onRecompile(
        command: RecompileDataset,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
    ): Decision {
        val published = state.published()
        if (published == null || state.status !in RECOMPILED) return Decision.NoOp
        val recompiled = recompiled(published, sources, warehouse, policy)
        // The version served once this is decided; none while the dataset needs revision and its view holds no more.
        val serving = when (recompiled) {
            is DatasetPublished -> DatasetVersion(recompiled.artifact, recompiled.definition)
            is DatasetNeedsRevision -> published.takeIf { recompiled.serving }
            null -> published.takeIf { state.status == DatasetStatus.PUBLISHED || state.stillServing }
            else -> published
        }
        return eventsOf(recompiled, pinsHeld(serving, sources, policy))
    }

    /** What compiling [published] again decides: its next version, a revision needed or cleared; null for nothing. */
    private suspend fun recompiled(
        published: DatasetVersion,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
    ): Any? {
        val current = published.artifact
        val compiled = compiled(published.definition, sources, policy, title = current.title)
        val artifact = (compiled as? DatasetCompilation.Compiled)?.artifact
        if (artifact != null && same(current, artifact)) {
            return DatasetRevisionCleared(current.version).takeIf { state.status == DatasetStatus.NEEDS_REVISION }
        }
        // What ends the serving is said beside what the recompilation cannot publish.
        suspend fun needsRevision(problems: List<String>): DatasetNeedsRevision? {
            val exposed = DatasetExposure.exposed(current, compiled)
            val exposing = if (exposed) DatasetExposure.of(current, compiled) else emptyList()
            val unsaid = exposing.filterNot { reason -> problems.any { it.startsWith(reason) } }
            return needsRevision(problems + unsaid, !exposed && holds(current, warehouse))
        }
        if (artifact == null) return needsRevision((compiled as DatasetCompilation.Invalid).problems)
        val retyped = DatasetExposure.retyped(current, compiled).map { "$it $PUBLISH_AGAIN" }
        val problems = retyped.ifEmpty { incompatibility(current, artifact, warehouse) }
        if (problems.isNotEmpty()) return needsRevision(problems)
        val columns = try {
            DatasetKeys.createRecompiledView(artifact, warehouse)
        } catch (failed: DatasetWarehouseException) {
            val problem = "The view ${artifact.database}.${artifact.view}: ${failed.message}"
            return needsRevision(listOf(problem))
        }
        return DatasetPublished(artifact.copy(columns = columns), published.definition, recompiled = true)
    }

    /** Why [next] does not keep [current]'s contract: new approvals, or columns of other names or types. */
    private suspend fun incompatibility(
        current: DatasetArtifact,
        next: DatasetArtifact,
        warehouse: DatasetWarehouse,
    ): List<String> {
        val unapproved = next.approvals - current.approvals.toSet()
        if (unapproved.isNotEmpty()) {
            return unapproved.map { "$it It takes an approver, which the published version did not." }
        }
        val columns = warehouse.describe(next.select)
            ?: return listOf("The warehouse cannot describe the recompiled view of ${current.context}.${current.name}.")
        if (columns == current.columns) return emptyList()
        val was = current.columns.map { "${it.name} ${it.type}" }
        val now = columns.map { "${it.name} ${it.type}" }
        return listOf("Its columns would change: ${was - now.toSet()} would become ${now - was.toSet()}.")
    }

    /** Whether [current]'s view still gives the columns it was published with: it can go on serving. */
    private suspend fun holds(current: DatasetArtifact, warehouse: DatasetWarehouse): Boolean {
        val view = "${DatasetCompiler.quote(current.database)}.${DatasetCompiler.quote(current.view)}"
        return warehouse.describe("SELECT * FROM $view") == current.columns
    }

    private fun needsRevision(problems: List<String>, serving: Boolean): DatasetNeedsRevision? {
        val unchanged = state.status == DatasetStatus.NEEDS_REVISION && state.problems == problems &&
            state.stillServing == serving
        return if (unchanged) null else DatasetNeedsRevision(problems, serving)
    }

    /** [definition] as the next version, against the catalog's [sources] and the [policy]'s database. */
    private suspend fun compiled(
        definition: DatasetDefinition,
        sources: DatasetSources,
        policy: DatasetPolicy,
        title: String? = state.title,
    ) = DatasetCompiler.compile(
        definition,
        statesOf(definition, sources),
        state.context,
        state.name,
        state.nextVersion(),
        policy.database,
        title,
        approvedOnly = policy.approveSources,
    )

    /** [artifact] published: its view created, the end of a retirement cancelled. */
    private suspend fun published(
        artifact: DatasetArtifact,
        definition: DatasetDefinition,
        warehouse: DatasetWarehouse,
        scope: DecideScope,
    ): DatasetPublished {
        val columns = try {
            DatasetKeys.createCommandView(artifact, warehouse)
        } catch (failed: DatasetWarehouseException) {
            failedView(artifact, failed)
        }
        scope.cancelSchedule(DROP_VIEWS)
        return DatasetPublished(artifact.copy(columns = columns), definition)
    }

    /**
     * Serves an earlier version again only as a publication of it would be served today: its definition is compiled
     * against the sources as they are now, as [onPublish] compiles one. A definition that no longer compiles is
     * refused, a source the catalog may not read among its reasons. One whose publication would take an approver is
     * requested of one, who then publishes it as the next version. One that compiles to what the version was published
     * as is served again as that version, its view created again if it went. Any other is published as the next
     * version, with the protection its sources give today. So a rollback never serves a value or a row that a
     * publication of the same definition would not.
     */
    // Decision: the version served again, its definition published or requested of an approver, and the pins that changes.
    @OnCommand(
        produces = [
            DatasetRolledBack::class, DatasetPublished::class, DatasetPublicationRequested::class,
            DatasetDistributionConfigured::class,
        ],
        schedules = [DropDatasetViews::class],
    )
    suspend fun onRollback(
        command: RollbackDataset,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
        scope: DecideScope,
    ): Decision {
        val version = state.version(command.version)
            ?: reject(SourceRejections.INVALID, "Version ${command.version} of ${state.context}.${state.name} was never published.")
        if (state.status == DatasetStatus.PUBLISHED && state.current == command.version) {
            return eventsOf(pinsHeld(version, sources, policy))
        }
        val artifact = when (
            val compiled = compiled(version.definition, sources, policy, title = version.artifact.title)
        ) {
            is DatasetCompilation.Invalid ->
                return Decision.reject(DatasetRejections.DEFINITION_INVALID, compiled.problems.joinToString(" "))
            is DatasetCompilation.Compiled -> compiled.artifact
        }
        val reasons = artifact.approvals + listOfNotNull(EVERY_PUBLICATION.takeIf { policy.approvePublications })
        if (reasons.isNotEmpty()) return requested(artifact, version.definition, reasons, warehouse)
        if (!same(version.artifact, artifact)) {
            return served(published(artifact, version.definition, warehouse, scope), sources, policy)
        }
        try {
            DatasetKeys.createCommandView(version.artifact, warehouse)
        } catch (failed: DatasetWarehouseException) {
            failedView(version.artifact, failed)
        }
        scope.cancelSchedule(DROP_VIEWS)
        return eventsOf(DatasetRolledBack(command.version, state.current), pinsHeld(version, sources, policy))
    }

    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    @OnCommand(schedules = [DropDatasetViews::class])
    fun onRetire(
        command: RetireDataset,
        policy: DatasetPolicy,
        scope: DecideScope
    ): DatasetRetired? = when (state.status) {
        DatasetStatus.DRAFT -> reject(
            DatasetRejections.NOT_PUBLISHED,
            "${state.context}.${state.name} was never published: there is nothing to retire.",
        )

        DatasetStatus.RETIRED -> null
        DatasetStatus.PUBLISHED, DatasetStatus.NEEDS_REVISION -> {
            scope.schedule(DROP_VIEWS, ScheduleRule.after(policy.retention), DropDatasetViews)
            DatasetRetired(state.current)
        }
    }

    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    @OnCommand
    suspend fun onDrop(command: DropDatasetViews, warehouse: DatasetWarehouse): DatasetViewsDropped? {
        if (state.status != DatasetStatus.RETIRED || state.dropped) {
            return null
        }
        val artifacts = state.versions.map { it.artifact }
        artifacts.groupBy({ it.database }, { it.view }).forEach { (database, views) -> warehouse.drop(database, views) }
        return DatasetViewsDropped(artifacts.map { "${it.database}.${it.view}" })
    }

    @Suppress("NOTHING_TO_INLINE") // Inline like error(): the rejecting line is the caller's.
    private inline fun failedView(artifact: DatasetArtifact, failed: DatasetWarehouseException): Nothing =
        reject(DatasetRejections.VIEW_FAILED, "The view ${artifact.database}.${artifact.view}: ${failed.message}")

    /** Whether [next] compiles to what [serving] is, but for its version. */
    private fun same(serving: DatasetArtifact, next: DatasetArtifact): Boolean =
        next.copy(
            version = serving.version,
            view = serving.view,
            ddl = next.ddl.replace(next.view, serving.view),
            columns = serving.columns,
        ) == serving

    /** Rejects [definition] when it does not hold against the catalog's [sources] as they are now. */
    private suspend fun rejectUnbound(definition: DatasetDefinition, sources: DatasetSources) {
        val result = DatasetBinder.bind(definition, statesOf(definition, sources))
        if (result is DatasetBinder.Result.Invalid) {
            reject(DatasetRejections.DEFINITION_INVALID, result.problems.joinToString(" "))
        }
    }

    private suspend fun statesOf(definition: DatasetDefinition, sources: DatasetSources) =
        sourcesOf(definition).associateWith { sources.source(it) }

    private fun sourcesOf(definition: DatasetDefinition): List<String> =
        (definition.sources.map { it.sourceId } + definition.rollups.map { it.sourceId }).distinct()

    private companion object {
        val NAME = Regex("[A-Za-z][A-Za-z0-9_-]*")

        /** The command the end of a retirement sends, and the key of its schedule. */
        const val DROP_VIEWS = "analytics-catalog.dataset.DropDatasetViews"

        /** Why a publication takes an approver when the catalog's switch says every one does. */
        const val EVERY_PUBLICATION = "Every publication takes an approver (wow.analytics.catalog.require-publication-approval)."

        /** The catalog's own aggregates, which every catalog node serves and no dataset may take the name of. */
        val OWN_AGGREGATES = setOf(
            AggregateType(AnalyticsCatalogContext.NAME, "source"),
            AggregateType(AnalyticsCatalogContext.NAME, "dataset"),
        )

        /** The statuses a source's change recompiles. */
        val RECOMPILED = setOf(DatasetStatus.PUBLISHED, DatasetStatus.NEEDS_REVISION)
    }
}

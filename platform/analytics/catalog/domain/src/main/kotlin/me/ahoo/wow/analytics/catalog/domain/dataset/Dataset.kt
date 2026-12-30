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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.domain.dataset

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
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
import me.ahoo.wow.analytics.catalog.api.dataset.uncovered
import me.ahoo.wow.analytics.catalog.domain.CatalogApprovals
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.StorageUnavailableException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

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
        return DatasetDrafted(
            body.context,
            body.name,
            body.definition,
            DatasetCompilations.sourcesOf(body.definition),
            body.title,
        )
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
        val revised = DatasetRevised(
            command.definition,
            DatasetCompilations.sourcesOf(command.definition),
            command.title,
        )
        if (state.status != DatasetStatus.NEEDS_REVISION) return Decision.events(revised)
        val problems = when (
            val compiled = DatasetCompilations(state, sources, policy).of(command.definition, command.title).publishable
        ) {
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
        val compilations = DatasetCompilations(state, sources, policy)
        val artifact = compilePublishable(definition, state.title, compilations)
        val published = state.published()
        // A version whose view is gone is not what it was: its definition is published again, in another view.
        val alreadyServed = state.status == DatasetStatus.PUBLISHED && state.current !in state.droppedVersions
        if (alreadyServed && published?.definition == definition &&
            DatasetCompilations.same(published.artifact, artifact)
        ) {
            DatasetKeys.requireReadable(published.artifact, warehouse)
            return eventsOf(DatasetPins(state).held(published, compilations, warehouse, warehouse::unreadable))
        }
        val reasons = approvalReasons(artifact, policy)
        if (reasons.isNotEmpty()) return requested(artifact, definition, state.title, reasons, warehouse)
        return served(published(artifact, definition, warehouse, scope), compilations, warehouse)
    }

    /** Requests approval for [definition] under [title] and [reasons], refusing [artifact] first if a key is invalid. */
    private suspend fun requested(
        artifact: DatasetArtifact,
        definition: DatasetDefinition,
        title: String?,
        reasons: List<DatasetApproval>,
        warehouse: DatasetWarehouse,
    ): Decision {
        DatasetKeys.requireDescribedKeys(artifact, warehouse)
        if (state.requested == definition && state.requestTitle == title && state.requestReasons == reasons) {
            return Decision.NoOp
        }
        return Decision.events(DatasetPublicationRequested(definition, reasons, title))
    }

    /**
     * Compiles and publishes the requested definition under the requested title against the sources as they are at
     * approval time (the request records no compilation digest), for the reasons the request gave: one it did not cover
     * (a value it reads marked sensitive since, or at a higher level) is refused, as the request says nothing of it.
     * Publishing again, or switching back again, requests it with the reasons it has by then.
     */
    // Decision: the publication, and the pins it moves.
    @OnCommand(
        produces = [DatasetPublished::class, DatasetDistributionConfigured::class],
        schedules = [DropDatasetViews::class],
    )
    suspend fun onApprovePublication(
        command: Command<ApproveDatasetPublication>,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
        scope: DecideScope,
    ): Decision {
        CatalogApprovals.requireVersion(command)
        val requested = state.requested ?: reject(
            DatasetRejections.NOT_REQUESTED,
            "No publication of ${state.context}.${state.name} awaits an approver.",
        )
        val compilations = DatasetCompilations(state, sources, policy)
        val artifact = compilePublishable(requested, state.requestTitle, compilations)
        val unseen = state.requestReasons.uncovered(artifact.approvals)
        if (unseen.isNotEmpty()) {
            val again = if (requested == state.definition && state.requestTitle == state.title) {
                "Publish it"
            } else {
                "Switch the dataset back to it"
            }
            reject(
                DatasetRejections.NOT_REQUESTED,
                "The publication of ${state.context}.${state.name} was requested without a reason it takes an " +
                    "approver for now: ${unseen.joinToString(" ", transform = ::textOf)} " +
                    "$again again, as an editor, to request it for that.",
            )
        }
        return served(published(artifact, requested, warehouse, scope), compilations, warehouse)
    }

    @OnCommand
    fun onRefusePublication(command: Command<RefuseDatasetPublication>): DatasetPublicationRefused {
        CatalogApprovals.requireVersion(command)
        if (state.requested == null) {
            reject(
                DatasetRejections.NOT_REQUESTED,
                "No publication of ${state.context}.${state.name} awaits an approver.",
            )
        }
        val reason = command.body.reason
        if (reason.isBlank()) reject(SourceRejections.INVALID, "A refusal says why.")
        return DatasetPublicationRefused(reason)
    }

    /**
     * Updates the dataset's distribution policy (targets, channels, app overrides) without recompiling warehouse views.
     * Every referenced channel/override version must be an already-compiled version, and one a channel or an
     * application is newly pinned to must be served as a publication of it would be today ([DatasetPins.requireHeld]);
     * its view, and any kept non-current pin's view recorded as dropped, is created again where it is missing
     * ([DatasetPins.requireView]).
     */
    @OnCommand
    suspend fun onConfigureDistribution(
        command: ConfigureDatasetDistribution,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
    ): DatasetDistributionConfigured? {
        val distribution = command.distribution
        val pins = DatasetPins(state)
        pins.requireValid(distribution)
        if (distribution == state.distribution) return null
        val held = state.distribution
        val pinned = (distribution.channels.entries - held.channels.entries) +
            (distribution.appOverrides.entries - held.appOverrides.entries)
        val versions = pinned.map { it.value }.distinct()
        val compilations = DatasetCompilations(state, sources, policy)
        versions.forEach { pins.requireHeld(it, compilations) }
        val views = (versions + (pinnedVersions(distribution) - state.current).filter { it in state.droppedVersions })
            .distinct()
        views.forEach { pins.requireView(it, warehouse) }
        return DatasetDistributionConfigured(distribution)
    }

    /**
     * Points [PromoteDatasetChannel.channel] to compiled [PromoteDatasetChannel.version] without recompiling
     * warehouse views, enabling zero-conflict canary rollout and instant rollback. The version must be served as a
     * publication of it would be today ([DatasetPins.requireHeld]); its view is created again where the end of a
     * retirement dropped it ([DatasetPins.requireView]).
     *
     * While no channel is pinned, every channel is given the current version. The first pin of a channel other than
     * `stable` ends that, so it pins `stable` to the current version with it, in the same decision: the applications on
     * `stable` go on reading what they read. Where no query node can read that version, the promotion is refused. A
     * distribution configured as a whole ([onConfigureDistribution]) pins what it names and nothing else.
     */
    // Decision: the channel's pin, and before it that of `stable` a first pin takes with it, or nothing.
    @OnCommand(produces = [DatasetChannelPromoted::class])
    suspend fun onPromoteChannel(
        command: PromoteDatasetChannel,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
    ): Decision {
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
        val pins = DatasetPins(state)
        pins.requireCompiled(command.version)
        val previous = state.distribution.channels[command.channel]
        if (previous == command.version) return Decision.NoOp
        pins.requireHeld(command.version, DatasetCompilations(state, sources, policy))
        pins.requireView(command.version, warehouse)
        return eventsOf(
            stableKept(command, pins, warehouse),
            DatasetChannelPromoted(command.channel, command.version, previous),
        )
    }

    /**
     * The pin of `stable` to the current version that [command] takes with it when it is the first to pin a channel, and
     * another one; null when it is not. A pin gives a version a query node can read, so a current one that none can
     * refuses the promotion; and one that has its view, so the current one's is created again where it is known to be
     * gone.
     */
    private suspend fun stableKept(
        command: PromoteDatasetChannel,
        pins: DatasetPins,
        warehouse: DatasetWarehouse,
    ): DatasetChannelPromoted? {
        val stable = DatasetDistribution.STABLE_CHANNEL
        val current = state.current
        if (state.distribution.channels.isNotEmpty() || command.channel == stable || current <= 0) return null
        DatasetKeys.requireReadable(checkNotNull(state.published()).artifact, warehouse)
        if (current != command.version && current in state.droppedVersions) pins.requireView(current, warehouse)
        return DatasetChannelPromoted(stable, current, previousVersion = null)
    }

    /** [published] decided, with the pins it moves and those whose views it creates again ([DatasetPins.held]). */
    private suspend fun served(
        published: DatasetPublished,
        compilations: DatasetCompilations,
        warehouse: DatasetWarehouse,
    ): Decision = eventsOf(
        published,
        DatasetPins(state).held(
            DatasetVersion(published.artifact, published.definition),
            compilations,
            warehouse,
            warehouse::unreadable,
        ),
    )

    private fun eventsOf(vararg events: Any?): Decision {
        val decided = events.filterNotNull()
        return if (decided.isEmpty()) Decision.NoOp else Decision.events(*decided.toTypedArray())
    }

    /**
     * Compiles the published definition again after a source changed. The same compilation changes nothing (or clears a
     * revision it needed) while the published version has its view. Another one, or the same whose view is gone, is
     * published as the next version only when its contract holds: the view gives the same columns, by name and type,
     * as the published one, from source columns of the types they had, and it takes no new approval, so only its
     * masking or its rendering differs. Anything else marks the dataset as needing revision; the published version
     * goes on serving while its view still gives the columns it was published with and its sources neither protect
     * more nor hold another type ([DatasetExposure.exposed]), and is refused otherwise. When the warehouse gives no
     * verdict now, recompilation schedules a 5-minute retry (stopping serving first if exposed). The versions its
     * channels and overrides give are held to their sources too, each on its own ([DatasetPins.held]): one that may
     * be served goes on, whatever became of the published one. Any other failure of the warehouse ends what is exposed
     * just the same; where nothing is, the command fails with it.
     */
    // Decision: a publication, a revision needed or one cleared, and the pins that changes, four kinds of event.
    @Suppress("UnusedParameter") // No body.
    @OnCommand(
        produces = [
            DatasetPublished::class, DatasetNeedsRevision::class, DatasetRevisionCleared::class,
            DatasetDistributionConfigured::class,
        ],
        schedules = [RecompileDataset::class],
    )
    suspend fun onRecompile(
        command: RecompileDataset,
        sources: DatasetSources,
        warehouse: DatasetWarehouse,
        policy: DatasetPolicy,
        scope: DecideScope,
    ): Decision {
        val published = state.published()
        if (published == null || state.status !in RECOMPILED) return Decision.NoOp
        val compilations = DatasetCompilations(state, sources, policy)
        val result = DatasetRecompiler(state, compilations, warehouse).recompile(published)
        val pins = DatasetPins(state).held(result.serving, compilations, unreadable = warehouse::unreadable)
        if (result is Recompilation.Deferred) {
            val cause = result.cause
            if (cause !is StorageUnavailableException && result.event == null && pins == null) throw cause
            logger.warn {
                "Deferring recompilation of ${state.context}.${state.name} for $RECOMPILE_RETRY " +
                    "(serving=${result.serving?.artifact?.version}): ${cause.message ?: cause.javaClass.simpleName}"
            }
            scope.schedule(RECOMPILE, ScheduleRule.after(RECOMPILE_RETRY), RecompileDataset)
        }
        return eventsOf(result.event, pins)
    }

    /** [artifact] published: its view created, the end of a retirement cancelled. */
    private suspend fun published(
        artifact: DatasetArtifact,
        definition: DatasetDefinition,
        warehouse: DatasetWarehouse,
        scope: DecideScope,
    ): DatasetPublished {
        val columns = DatasetKeys.createCommandView(artifact, warehouse)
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
        val compilations = DatasetCompilations(state, sources, policy)
        if (state.status == DatasetStatus.PUBLISHED && state.current == command.version &&
            command.version !in state.droppedVersions
        ) {
            DatasetKeys.requireReadable(version.artifact, warehouse)
            return eventsOf(DatasetPins(state).held(version, compilations, warehouse, warehouse::unreadable))
        }
        val artifact = compilePublishable(version.definition, version.artifact.title, compilations)
        val reasons = approvalReasons(artifact, policy)
        if (reasons.isNotEmpty()) {
            return requested(artifact, version.definition, version.artifact.title, reasons, warehouse)
        }
        if (!DatasetCompilations.same(version.artifact, artifact)) {
            return served(published(artifact, version.definition, warehouse, scope), compilations, warehouse)
        }
        DatasetKeys.createCommandView(version.artifact, warehouse)
        scope.cancelSchedule(DROP_VIEWS)
        return eventsOf(
            DatasetRolledBack(command.version, state.current),
            DatasetPins(state).held(version, compilations, warehouse, warehouse::unreadable),
        )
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

    /**
     * Drops the views of a retired dataset, before the event that says so is stored: a publication or a rollback on
     * another node may end the retirement in between, whose views this then drops too. One of the two commits first,
     * and the other is decided again on what it stored: that command creates its views again, or this one finds the
     * dataset no longer retired and makes them again ([DatasetViews.restore]).
     *
     * What a failure left undone is tried again 5 minutes later. For the views to make again that is a schedule of its
     * own ([RESTORE_VIEWS]), which no publication, rollback or retirement cancels or replaces: sent for it, this makes
     * views again whatever the status, so that a dataset retired since keeps its views for the retention. A view the
     * warehouse refuses to make again is recorded as dropped and the dataset recompiled at once, which moves the pins
     * to that version and judges the version served.
     */
    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    @OnCommand(schedules = [DropDatasetViews::class, RecompileDataset::class])
    suspend fun onDrop(
        command: DropDatasetViews,
        warehouse: DatasetWarehouse,
        scope: DecideScope,
    ): DatasetViewsDropped? {
        val restoring = state.status != DatasetStatus.RETIRED || scope.command.schedule?.key == RESTORE_VIEWS
        val views = DatasetViews(state, warehouse)
        val outcome = if (restoring) views.restore() else views.drop()
        outcome.failure?.let { failed ->
            val key = if (restoring) RESTORE_VIEWS else DROP_VIEWS
            logger.warn {
                "Deferring $key of ${state.context}.${state.name} for $RECOMPILE_RETRY, the views not yet done: " +
                    (failed.message ?: failed.javaClass.simpleName)
            }
            scope.schedule(key, ScheduleRule.after(RECOMPILE_RETRY), DropDatasetViews)
        }
        if (outcome.gone.isEmpty()) return null
        if (restoring) scope.schedule(RECOMPILE, ScheduleRule.after(Duration.ZERO), RecompileDataset)
        return DatasetViewsDropped(outcome.gone)
    }

    private suspend fun compilePublishable(
        definition: DatasetDefinition,
        title: String?,
        compilations: DatasetCompilations,
    ): DatasetArtifact = when (val compiled = compilations.of(definition, title).publishable) {
        is DatasetCompilation.Invalid ->
            reject(DatasetRejections.DEFINITION_INVALID, compiled.problems.joinToString(" "))
        is DatasetCompilation.Compiled -> compiled.artifact
    }

    private fun approvalReasons(artifact: DatasetArtifact, policy: DatasetPolicy): List<DatasetApproval> =
        artifact.approvals + listOfNotNull(DatasetApproval.EveryPublication.takeIf { policy.approvePublications })

    /** Rejects [definition] when it does not hold against the catalog's [sources] as they are now. */
    private suspend fun rejectUnbound(definition: DatasetDefinition, sources: DatasetSources) {
        val result = DatasetBinder.bind(definition, statesOf(definition, sources))
        if (result is DatasetBinder.Result.Invalid) {
            reject(DatasetRejections.DEFINITION_INVALID, result.problems.joinToString(" "))
        }
    }

    private suspend fun statesOf(definition: DatasetDefinition, sources: DatasetSources) =
        DatasetCompilations.sourcesOf(definition).associateWith { sources.source(it) }

    internal companion object {
        val NAME = Regex("[A-Za-z][A-Za-z0-9_-]*")

        /** The command the end of a retirement sends, and the key of its schedule. */
        const val DROP_VIEWS = "analytics-catalog.dataset.DropDatasetViews"

        /** The key [DropDatasetViews] is scheduled under to make views again that an overtaken drop took ([onDrop]). */
        const val RESTORE_VIEWS = "analytics-catalog.dataset.RestoreDatasetViews"

        /** The recompilation the dataset schedules for itself, and the key of its schedule. */
        const val RECOMPILE = "analytics-catalog.dataset.RecompileDataset"

        /** Delay before retrying a recompilation, or views, that received no verdict from the warehouse. */
        val RECOMPILE_RETRY = 5.minutes

        private val logger = KotlinLogging.logger {}

        /** The catalog's own aggregates, which every catalog node serves and no dataset may take the name of. */
        val OWN_AGGREGATES = setOf(
            AggregateType(AnalyticsCatalogContext.NAME, "source"),
            AggregateType(AnalyticsCatalogContext.NAME, "dataset"),
        )

        /** The statuses a source's change recompiles. */
        val RECOMPILED = setOf(DatasetStatus.PUBLISHED, DatasetStatus.NEEDS_REVISION)
    }
}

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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.api.dataset.uncovered

/** Outcome of compiling a published dataset version again against current sources. */
internal sealed interface Recompilation {
    /** What it decides of the dataset; null when nothing changes. */
    val event: Any?

    /** The published version served once this is decided; null when it is served no more, whatever a pin gives. */
    val serving: DatasetVersion?

    data class Unchanged(override val serving: DatasetVersion?) : Recompilation {
        override val event: Any? get() = null
    }

    data class Cleared(override val serving: DatasetVersion) : Recompilation {
        override val event: DatasetRevisionCleared get() = DatasetRevisionCleared(serving.artifact.version)
    }

    data class Published(override val event: DatasetPublished) : Recompilation {
        override val serving: DatasetVersion get() = DatasetVersion(event.artifact, event.definition)
    }

    data class NeedsRevision(
        override val event: DatasetNeedsRevision,
        override val serving: DatasetVersion?,
    ) : Recompilation

    /** The warehouse gave no verdict but failed with [cause]; [event] is what the sources alone decide. */
    data class Deferred(
        override val event: DatasetNeedsRevision?,
        override val serving: DatasetVersion?,
        val cause: Exception,
    ) : Recompilation
}

/** Decides what compiling a published dataset version again against current sources produces. */
internal class DatasetRecompiler(
    private val state: DatasetState,
    private val compilations: DatasetCompilations,
    private val warehouse: DatasetWarehouse,
) {
    /**
     * Recompiles [published] against current sources and [warehouse]. A failure of the warehouse that is no refusal of
     * the view says nothing of the dataset: it is [Recompilation.Deferred], which leaves the dataset as it was unless
     * [published] protects less than its sources ask today. A failure of the catalog's own store, met before the
     * warehouse is asked, propagates. A version whose view is known to be gone is judged though it compiles the same.
     * One that no query node could read is served no more, whatever it compiles to now: a new publication replaces it.
     */
    suspend fun recompile(published: DatasetVersion): Recompilation {
        val unreadable = DatasetKeys.unreadable(published.artifact, warehouse)
        if (unreadable.isNotEmpty()) return unserved(unreadable)
        val compiled = compilations.of(published.definition, title = published.artifact.title)
        val publishable = compiled.publishable
        if (publishable is DatasetCompilation.Compiled &&
            DatasetCompilations.same(published.artifact, publishable.artifact) &&
            published.artifact.version !in state.droppedVersions
        ) {
            return unchangedOrCleared(published)
        }
        val exposure = exposureOf(published, compiled.today)
        return try {
            judged(publishable, exposure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever kept the warehouse from answering, it refused no view.
            failed: Exception,
        ) {
            deferred(exposure, failed)
        }
    }

    /** What the warehouse says of [publishable], the recompiled version, in place of the published one. */
    private suspend fun judged(publishable: DatasetCompilation, exposure: ExposureContext): Recompilation {
        val current = exposure.published.artifact
        val artifact = when (publishable) {
            is DatasetCompilation.Invalid -> return needsRevision(publishable.problems, exposure)
            is DatasetCompilation.Compiled -> publishable.artifact
        }
        val problems = DatasetExposure.retyped(current, publishable).map { "$it $PUBLISH_AGAIN" }
            .ifEmpty { incompatibility(current, artifact) }
        if (problems.isNotEmpty()) return needsRevision(problems, exposure)
        return createView(artifact, exposure)
    }

    /** The dataset needs revision for [problems] and does not serve its published version until then. */
    private fun unserved(problems: List<String>): Recompilation =
        needsRevisionEvent(problems, serving = false)?.let { Recompilation.NeedsRevision(it, serving = null) }
            ?: Recompilation.Unchanged(serving = null)

    private fun unchangedOrCleared(published: DatasetVersion): Recompilation =
        if (state.status == DatasetStatus.NEEDS_REVISION) {
            Recompilation.Cleared(published)
        } else {
            Recompilation.Unchanged(published)
        }

    private suspend fun createView(artifact: DatasetArtifact, exposure: ExposureContext): Recompilation {
        val columns = try {
            DatasetKeys.createRecompiledView(artifact, warehouse)
        } catch (failed: DatasetWarehouseException) {
            val reason = failed.message?.replace(QUERY_ID_SUFFIX, "")?.trim().orEmpty()
            val problem = "The view ${artifact.database}.${artifact.view}: $reason"
            return needsRevision(listOf(problem), exposure)
        }
        return Recompilation.Published(
            DatasetPublished(artifact.copy(columns = columns), exposure.published.definition, recompiled = true),
        )
    }

    private suspend fun needsRevision(problems: List<String>, exposure: ExposureContext): Recompilation {
        val serving = !exposure.exposed && holds(exposure.published.artifact)
        val event = needsRevisionEvent(exposure.withExposing(problems), serving)
        val nextServing = exposure.published.takeIf { serving }
        return if (event == null) {
            Recompilation.Unchanged(nextServing)
        } else {
            Recompilation.NeedsRevision(event, nextServing)
        }
    }

    private fun deferred(exposure: ExposureContext, cause: Exception): Recompilation.Deferred {
        if (!exposure.exposed) return Recompilation.Deferred(event = null, serving = exposure.asBefore, cause)
        return Recompilation.Deferred(needsRevisionEvent(exposure.exposing, serving = false), serving = null, cause)
    }

    private fun exposureOf(published: DatasetVersion, today: DatasetCompilation): ExposureContext {
        val exposed = DatasetExposure.exposed(published.artifact, today)
        val exposing = if (exposed) DatasetExposure.of(published.artifact, today) else emptyList()
        val asBefore = published.takeIf { state.status == DatasetStatus.PUBLISHED || state.stillServing }
        return ExposureContext(published, asBefore, exposed, exposing)
    }

    /**
     * Why [next] does not keep [current]'s contract: new approvals, columns of other names or types, or a publication no
     * query node could read.
     */
    private suspend fun incompatibility(
        current: DatasetArtifact,
        next: DatasetArtifact,
    ): List<String> {
        val unapproved = current.approvals.uncovered(next.approvals)
        if (unapproved.isNotEmpty()) {
            return unapproved.map { "${textOf(it)} It takes an approver, which the published version did not." }
        }
        val columns = when (val described = warehouse.describe(next.select)) {
            is Described.Columns -> described.columns
            is Described.Refused -> {
                // Logged and not recorded: a reason may name its query's id, and a new text is a new event each time.
                val view = "${current.context}.${current.name}"
                logger.warn { "The warehouse cannot describe the recompiled view of $view: ${described.reason}" }
                return listOf("The warehouse cannot describe the recompiled view of $view.")
            }
        }
        if (columns == current.columns) return DatasetKeys.unreadable(next.copy(columns = columns), warehouse)
        val was = current.columns.map { "${it.name} ${it.type}" }
        val now = columns.map { "${it.name} ${it.type}" }
        return listOf("Its columns would change: ${was - now.toSet()} would become ${now - was.toSet()}.")
    }

    /** Whether [current]'s view still gives the columns it was published with: it can go on serving. */
    private suspend fun holds(current: DatasetArtifact): Boolean = warehouse.columnsOf(current) == current.columns

    private fun needsRevisionEvent(problems: List<String>, serving: Boolean): DatasetNeedsRevision? {
        val unchanged = state.status == DatasetStatus.NEEDS_REVISION && state.problems == problems &&
            state.stillServing == serving
        return if (unchanged) null else DatasetNeedsRevision(problems, serving)
    }

    private class ExposureContext(
        val published: DatasetVersion,
        val asBefore: DatasetVersion?,
        val exposed: Boolean,
        val exposing: List<String>,
    ) {
        fun withExposing(problems: List<String>): List<String> {
            val unsaid = exposing.filterNot { reason -> problems.any { it.startsWith(reason) } }
            return problems + unsaid
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}

        /** ClickHouse client-v2 appends `(queryId= <uuid>)` to server errors; strip it so identical causes deduplicate. */
        val QUERY_ID_SUFFIX = Regex("""\s*\((?:queryId|query_id)=\s*[^)]+\)""")
    }
}

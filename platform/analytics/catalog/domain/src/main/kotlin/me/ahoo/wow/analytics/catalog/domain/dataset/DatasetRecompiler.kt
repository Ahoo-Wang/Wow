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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.api.dataset.uncovered
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageUnavailableException

/** Outcome of compiling a published dataset version again against current sources. */
internal sealed interface Recompilation {
    /** The version served once this is decided. */
    val serving: DatasetVersion?

    data class Unchanged(override val serving: DatasetVersion?) : Recompilation

    data class Cleared(override val serving: DatasetVersion) : Recompilation {
        val event: DatasetRevisionCleared get() = DatasetRevisionCleared(serving.artifact.version)
    }

    data class Published(val event: DatasetPublished) : Recompilation {
        override val serving: DatasetVersion get() = DatasetVersion(event.artifact, event.definition)
    }

    data class NeedsRevision(val event: DatasetNeedsRevision, override val serving: DatasetVersion?) : Recompilation

    /** The warehouse gave no verdict; [event] is what the sources alone decide. */
    data class Deferred(val event: DatasetNeedsRevision?, override val serving: DatasetVersion?) : Recompilation
}

/** Decides what compiling a published dataset version again against current sources produces. */
internal class DatasetRecompiler(
    private val state: DatasetState,
    private val compilations: DatasetCompilations,
    private val warehouse: DatasetWarehouse,
) {
    /**
     * Recompiles [published] against current sources and [warehouse]. Only warehouse calls catch
     * [StorageUnavailableException] (returning [Recompilation.Deferred]); catalog store failures propagate.
     */
    suspend fun recompile(published: DatasetVersion): Recompilation {
        val current = published.artifact
        val compiled = compilations.of(published.definition, title = current.title)
        val publishable = compiled.publishable
        val artifact = (publishable as? DatasetCompilation.Compiled)?.artifact
        if (artifact != null && DatasetCompilations.same(current, artifact)) {
            return unchangedOrCleared(published)
        }
        val exposure = exposureOf(published, compiled.today)
        if (artifact == null) return needsRevision((publishable as DatasetCompilation.Invalid).problems, exposure)
        val retyped = DatasetExposure.retyped(current, publishable).map { "$it $PUBLISH_AGAIN" }
        val problems = retyped.ifEmpty {
            try {
                incompatibility(current, artifact)
            } catch (unavailable: StorageUnavailableException) {
                return deferred(emptyList(), exposure, unavailable)
            }
        }
        if (problems.isNotEmpty()) return needsRevision(problems, exposure)
        return createView(published, artifact, exposure)
    }

    private fun unchangedOrCleared(published: DatasetVersion): Recompilation =
        if (state.status == DatasetStatus.NEEDS_REVISION) {
            Recompilation.Cleared(published)
        } else {
            Recompilation.Unchanged(published)
        }

    private suspend fun createView(
        published: DatasetVersion,
        artifact: DatasetArtifact,
        exposure: ExposureContext,
    ): Recompilation {
        val columns = try {
            DatasetKeys.createRecompiledView(artifact, warehouse)
        } catch (unavailable: StorageUnavailableException) {
            return deferred(emptyList(), exposure, unavailable)
        } catch (failed: DatasetWarehouseException) {
            val problem = "The view ${artifact.database}.${artifact.view}: ${failed.message}"
            return needsRevision(listOf(problem), exposure)
        }
        return Recompilation.Published(
            DatasetPublished(artifact.copy(columns = columns), published.definition, recompiled = true),
        )
    }

    private suspend fun needsRevision(problems: List<String>, exposure: ExposureContext): Recompilation {
        if (exposure.exposed) return revision(problems, serving = false, exposure)
        val viewHolds = try {
            holds(exposure.published.artifact)
        } catch (unavailable: StorageUnavailableException) {
            return deferred(problems, exposure, unavailable)
        }
        return revision(problems, serving = viewHolds, exposure)
    }

    private fun revision(problems: List<String>, serving: Boolean, exposure: ExposureContext): Recompilation {
        val event = needsRevisionEvent(exposure.withExposing(problems), serving)
        val nextServing = exposure.published.takeIf { serving }
        return if (event == null) {
            Recompilation.Unchanged(nextServing)
        } else {
            Recompilation.NeedsRevision(event, nextServing)
        }
    }

    private fun deferred(
        problems: List<String>,
        exposure: ExposureContext,
        unavailable: StorageUnavailableException,
    ): Recompilation.Deferred {
        logger.warn {
            "Deferring recompilation of ${state.context}.${state.name} for ${Dataset.RECOMPILE_RETRY} " +
                "(exposed=${exposure.exposed}): ${unavailable.message ?: unavailable::class.simpleName}"
        }
        if (!exposure.exposed) return Recompilation.Deferred(event = null, serving = exposure.asBefore)
        val event = needsRevisionEvent(exposure.withExposing(problems), serving = false)
        return Recompilation.Deferred(event, serving = null)
    }

    private fun exposureOf(published: DatasetVersion, today: DatasetCompilation): ExposureContext {
        val exposed = DatasetExposure.exposed(published.artifact, today)
        val exposing = if (exposed) DatasetExposure.of(published.artifact, today) else emptyList()
        val asBefore = published.takeIf { state.status == DatasetStatus.PUBLISHED || state.stillServing }
        return ExposureContext(published, asBefore, exposed, exposing)
    }

    /** Why [next] does not keep [current]'s contract: new approvals, or columns of other names or types. */
    private suspend fun incompatibility(
        current: DatasetArtifact,
        next: DatasetArtifact,
    ): List<String> {
        val unapproved = current.approvals.uncovered(next.approvals)
        if (unapproved.isNotEmpty()) {
            return unapproved.map { "${textOf(it)} It takes an approver, which the published version did not." }
        }
        val columns = warehouse.describe(next.select)
            ?: return listOf("The warehouse cannot describe the recompiled view of ${current.context}.${current.name}.")
        if (columns == current.columns) return emptyList()
        val was = current.columns.map { "${it.name} ${it.type}" }
        val now = columns.map { "${it.name} ${it.type}" }
        return listOf("Its columns would change: ${was - now.toSet()} would become ${now - was.toSet()}.")
    }

    /** Whether [current]'s view still gives the columns it was published with: it can go on serving. */
    private suspend fun holds(current: DatasetArtifact): Boolean {
        val view = "${DatasetCompiler.quote(current.database)}.${DatasetCompiler.quote(current.view)}"
        return warehouse.describe("SELECT * FROM $view") == current.columns
    }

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
    }
}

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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.withContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.spi.Fatals
import org.springframework.context.SmartLifecycle
import java.time.Duration

/**
 * Has every published dataset compiled again after the service starts. A release may hold the rows or the values of a
 * source to more than the one that published a dataset did; no source changes for it, so nothing else would send the
 * dataset its `RecompileDataset`, and it would go on being served as it was published. A dataset that compiles to what is
 * published changes nothing; one that protects less than it would today stops being served, or is published again.
 *
 * Each dataset ([datasets]) is sent the command until it takes it, waiting longer each time from [retry] on, up to
 * [MAX_RETRY]. All of them are sent it once more after [settle]: during a rolling upgrade a node of the former release
 * may have taken the first one, which changes nothing by its own rules, or have published meanwhile. Then it ends.
 *
 * It sends as the catalog's administrator ([CatalogWatcher.CALLER]).
 */
class DatasetUpgradeRecompiler(
    private val datasets: PublishedDatasets,
    private val commands: () -> CommandClient,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val retry: Duration = DEFAULT_RETRY,
    private val settle: Duration = DEFAULT_SETTLE,
) : SmartLifecycle {
    /** The datasets of this pass that have not taken the command, by their ids; null before the pass listed them. */
    private var remaining: Set<String>? = null
    private var attempts = 0
    private var passes = 0

    @Volatile
    private var job: Job? = null

    init {
        require(
            !retry.isNegative && !settle.isNegative
        ) { "The recompiler's retry and settle times are never negative." }
    }

    /**
     * Sends the command to each dataset of the pass that has not taken it, listing them first. Returns how long to wait
     * before the next round, or null when there is none.
     */
    suspend fun round(): Duration? {
        val pending = remaining ?: attempt("list the published datasets") { datasets.published() }
        remaining = pending?.filterTo(LinkedHashSet()) { id ->
            attempt("recompile $id") { commands().of(CatalogWatcher.CALLER).wait(RecompileDataset, id) } == null
        }
        if (pending == null || !remaining.isNullOrEmpty()) return backoff(++attempts)
        logger.info { "Recompiled ${pending.size} published dataset(s) after the start (pass ${passes + 1} of $PASSES)." }
        remaining = null
        attempts = 0
        return settle.takeIf { ++passes < PASSES }
    }

    /** What [act] gives, or null when it failed, which is logged as why it could not [what]. */
    private suspend fun <T : Any> attempt(what: String, act: suspend () -> T): T? = try {
        act()
    } catch (
        @Suppress(
            "TooGenericExceptionCaught"
        ) // Whatever kept one dataset from it, the others take it, and it is retried.
        failure: Exception,
    ) {
        currentCoroutineContext().ensureActive()
        Fatals.fatalIn(failure)?.let { throw it }
        val why = (failure as? WowProblemException)?.code ?: failure.javaClass.name
        logger.warn { "Could not $what after the start: $why ${failure.message.orEmpty()}; it is tried again." }
        null
    }

    private fun backoff(attempts: Int): Duration {
        val factor = 1L shl (attempts - 1).coerceAtMost(MAX_BACKOFF_SHIFT)
        return minOf(retry.multipliedBy(factor), maxOf(MAX_RETRY, retry))
    }

    @Synchronized
    override fun start() {
        if (isRunning) return
        remaining = null
        attempts = 0
        passes = 0
        job = launch(WORKER) {
            val next = withContext(Dispatchers.IO) { round() }
            if (next != null) delay(next.toMillis())
            next != null
        }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
    }

    override fun isRunning(): Boolean = job?.isActive == true

    /** After the node and its public server started: the node takes commands by then. */
    override fun getPhase(): Int = SmartLifecycle.DEFAULT_PHASE

    companion object {
        const val WORKER: String = "dataset upgrade recompilation"

        /** How often every dataset is sent the command: at the start, and once a rolling upgrade had time to end. */
        const val PASSES: Int = 2

        @JvmField
        val DEFAULT_RETRY: Duration = Duration.ofSeconds(10)

        /** The longest wait before a dataset that did not take the command is sent it again. */
        @JvmField
        val MAX_RETRY: Duration = Duration.ofMinutes(10)

        @JvmField
        val DEFAULT_SETTLE: Duration = Duration.ofMinutes(15)
        private const val MAX_BACKOFF_SHIFT = 16

        private val logger = KotlinLogging.logger {}
    }
}

/** The ids of the datasets that have a published version, served or in need of revision. */
fun interface PublishedDatasets {
    suspend fun published(): Set<String>
}

/**
 * The published datasets from the datasets' snapshots, read as a job that reads the whole model, as trusted code, the
 * catalog's own. A node whose backend serves no snapshot query knows none, and says so in its log.
 */
class QueriedPublishedDatasets(private val queries: () -> NodeQueryApi) : PublishedDatasets {
    override suspend fun published(): Set<String> {
        val snapshots = try {
            queries().trusted().unbounded().snapshots<DatasetState>()
        } catch (_: QueryNotServedException) {
            logger.warn {
                "No snapshot query serves ${AnalyticsCatalogContract.Dataset.TYPE}: a dataset published by a former " +
                    "release is recompiled only once a source of it changes."
            }
            return emptySet()
        }
        return snapshots.list(listQuery { filter { tenantId(AnalyticsCatalogContext.TENANT_ID) } })
            .map { it.state }
            .filter { it.status == DatasetStatus.PUBLISHED || it.status == DatasetStatus.NEEDS_REVISION }
            .map { AnalyticsCatalogContext.datasetIdOf(it.context, it.name) }
            .toSet()
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

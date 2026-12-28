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

package me.ahoo.wow.analytics.catalog.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SnapshotQueries
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

/** Every published dataset is compiled again after a start, whatever fails meanwhile. */
class DatasetUpgradeRecompilerTest {
    /** The ids a `RecompileDataset` was sent to, in order. */
    private val sent = CopyOnWriteArrayList<String>()

    /** The datasets that fail the command for now. */
    private val down = CopyOnWriteArrayList<String>()

    /** The datasets that reject the command for now. */
    private val rejecting = CopyOnWriteArrayList<String>()

    private val commands: CommandClient = answeringCommandClient { call ->
        call.caller.assert().isEqualTo(CatalogWatcher.CALLER)
        call.request.command.assert().isEqualTo(RecompileDataset)
        val id = call.request.aggregateId!!
        sent += id
        val ref = AnalyticsCatalogContract.Dataset.ref(call.caller!!.tenantId, id)
        when (id) {
            in down -> call.failed("wow.storage.unavailable", ref = ref)
            in rejecting -> call.rejected("wow.auth.forbidden", REJECTION_MESSAGE, ref)
            else -> call.committed(ref = ref)
        }
    }

    private fun recompiler(
        retry: Duration = RETRY,
        settle: Duration = SETTLE,
        datasets: PublishedDatasets = PublishedDatasets { linkedSetOf(ORDERS, INVOICES) },
    ) = DatasetUpgradeRecompiler(datasets, { commands }, testCatalogServerLaunch, retry, settle)

    @Test
    fun `every published dataset should be recompiled at the start and once more after a rolling upgrade`(): Unit =
        runBlocking {
            val recompiler = recompiler()
            recompiler.round().assert().isEqualTo(SETTLE)
            sent.assert().containsExactly(ORDERS, INVOICES)
            recompiler.round().assert().isNull()
            sent.assert().containsExactly(ORDERS, INVOICES, ORDERS, INVOICES)
        }

    @Test
    fun `a dataset that did not take the command should alone be sent it again, waiting longer each time`(): Unit =
        runBlocking {
            down += ORDERS
            val recompiler = recompiler()
            recompiler.round().assert().isEqualTo(RETRY)
            sent.assert().containsExactly(ORDERS, INVOICES)
            recompiler.round().assert().isEqualTo(RETRY.multipliedBy(2))
            recompiler.round().assert().isEqualTo(RETRY.multipliedBy(4))
            sent.assert().containsExactly(ORDERS, INVOICES, ORDERS, ORDERS)
            repeat(20) { recompiler.round() }
            recompiler.round().assert().isEqualTo(DatasetUpgradeRecompiler.MAX_RETRY)

            down.clear()
            recompiler.round().assert().isEqualTo(SETTLE)
            sent.clear()
            recompiler.round().assert().isNull()
            sent.assert().containsExactly(ORDERS, INVOICES)
        }

    @Test
    fun `datasets that could not be listed should be listed again`(): Unit = runBlocking {
        val listings = AtomicInteger()
        val recompiler = recompiler {
            if (listings.incrementAndGet() == 1) throw IOException("the store is away")
            setOf(ORDERS)
        }
        recompiler.round().assert().isEqualTo(RETRY)
        sent.assert().isEmpty()
        recompiler.round().assert().isEqualTo(SETTLE)
        sent.assert().containsExactly(ORDERS)
    }

    @Test
    fun `a fatal error should end the recompilation rather than be tried again`() {
        val recompiler = recompiler { throw LinkageError("a class is missing") }
        assertThrows<LinkageError> { runBlocking { recompiler.round() } }
        sent.assert().isEmpty()
    }

    @Test
    fun `without a published dataset it should send nothing and end`(): Unit = runBlocking {
        val recompiler = recompiler { emptySet() }
        recompiler.round().assert().isEqualTo(SETTLE)
        recompiler.round().assert().isNull()
        sent.assert().isEmpty()
    }

    @Test
    fun `started, it should run both passes and end by itself, a second start while it runs doing nothing`() {
        val listings = AtomicInteger()
        val recompiler = recompiler(Duration.ofMillis(1), Duration.ofMillis(300)) {
            listings.incrementAndGet()
            setOf(ORDERS)
        }
        recompiler.isRunning.assert().isFalse()
        recompiler.start()
        recompiler.isRunning.assert().isTrue()
        recompiler.start()
        eventually("both passes") { !recompiler.isRunning }
        listings.get().assert().isEqualTo(DatasetUpgradeRecompiler.PASSES)
        sent.assert().containsExactly(ORDERS, ORDERS)
    }

    @Test
    fun `stopped, it should send nothing more, and start over when started again`() {
        val recompiler = recompiler { setOf(ORDERS) }
        recompiler.start()
        eventually("the first pass") { sent.size == 1 }
        recompiler.stop()
        recompiler.isRunning.assert().isFalse()
        recompiler.start()
        eventually("the first pass of the second start") { sent.size == 2 }
        recompiler.stop()
    }

    @Test
    fun `a negative retry or settle time should be refused`() {
        assertThrows<IllegalArgumentException> { recompiler(retry = Duration.ofSeconds(-1)) }
        assertThrows<IllegalArgumentException> { recompiler(settle = Duration.ofSeconds(-1)) }
    }

    @Test
    fun `the datasets with a published version should be read, served or in need of revision`(): Unit = runBlocking {
        fun held(dataset: String, held: DatasetStatus): Snapshot<DatasetState> = mockk {
            every { state } returns mockk {
                every { context } returns "shop"
                every { name } returns dataset
                every { status } returns held
            }
        }
        val rows = mockk<SnapshotQueries<DatasetState>> {
            every { list(any()) } returns flowOf(
                held("orders", DatasetStatus.PUBLISHED),
                held("invoices", DatasetStatus.NEEDS_REVISION),
                held("drafts", DatasetStatus.DRAFT),
                held("retired", DatasetStatus.RETIRED),
            )
        }
        val api = mockk<NodeQueryApi> {
            every { trusted().unbounded().snapshots(DatasetState::class.java) } returns rows
        }
        QueriedPublishedDatasets { api }.published().assert().containsExactlyInAnyOrder(ORDERS, INVOICES)
    }

    @Test
    fun `a node that serves no snapshot query should propagate QueryNotServedException`() {
        val api = mockk<NodeQueryApi> {
            every { trusted().unbounded().snapshots(DatasetState::class.java) } throws
                QueryNotServedException(QueryModelRef.Snapshot(AnalyticsCatalogContract.Dataset.TYPE))
        }
        assertThrows<QueryNotServedException> { runBlocking { QueriedPublishedDatasets { api }.published() } }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `listing and recompile failures should surface in the worker LoopReport and clear on recovery`(): Unit =
        runBlocking {
            val report = LoopReport.open(EmptyCoroutineContext, DatasetUpgradeRecompiler.WORKER)
            var listingDown = true
            val recompiler = recompiler {
                if (listingDown) {
                    throw QueryNotServedException(QueryModelRef.Snapshot(AnalyticsCatalogContract.Dataset.TYPE))
                }
                linkedSetOf(ORDERS, INVOICES)
            }
            withContext(report) {
                recompiler.round().assert().isEqualTo(RETRY)
                report.failing!!.error.assert().isEqualTo(QueryNotServedException::class.java.name)
                report.failing!!.rounds.assert().isEqualTo(1L)

                // Listing recovers, ORDERS fails while INVOICES succeeds: LoopReport stays failing until ORDERS passes.
                listingDown = false
                down += ORDERS
                recompiler.round().assert().isEqualTo(RETRY.multipliedBy(2))
                report.failing!!.error.assert().isEqualTo(WowProblemException::class.java.name)
                report.failing!!.rounds.assert().isEqualTo(2L)

                down.clear()
                recompiler.round().assert().isEqualTo(SETTLE)
                report.failing.assert().isNull()
            }
        }

    @Test
    fun `failing datasets are logged once by id and problem code without repeating until recovery`(): Unit =
        runBlocking {
            val logger = LoggerFactory.getLogger(DatasetUpgradeRecompiler::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                down += ORDERS
                val recompiler = recompiler()
                recompiler.round().assert().isEqualTo(RETRY)
                recompiler.round().assert().isEqualTo(RETRY.multipliedBy(2))
                val warns = appender.list.filter { it.level == Level.WARN }
                warns.size.assert().isEqualTo(1)
                warns.single().formattedMessage.assert().contains(ORDERS, "wow.storage.unavailable")

                down.clear()
                recompiler.round().assert().isEqualTo(SETTLE)
                down += INVOICES
                recompiler.round().assert().isEqualTo(RETRY)
                val allWarns = appender.list.filter { it.level == Level.WARN }
                allWarns.size.assert().isEqualTo(2)
                allWarns.last().formattedMessage.assert().contains(INVOICES, "wow.storage.unavailable")
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `a rejected dataset should be logged by its rejection code, never its message`(): Unit = runBlocking {
        val logger = LoggerFactory.getLogger(DatasetUpgradeRecompiler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            rejecting += ORDERS
            recompiler().round().assert().isEqualTo(RETRY)
            val warn = appender.list.single { it.level == Level.WARN }
            warn.formattedMessage.assert()
                .contains("$ORDERS (wow.auth.forbidden)")
                .doesNotContain(REJECTION_MESSAGE)
            warn.throwableProxy.assert().isNull()
        } finally {
            logger.detachAppender(appender)
        }
    }

    private companion object {
        const val REJECTION_MESSAGE = "the caller 4711 may not recompile"
        val ORDERS = AnalyticsCatalogContext.datasetIdOf("shop", "orders")
        val INVOICES = AnalyticsCatalogContext.datasetIdOf("shop", "invoices")
        val RETRY: Duration = Duration.ofSeconds(10)
        val SETTLE: Duration = Duration.ofMinutes(15)
    }
}

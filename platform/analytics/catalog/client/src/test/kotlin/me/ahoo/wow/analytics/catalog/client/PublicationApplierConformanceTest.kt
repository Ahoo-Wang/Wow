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

package me.ahoo.wow.analytics.catalog.client

import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * [PublicationApplier] itself is held to the table of every host of publications; what its hosts alone read of it (what
 * an LKG copy holds, whether a full feed is due, the outcome of each update) is pinned here.
 */
class PublicationApplierConformanceTest : PublicationConformance() {
    override fun host(datasets: QueryDatasets, catalogFirst: Boolean): PublicationHost {
        val precedence = if (catalogFirst) DatasetPrecedence.CATALOG_FIRST else DatasetPrecedence.FILE_FIRST
        val applier = PublicationApplier(datasets, FileDatasets(datasets, precedence))
        return object : PublicationHost {
            override val refused: Map<DatasetName, String> get() = applier.refused

            override fun read(news: PublicationNews, read: PublicationRead): Int =
                applier.pass(listOfNotNull(updateOf(news)), complete = read == PublicationRead.COMPLETE)
        }
    }

    private fun updateOf(news: PublicationNews): PublicationUpdate? = when (news) {
        PublicationNews.NOTHING -> null
        PublicationNews.RETIRED -> PublicationUpdate.Retired(CONFORMANCE_DATASET)
        PublicationNews.UNREAD -> PublicationUpdate.Unreadable(CONFORMANCE_DATASET, "unsupported schema")
        else -> PublicationUpdate.Published(news.publication!!)
    }

    /** What the listener throws of a change before it is made, and once it is. */
    private var refuses: (QueryDatasetChange) -> Throwable? = { null }
    private var fails: (QueryDatasetChange) -> Throwable? = { null }

    private fun listened(vararg files: QueryDataset) = QueryDatasets(files.toList()).apply {
        listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) {
                    refuses(change)?.let { throw it }
                }

                override fun apply(change: QueryDatasetChange) {
                    fails(change)?.let { throw it }
                }
            },
        )
    }

    /** One incremental pass of [news]: what came of each update, by its name. */
    private fun PublicationApplier.follow(vararg news: PublicationNews): List<PublicationOutcome> {
        val outcomes = mutableListOf<PublicationOutcome>()
        pass(news.mapNotNull(::updateOf), complete = false) { update, outcome ->
            update.name.assert().isEqualTo(CONFORMANCE_DATASET)
            outcomes += outcome
        }
        return outcomes
    }

    private fun versions(applier: PublicationApplier): List<Int> = applier.publications.map { it.catalogVersion }

    private val removal = { change: QueryDatasetChange ->
        IllegalStateException("removal").takeIf { change is QueryDatasetChange.Removed }
    }

    @Test
    fun `what a copy holds should be the publications in force, each read back as the update it was saved of`() {
        val applier = PublicationApplier(listened())
        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)
        versions(applier).assert().containsExactly(1)
        applier.appliedCount.assert().isEqualTo(1)
        val first = applier.publications
        first.single().savedUpdate().assert().isEqualTo(updateOf(PublicationNews.V1))

        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.UNCHANGED)
        refuses = { IllegalStateException("refused") }
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.REFUSED)
        applier.publications.assert().isEqualTo(first)
        applier.appliedCount.assert().isEqualTo(1)

        // A publication withheld is in force; one that could not be read is saved as such, and counts for none.
        refuses = { null }
        applier.follow(PublicationNews.UNDECODABLE).assert().containsExactly(PublicationOutcome.WITHHELD)
        versions(applier).assert().containsExactly(2)
        applier.appliedCount.assert().isEqualTo(1)
        applier.publications.single().savedUpdate().assert().isEqualTo(updateOf(PublicationNews.UNDECODABLE))
        applier.follow(PublicationNews.UNREAD).assert().containsExactly(PublicationOutcome.WITHHELD)
        applier.appliedCount.assert().isZero()
        val unread = applier.publications.single().savedUpdate() as PublicationUpdate.Unreadable
        unread.name.assert().isEqualTo(CONFORMANCE_DATASET)
        unread.unavailable.assert().isEqualTo(PublicationApplier.UNREADABLE_PUBLICATION)
        // What is saved of one read back is the same: a restart does not change the copy.
        unread.saved().assert().isEqualTo(applier.publications.single())
        PublicationUpdate.Retired(CONFORMANCE_DATASET).saved().assert().isNull()
    }

    @Test
    fun `no copy should hold a dataset that is to leave, nor any full feed be due for it`() {
        val applier = PublicationApplier(listened())
        applier.follow(PublicationNews.V1)
        refuses = removal
        applier.follow(PublicationNews.RETIRED).assert().containsExactly(PublicationOutcome.OWED)
        versions(applier).assert().isEmpty()
        applier.awaitsPublication.assert().isFalse()
        refuses = { null }
        applier.follow().assert().containsExactly(PublicationOutcome.LEFT)

        applier.follow(PublicationNews.V1)
        refuses = { change -> removal(change) ?: IllegalStateException("put").takeIf { change.dataset.unavailable != null } }
        applier.follow(PublicationNews.UNDECODABLE).assert().containsExactly(PublicationOutcome.OWED)
        versions(applier).assert().isEmpty()
        applier.awaitsPublication.assert().isFalse()
        refuses = { null }
        applier.follow().assert().containsExactly(PublicationOutcome.WITHHELD)
        versions(applier).assert().containsExactly(2)
    }

    @Test
    fun `a full feed should be due while a publication is not committed`() {
        val applier = PublicationApplier(listened())
        listOf(PublicationNews.V1, PublicationNews.UNAVAILABLE, PublicationNews.UNREAD).forEach { news ->
            fails = { IllegalStateException("failed") }
            applier.follow(news).assert().describedAs("$news").containsExactly(PublicationOutcome.OWED)
            applier.awaitsPublication.assert().describedAs("$news").isTrue()
            versions(applier).assert().describedAs("$news").isEmpty()
            fails = { null }
            applier.follow()
            applier.awaitsPublication.assert().describedAs("$news").isFalse()
        }
    }

    @Test
    fun `an owed change should be told apart from the publication refused in the same pass, which stays listed`() {
        val applier = PublicationApplier(listened())
        applier.follow(PublicationNews.V1)
        fails = removal
        applier.follow(PublicationNews.RETIRED)
        applier.refused.assert().isEqualTo(mapOf(CONFORMANCE_DATASET to IllegalStateException::class.java.name))

        fails = { null }
        refuses = { change -> IllegalArgumentException("no such backend").takeIf { change !is QueryDatasetChange.Removed } }
        applier.follow(PublicationNews.V2).assert()
            .containsExactly(PublicationOutcome.REFUSED, PublicationOutcome.LEFT)
        applier.refused.assert().isEqualTo(mapOf(CONFORMANCE_DATASET to "no such backend"))
    }

    @Test
    fun `an error that is not fatal should be a refusal, and a cancellation or a fatal error should end the pass`() {
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        applier.follow(PublicationNews.V1)
        refuses = { NotImplementedError("not here") }
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.REFUSED)
        applier.refused.assert().isEqualTo(mapOf(CONFORMANCE_DATASET to "not here"))
        refuses = { null }
        applier.follow(PublicationNews.V1)
        applier.refused.assert().isEmpty()

        val cancelled = CancellationException("cancelled")
        val fatal = OutOfMemoryError("fatal")
        listOf(PublicationNews.V2, PublicationNews.UNAVAILABLE, PublicationNews.UNREAD, PublicationNews.RETIRED)
            .forEach { news ->
                refuses = { cancelled }
                assertThrows<CancellationException> { applier.follow(news) }.assert().describedAs("$news")
                    .isSameAs(cancelled)
                val holding = CancellationException("cancelled").apply { addSuppressed(fatal) }
                listOf(IllegalStateException("wrapped", fatal), holding).forEach { thrown ->
                    refuses = { thrown }
                    assertThrows<OutOfMemoryError> { applier.follow(news) }.assert()
                        .describedAs("$news: $thrown").isSameAs(fatal)
                }
                // Neither made nor owed.
                refuses = { null }
                applier.follow().assert().describedAs("$news").isEmpty()
                applier.refused.assert().describedAs("$news").isEmpty()
                datasets[CONFORMANCE_DATASET]!!.title.assert().describedAs("$news").isEqualTo(conformanceTitle(1))
            }
    }

    @Test
    fun `a dataset of the files should be left in place by the applier of a node without another precedence`() {
        val file = QueryDataset.of(CONFORMANCE_DATASET) {
            tenant("tenant_id")
            field("tenant_id") {}
        }
        val datasets = listened(file)
        val applier = PublicationApplier(datasets)
        listOf(PublicationNews.V1, PublicationNews.UNREAD).forEach { news ->
            applier.follow(news).assert().describedAs("$news").containsExactly(PublicationOutcome.SKIPPED)
        }
        applier.follow(PublicationNews.RETIRED).assert().containsExactly(PublicationOutcome.UNCHANGED)
        datasets[CONFORMANCE_DATASET].assert().isSameAs(file)
        applier.refused.assert().isEmpty()
    }

    @Test
    fun `updates that do not read should be equal whatever caused it`() {
        val update = PublicationUpdate.Unreadable(CONFORMANCE_DATASET, "why", cause = IllegalStateException("first"))
        val same = PublicationUpdate.Unreadable(CONFORMANCE_DATASET, "why", cause = IllegalStateException("second"))
        update.assert().isEqualTo(same)
        update.hashCode().assert().isEqualTo(same.hashCode())
        update.assert().isNotEqualTo(PublicationUpdate.Unreadable(CONFORMANCE_DATASET, "another"))
        update.toString().assert().contains("shop.orders", "why")
    }

    @Test
    fun `repeating an unavailable or unreadable publication corrects an older version put back externally`() {
        val v1Dataset = QueryDataset.of(CONFORMANCE_DATASET) {
            tenant("tenant_id")
            title(conformanceTitle(1))
            field("tenant_id") {}
        }
        listOf(
            PublicationNews.UNREAD to PublicationApplier.UNREADABLE_PUBLICATION,
            PublicationNews.UNAVAILABLE to "needs revision",
            PublicationNews.UNDECODABLE to PublicationApplier.UNREADABLE_PROTECTION,
        ).forEach { (news, expectedUnavailable) ->
            val datasets = listened()
            val applier = PublicationApplier(datasets)
            applier.follow(PublicationNews.V1)
            applier.follow(news)
            datasets[CONFORMANCE_DATASET]!!.unavailable.assert().describedAs("$news").isEqualTo(expectedUnavailable)

            // Another component writes a servable version back directly into QueryDatasets.
            datasets.put(v1Dataset)
            datasets[CONFORMANCE_DATASET]!!.unavailable.assert().isNull()

            // Repeating the same publication must restore the unavailable state instead of returning UNCHANGED.
            applier.follow(news)
            datasets[CONFORMANCE_DATASET]!!.unavailable.assert().describedAs("$news").isEqualTo(expectedUnavailable)
        }

        // Also when the unavailable dataset was dropped (listener refused unavailable).
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        applier.follow(PublicationNews.V1)
        refuses = { change ->
            IllegalStateException("no unavailable")
                .takeIf { change !is QueryDatasetChange.Removed && change.dataset.unavailable != null }
        }
        applier.follow(PublicationNews.UNREAD)
        datasets[CONFORMANCE_DATASET].assert().isNull()

        datasets.put(v1Dataset)
        datasets[CONFORMANCE_DATASET]!!.unavailable.assert().isNull()

        applier.follow(PublicationNews.UNREAD)
        datasets[CONFORMANCE_DATASET].assert().isNull()
    }

    /** The dataset titled as [version], put by another component than the applier. */
    private fun external(version: Int): QueryDataset = titled(conformanceTitle(version))

    private fun titled(title: String): QueryDataset = QueryDataset.of(CONFORMANCE_DATASET) {
        tenant("tenant_id")
        title(title)
        field("tenant_id") {}
    }

    @Test
    fun `an earlier version another put back should be replaced, whether the next pass lists the dataset or not`() {
        listOf(listOf(PublicationNews.V2), emptyList()).forEach { news ->
            val datasets = listened()
            val applier = PublicationApplier(datasets)
            applier.follow(PublicationNews.V2)
            datasets.put(external(1))
            applier.follow(*news.toTypedArray()).assert().describedAs("$news")
                .containsExactly(PublicationOutcome.SERVED)
            datasets[CONFORMANCE_DATASET]!!.title.assert().describedAs("$news").isEqualTo(conformanceTitle(2))
            applier.follow().assert().describedAs("$news").isEmpty()
        }

        // One withheld is so again though no pass lists it: shown unavailable, or not at all.
        val unavailable = { change: QueryDatasetChange ->
            IllegalStateException("no unavailable")
                .takeIf { change !is QueryDatasetChange.Removed && change.dataset.unavailable != null }
        }
        listOf<(QueryDatasetChange) -> Throwable?>({ null }, unavailable).forEach { refusing ->
            refuses = refusing
            val datasets = listened()
            val applier = PublicationApplier(datasets)
            applier.follow(PublicationNews.UNREAD)
            val withheld = datasets[CONFORMANCE_DATASET]?.unavailable
            datasets.put(external(1))
            applier.follow().assert().containsExactly(PublicationOutcome.WITHHELD)
            datasets[CONFORMANCE_DATASET]?.unavailable.assert().isEqualTo(withheld)
            datasets.all.filter { it.unavailable == null }.assert().isEmpty()
        }
    }

    @Test
    fun `a version another component put back should leave with a retired dataset whose file a listener refuses`() {
        val datasets = listened(titled("From File"))
        val applier = PublicationApplier(datasets, FileDatasets(datasets, DatasetPrecedence.CATALOG_FIRST))
        val file = { change: QueryDatasetChange ->
            IllegalStateException("file").takeIf { change.dataset.title == "From File" }
        }
        applier.follow(PublicationNews.V1)
        fails = file
        applier.follow(PublicationNews.RETIRED).assert().containsExactly(PublicationOutcome.OWED)
        datasets[CONFORMANCE_DATASET]!!.title.assert().isEqualTo("From File")

        fails = { null }
        refuses = file
        datasets.put(external(1))
        applier.follow().assert().containsExactly(PublicationOutcome.OWED)
        datasets[CONFORMANCE_DATASET].assert().isNull()
        applier.awaitsPublication.assert().isFalse()

        refuses = { null }
        applier.follow().assert().containsExactly(PublicationOutcome.LEFT)
        datasets[CONFORMANCE_DATASET]!!.title.assert().isEqualTo("From File")
    }

    @Test
    fun `a publication a listener refuses to serve again should be listed until it takes it, and no longer`() {
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        applier.follow(PublicationNews.V2)
        datasets.put(external(1))
        refuses = { IllegalStateException("not now") }
        applier.follow().assert().containsExactly(PublicationOutcome.OWED)
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.OWED)
        applier.refused.assert().isEqualTo(mapOf(CONFORMANCE_DATASET to "not now"))

        refuses = { null }
        applier.follow().assert().containsExactly(PublicationOutcome.SERVED)
        datasets[CONFORMANCE_DATASET]!!.title.assert().isEqualTo(conformanceTitle(2))
        applier.refused.assert().isEmpty()
    }

    @Test
    fun `a dataset its lineage has served as another should be taken for what was put`() {
        val datasets = listened()
        datasets.resolveLineage { it.withStorage(it.storage.deepCopy().put("resolved", true)) }
        val applier = PublicationApplier(datasets)
        mapOf(
            PublicationNews.V1 to PublicationOutcome.SERVED,
            PublicationNews.UNDECODABLE to PublicationOutcome.WITHHELD,
            PublicationNews.UNREAD to PublicationOutcome.WITHHELD,
        ).forEach { (news, outcome) ->
            applier.follow(news).assert().describedAs("$news").containsExactly(outcome)
            datasets[CONFORMANCE_DATASET]!!.storage.has("resolved").assert().describedAs("$news").isTrue()
            applier.follow(news).assert().describedAs("$news").containsExactly(PublicationOutcome.UNCHANGED)
            applier.follow().assert().describedAs("$news").isEmpty()
        }
    }

    @Test
    fun `concurrent external removal failing commit must not be treated as settled during reconcile`() {
        val datasets = QueryDatasets()
        val enteredCommit = java.util.concurrent.CountDownLatch(1)
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        var failCommit = true
        var blocking = false
        val removedCount = java.util.concurrent.atomic.AtomicInteger(0)
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (change is QueryDatasetChange.Removed) {
                        if (blocking) {
                            enteredCommit.countDown()
                            releaseCommit.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                        if (failCommit) error("commit failure")
                        removedCount.incrementAndGet()
                    }
                }
            },
        )
        val applier = PublicationApplier(datasets)
        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)

        blocking = true
        val externalRemover = Thread { datasets.remove(CONFORMANCE_DATASET) }.apply { start() }
        enteredCommit.await(5, java.util.concurrent.TimeUnit.SECONDS).assert().isTrue()

        val reconcileOutcomes = java.util.concurrent.atomic.AtomicReference<List<PublicationOutcome>>()
        val reconciler = Thread {
            val outcomes = mutableListOf<PublicationOutcome>()
            applier.pass(emptyList(), complete = true) { _, outcome -> outcomes += outcome }
            reconcileOutcomes.set(outcomes)
        }.apply { start() }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (reconciler.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.onSpinWait()
        }
        reconciler.state.assert().isEqualTo(Thread.State.BLOCKED)
        releaseCommit.countDown()
        externalRemover.join(5_000)
        reconciler.join(5_000)

        // Because stateOf synchronizes on datasets, reconciler observes the commit failure and keeps retrying.
        datasets.failedCommits.keys.assert().containsExactly(CONFORMANCE_DATASET)
        applier.refused.keys.assert().containsExactly(CONFORMANCE_DATASET)

        blocking = false
        failCommit = false
        applier.follow().assert().containsExactly(PublicationOutcome.LEFT)
        removedCount.get().assert().isEqualTo(1)
        datasets.failedCommits.assert().isEmpty()
        applier.refused.assert().isEmpty()
    }

    @Test
    fun `mutating storage on a derived dataset from the registry must not corrupt the applier baseline`() {
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.SERVED)
        val expectedTable = datasets[CONFORMANCE_DATASET]!!.storage["table"].asString()

        val tampered = datasets[CONFORMANCE_DATASET]!!.withUnavailable(null)
        tampered.storage.put("table", "wow_datasets.ds_shop_orders_v1")
        datasets.put(tampered)
        datasets[CONFORMANCE_DATASET]!!.storage["table"].asString().assert()
            .isEqualTo("wow_datasets.ds_shop_orders_v1")

        // Empty incremental pass detects the mutated storage and restores v2's table.
        applier.follow().assert().containsExactly(PublicationOutcome.SERVED)
        datasets[CONFORMANCE_DATASET]!!.storage["table"].asString().assert().isEqualTo(expectedTable)

        // Repeated full pass after another mutation also restores v2's table.
        val tamperedAgain = datasets[CONFORMANCE_DATASET]!!.withUnavailable(null)
        tamperedAgain.storage.put("table", "wow_datasets.ds_shop_orders_v1")
        datasets.put(tamperedAgain)
        val fullOutcomes = mutableListOf<PublicationOutcome>()
        applier.pass(listOfNotNull(updateOf(PublicationNews.V2)), complete = true) { _, outcome ->
            fullOutcomes += outcome
        }
        fullOutcomes.assert().containsExactly(PublicationOutcome.SERVED)
        datasets[CONFORMANCE_DATASET]!!.storage["table"].asString().assert().isEqualTo(expectedTable)
    }

    @Test
    fun `external removal followed by prepare refusal must not count or save an unfollowed publication`() {
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        fails = { IllegalStateException("commit failed") }
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.OWED)
        applier.appliedCount.assert().isZero()
        applier.publications.assert().isEmpty()

        fails = { null }
        datasets.remove(CONFORMANCE_DATASET).assert().isTrue()
        datasets.failedCommits.assert().isEmpty()

        refuses = { IllegalArgumentException("prepare refused") }
        applier.follow().assert().containsExactly(PublicationOutcome.OWED)
        applier.appliedCount.assert().isZero()
        applier.publications.assert().isEmpty()
        applier.refused.keys.assert().containsExactly(CONFORMANCE_DATASET)
    }

    @Test
    fun `external clean put or remove settles stale refusals and completed retirements on an empty pass`() {
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        fails = { IllegalStateException("commit failed") }
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.OWED)
        applier.refused.keys.assert().containsExactly(CONFORMANCE_DATASET)
        val installed = datasets.declaredOf(CONFORMANCE_DATASET)!!

        // External component re-puts the same declaration cleanly, clearing failedCommits.
        fails = { null }
        datasets.put(installed)
        datasets.failedCommits.assert().isEmpty()

        // Empty incremental pass must clear the stale refusal and count v2 as applied.
        applier.follow().assert().containsExactly(PublicationOutcome.UNCHANGED)
        applier.refused.assert().isEmpty()
        applier.appliedCount.assert().isEqualTo(1)

        // Same for a failed retirement settled externally: empty incremental pass clears refusal and drops Retired.
        fails = removal
        applier.follow(PublicationNews.RETIRED).assert().containsExactly(PublicationOutcome.OWED)
        applier.refused.keys.assert().containsExactly(CONFORMANCE_DATASET)
        fails = { null }
        datasets.remove(CONFORMANCE_DATASET).assert().isTrue()
        applier.follow().assert().containsExactly(PublicationOutcome.UNCHANGED)
        applier.refused.assert().isEmpty()
        applier.follow().assert().isEmpty()
    }

    @Test
    fun `an external write overtaking a catalog-first file restoration keeps the retirement owed`() {
        val file = titled("From File")
        val datasets = QueryDatasets(listOf(file))
        var hijackOnce = false
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (hijackOnce && change.dataset.title == "From File") {
                        hijackOnce = false
                        datasets.put(external(1))
                    }
                }
            },
        )
        val applier = PublicationApplier(datasets, FileDatasets(datasets, DatasetPrecedence.CATALOG_FIRST))
        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)

        hijackOnce = true
        applier.follow(PublicationNews.RETIRED).assert().containsExactly(PublicationOutcome.OWED)
        datasets[CONFORMANCE_DATASET]!!.title.assert().isEqualTo(conformanceTitle(1))

        applier.follow().assert().containsExactly(PublicationOutcome.LEFT)
        datasets[CONFORMANCE_DATASET]!!.title.assert().isEqualTo("From File")
        applier.follow().assert().isEmpty()
    }

    @Test
    fun `a fatal commit interruption on removal or put stays visible to the applier on later passes`() {
        val fatal = OutOfMemoryError("fatal-commit")
        var failFatal = false
        val removed = java.util.concurrent.atomic.AtomicInteger(0)
        val datasets = QueryDatasets()
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (failFatal) throw fatal
                }
            },
        )
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (change is QueryDatasetChange.Removed) removed.incrementAndGet()
                }
            },
        )
        val applier = PublicationApplier(datasets)

        // Fatal error during put commit: repeating the same publication retries and clears the failure.
        failFatal = true
        assertThrows<OutOfMemoryError> { applier.follow(PublicationNews.V1) }.assert().isSameAs(fatal)
        datasets.failedCommits.assert().isEqualTo(mapOf(CONFORMANCE_DATASET to OutOfMemoryError::class.java.name))
        failFatal = false
        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)
        datasets.failedCommits.assert().isEmpty()

        // Fatal error during external removal commit: full reconciliation retries removal for later listeners.
        failFatal = true
        assertThrows<OutOfMemoryError> { datasets.remove(CONFORMANCE_DATASET) }.assert().isSameAs(fatal)
        removed.get().assert().isZero()
        failFatal = false
        val outcomes = mutableListOf<PublicationOutcome>()
        applier.pass(emptyList(), complete = true) { _, outcome -> outcomes += outcome }
        outcomes.assert().containsExactly(PublicationOutcome.LEFT)
        removed.get().assert().isEqualTo(1)
        datasets.failedCommits.assert().isEmpty()
    }

    @Test
    fun `mutating a retained file-derived storage does not corrupt catalog-first file restoration`() {
        val file = QueryDataset.of(CONFORMANCE_DATASET) {
            tenant("tenant_id")
            title("From File")
            field("tenant_id") {}
            storage(me.ahoo.wow.spi.json.WowJson.mapper.createObjectNode().put("table", "file_table_a"))
        }
        val datasets = listened(file)
        datasets.resolveLineage { it.withStorage(it.storage.deepCopy().put("resolved", true)) }
        val retained = datasets[CONFORMANCE_DATASET]!!.withUnavailable(null)
        val applier = PublicationApplier(datasets, FileDatasets(datasets, DatasetPrecedence.CATALOG_FIRST))

        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)
        retained.storage.put("table", "tampered_table_b")

        applier.follow(PublicationNews.RETIRED).assert().containsExactly(PublicationOutcome.LEFT)
        datasets[CONFORMANCE_DATASET]!!.storage["table"].asString().assert().isEqualTo("file_table_a")
    }

    @Test
    fun `mutating registry storage to an invalid backend does not prevent withholding or skip other datasets`() {
        val datasets = listened()
        val applier = PublicationApplier(datasets)
        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)

        // Mutate the retained storage node with a blank backend that QueryDataset.init rejects.
        val tampered = datasets.declaredOf(CONFORMANCE_DATASET)!!
        tampered.storage.put(QueryDataset.STORAGE_BACKEND, "   ")

        val items = DatasetName.of("shop", "items")
        val itemsPub = PublicationNews.V1.publication!!.copy(
            name = "$items",
            dataset = items.name,
        )
        val outcomes = mutableListOf<Pair<DatasetName, PublicationOutcome>>()
        applier.pass(
            listOf(
                PublicationUpdate.Unreadable(CONFORMANCE_DATASET, "bad json"),
                PublicationUpdate.Published(itemsPub),
            ),
            complete = false,
        ) { update, outcome -> outcomes += update.name to outcome }

        outcomes.assert().containsExactly(
            CONFORMANCE_DATASET to PublicationOutcome.WITHHELD,
            items to PublicationOutcome.SERVED,
        )
        datasets[CONFORMANCE_DATASET]!!.unavailable.assert().isEqualTo(PublicationApplier.UNREADABLE_PUBLICATION)
        datasets[items]!!.unavailable.assert().isNull()
    }
}

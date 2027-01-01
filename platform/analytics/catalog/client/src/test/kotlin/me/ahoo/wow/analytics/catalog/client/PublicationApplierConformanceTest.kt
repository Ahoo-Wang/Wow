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
        val applier = PublicationApplier(datasets, FileDatasets(datasets.all, precedence))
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
    fun `what a copy holds should be the publications in force, and its revision move with them alone`() {
        val applier = PublicationApplier(listened())
        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.SERVED)
        versions(applier).assert().containsExactly(1)
        applier.appliedCount.assert().isEqualTo(1)
        applier.holds(PublicationNews.V1.publication!!).assert().isTrue()
        applier.holds(PublicationNews.V2.publication!!).assert().isFalse()
        val first = applier.revision

        applier.follow(PublicationNews.V1).assert().containsExactly(PublicationOutcome.UNCHANGED)
        refuses = { IllegalStateException("refused") }
        applier.follow(PublicationNews.V2).assert().containsExactly(PublicationOutcome.REFUSED)
        applier.revision.assert().isEqualTo(first)
        versions(applier).assert().containsExactly(1)

        // A publication withheld is in force; one that could not be read saves an unavailable placeholder so
        // catalog-first cold-start restarts do not resurrect local file datasets, while appliedCount stays zero.
        refuses = { null }
        applier.follow(PublicationNews.UNDECODABLE).assert().containsExactly(PublicationOutcome.WITHHELD)
        versions(applier).assert().containsExactly(2)
        applier.revision.assert().isGreaterThan(first)
        applier.follow(PublicationNews.UNREAD).assert().containsExactly(PublicationOutcome.WITHHELD)
        applier.publications.map { it.unavailable }.assert()
            .containsExactly(PublicationApplier.UNREADABLE_PUBLICATION)
        applier.appliedCount.assert().isZero()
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
                refuses = { IllegalStateException("wrapped", fatal) }
                assertThrows<OutOfMemoryError> { applier.follow(news) }.assert().describedAs("$news").isSameAs(fatal)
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
}

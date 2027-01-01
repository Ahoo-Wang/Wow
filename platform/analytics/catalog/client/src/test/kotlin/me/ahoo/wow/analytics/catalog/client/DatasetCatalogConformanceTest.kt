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

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasets
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A subscribing node, [DatasetCatalogSubscriber], is held to the table of every host of publications. */
class DatasetCatalogConformanceTest : PublicationConformance() {
    override fun host(datasets: QueryDatasets, catalogFirst: Boolean): PublicationHost = Node(
        datasets,
        if (catalogFirst) DatasetPrecedence.CATALOG_FIRST else DatasetPrecedence.FILE_FIRST,
    )

    private class Node(datasets: QueryDatasets, precedence: DatasetPrecedence) : PublicationHost {
        private var now = 1_000_000L
        private var news = PublicationNews.NOTHING

        /** Whether the catalog answers its full feed: one it refuses leaves the node with what changed. */
        private var answersFull = true
        private val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = Instant.ofEpochMilli(now)
        }
        private val subscriber = DatasetCatalogSubscriber(
            datasets = datasets,
            options = DatasetCatalogOptions(
                endpoint = "http://catalog",
                reconcileInterval = RECONCILE,
                precedence = precedence,
            ),
            launch = testCatalogLaunch,
            client = CatalogFeedClient { since -> answer(since) },
            clock = clock,
        )

        override val refused: Map<DatasetName, String> get() = subscriber.refused

        override fun read(news: PublicationNews, read: PublicationRead): Int {
            this.news = news
            answersFull = read == PublicationRead.COMPLETE
            now += if (read == PublicationRead.INCREMENTAL) POLL.toMillis() else RECONCILE.toMillis()
            return runBlocking { subscriber.sync() }
        }

        private fun answer(since: Long?): CatalogFeedReading.Read {
            // A publication not committed has the next poll ask for all, which no row but a complete read answers.
            if (since == null && !answersFull) throw IOException("returned HTTP 503")
            check(since == null || !answersFull) { "The node asked for the changes alone where all were due." }
            val published = when (news) {
                PublicationNews.RETIRED -> shopPublication(status = STATUS_RETIRED)
                else -> news.publication
            }
            return CatalogFeedReading.Read(
                feed = PublicationFeed(
                    cursor = now,
                    incremental = since != null,
                    datasets = listOfNotNull(published),
                ),
                unread = if (news == PublicationNews.UNREAD) {
                    listOf(UnreadPublication(CONFORMANCE_DATASET, "unsupported schema"))
                } else {
                    emptyList()
                },
            )
        }
    }

    private companion object {
        val POLL: Duration = Duration.ofSeconds(5)
        val RECONCILE: Duration = Duration.ofMinutes(5)
    }
}

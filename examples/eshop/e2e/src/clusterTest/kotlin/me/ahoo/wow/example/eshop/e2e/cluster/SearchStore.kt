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

package me.ahoo.wow.example.eshop.e2e.cluster

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.EventStream
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.example.eshop.catalog.api.EshopCatalogContract
import me.ahoo.wow.example.eshop.catalog.api.product.ProductStateView
import me.ahoo.wow.example.eshop.catalog.api.product.ProductStatus
import java.time.Duration

/**
 * The catalog's products on Elasticsearch beside MongoDB, on the mongo arm (the catalog's `search` profile): the
 * products' snapshots go to MongoDB, the store their commands load from and their state is read from, and to
 * Elasticsearch, which serves their snapshot and `events` queries (decision D329).
 *
 * - [served]: the products' snapshot and `events` queries answer from the Elasticsearch indices, which hold them.
 * - [outage]: with Elasticsearch scaled to zero, the products' commands and their states keep answering from MongoDB
 *   (the window of a price change and its state read, bounded by zero failures), while their snapshot and `events`
 *   queries do not. Once Elasticsearch is back, both find a product created during the outage: the snapshot copy and
 *   the events sink caught up from their checkpoints.
 */
class SearchStore(
    private val kube: Kube,
    private val network: PodNetwork,
    private val flows: ShopFlows,
    private val report: ClusterReport,
) {
    private val shop = flows.shop
    private var prices = 0

    fun served(): String {
        val listed = snapshots(listQuery { limit(LIST_LIMIT) }).map { it.ref.id }.toSet()
        check(listed.containsAll(Deployment.PRODUCTS.keys)) {
            "the product search lists $listed, not ${Deployment.PRODUCTS.keys}"
        }
        val mugEvents = events("mug")
        check(mugEvents.isNotEmpty()) { "the product events search returned no events for mug" }
        var counts = emptyMap<String, Int?>()
        flows.eventually("the products' documents counted on Elasticsearch", COUNTED, { "it counts $counts" }) {
            counts = INDICES.associateWith(::count)
            (counts[SNAPSHOT_INDEX] ?: 0) >= Deployment.PRODUCTS.size && (counts[EVENTS_INDEX] ?: 0) > 0
        }
        return "${listed.size} products found by their search, their events too, from Elasticsearch: $counts"
    }

    /**
     * The products' snapshot copy rebuilt from the log once its index was deleted, as Operate › Elasticsearch's
     * "Rebuild" says: the snapshot rebuild of every product the drill filed, sent as an employee (the catalog's
     * operational authorizer), then their documents counted. The events index has no rebuild a deployment can ask for
     * by a command, so its count is reported, not required.
     */
    fun rebuild(): String {
        val ids = Deployment.PRODUCTS.keys.joinToString(",") { "\"$it\"" }
        val rebuild = shop.post(
            "/eshop-catalog/product/wow.snapshot.rebuild-snapshot",
            """{"ids":[$ids]}""",
            Who.EMPLOYEE,
        )
        check(rebuild.status == ShopFlows.OK) {
            "the products' snapshot rebuild answered ${rebuild.status}: ${rebuild.body.take(BODY)}"
        }
        var counts = emptyMap<String, Int?>()
        flows.eventually("the products' snapshots counted on Elasticsearch again", CATCH_UP, { "it counts $counts" }) {
            counts = INDICES.associateWith(::count)
            (counts[SNAPSHOT_INDEX] ?: 0) >= Deployment.PRODUCTS.size
        }
        return "${Deployment.PRODUCTS.size} products' snapshots rebuilt on Elasticsearch: $counts"
    }

    fun outage(): String {
        flows.product(PROBE, "Search probe", "3.00")
        var downSnapshots = 0
        var downEvents = 0
        val window = Outages.measure(
            report,
            "scale Elasticsearch to zero and back",
            OUTAGE_BOUND,
            "a product's price change and its state",
            ::probe,
            settled = { found(DURING) },
            settleTimeout = CATCH_UP,
        ) {
            kube.require("scale", "statefulset/elasticsearch", "--replicas=0")
            flows.eventually("Elasticsearch gone", DOWN) { kube.pods("elasticsearch").isEmpty() }
            // Commands and states go on: a product created and published while the search is down.
            flows.product(DURING, "Made during the search outage", "4.00")
            check(flows.productState(DURING)?.status == ProductStatus.PUBLISHED) {
                "$DURING's state is not served from MongoDB while Elasticsearch is down"
            }
            downSnapshots = failureStatus { snapshots(listQuery { limit(LIST_LIMIT) }) }
            downEvents = failureStatus { events(PROBE) }
            kube.require("scale", "statefulset/elasticsearch", "--replicas=1")
            check(kube.awaitRollout("statefulset/elasticsearch", DOWN)) { "Elasticsearch did not come back" }
        }
        check(downSnapshots != ShopFlows.OK) { "the product search answered $downSnapshots with Elasticsearch down" }
        check(downEvents != ShopFlows.OK) { "the product events search answered $downEvents with Elasticsearch down" }
        check(snapshotsById(DURING).any { it.ref.id == DURING }) {
            "$DURING is not found by the product search after the outage"
        }
        return "commands and states served throughout (${window.failures} of ${window.probes} probes failed); " +
            "with Elasticsearch down the product search answered $downSnapshots, its events search $downEvents; " +
            "$DURING, made during the outage, found by both once it was back"
    }

    /** A price change of the probe product, and its state read back from MongoDB with that price. */
    private fun probe(): Boolean {
        val price = "${PROBE_BASE + prices++ % PRICES}.00"
        val changed = shop.post(
            "/eshop-catalog/product/$PROBE/change-product-price",
            """{"price":$price}""",
            Who.EMPLOYEE,
        )
        if (changed.status != ShopFlows.OK) return false
        val state = flows.productState(PROBE) ?: return false
        return state.price.compareTo(price.toBigDecimal()) == 0
    }

    internal fun snapshots(query: ListQuery): List<Snapshot<ProductStateView>> =
        shop.query(Who.EMPLOYEE) { snapshots<ProductStateView>().list(query).toList() }

    private fun snapshotsById(id: String): List<Snapshot<ProductStateView>> = snapshots(
        listQuery {
            filter { aggregateId(id) }
            limit(LIST_LIMIT)
        },
    )

    internal fun events(id: String): List<EventStream> = shop.query(Who.EMPLOYEE) {
        events(EshopCatalogContract.Product.TYPE)
            .list(
                listQuery {
                    filter { aggregateId(id) }
                    limit(LIST_LIMIT)
                },
            )
            .toList()
    }

    internal fun found(id: String): Boolean =
        runCatching { snapshotsById(id).any { it.ref.id == id } }.getOrDefault(false) &&
            runCatching { events(id).any { it.ref.id == id } }.getOrDefault(false)

    private fun failureStatus(call: () -> Any): Int = try {
        call()
        ShopFlows.OK
    } catch (problem: WowProblemException) {
        problem.status
    }

    /**
     * The documents of [index] as a search counts them (`_count`), from the shop's probe pod; null when it does not
     * answer one. Not `_cat/indices`: its `docs.count` is the primary copy's last refresh, and a copy that has served
     * no search for 30 s skips its scheduled refreshes (Elasticsearch's `index.search.idle.after`), so it can stay
     * short of documents written minutes before. A search on such a copy refreshes it first.
     */
    private fun count(index: String): Int? =
        COUNT.find(network.elasticsearch("insider", "elasticsearch", ELASTICSEARCH, "/$index/_count"))
            ?.groupValues?.get(1)?.toInt()

    private companion object {
        const val ELASTICSEARCH = 9200
        const val PROBE = "search-probe"
        const val DURING = "search-outage-1"
        const val LIST_LIMIT = 100
        const val SNAPSHOT_INDEX = "eshop_wow_snapshot__eshop_catalog__product"
        const val EVENTS_INDEX = "eshop_wow_events__eshop_catalog__product"
        const val PROBE_BASE = 3
        const val PRICES = 5
        const val BODY = 600
        val INDICES = listOf(SNAPSHOT_INDEX, EVENTS_INDEX)
        val COUNT = Regex("\"count\"\\s*:\\s*(\\d+)")

        /** Commands and states must never wait on the search: no probe may fail. */
        val OUTAGE_BOUND: Duration = Duration.ZERO
        val DOWN: Duration = Duration.ofMinutes(3)
        val CATCH_UP: Duration = Duration.ofMinutes(5)

        /** A count is at most a refresh interval (1 s) behind the writes: the bound only spares a slow answer. */
        val COUNTED: Duration = Duration.ofSeconds(30)
    }
}

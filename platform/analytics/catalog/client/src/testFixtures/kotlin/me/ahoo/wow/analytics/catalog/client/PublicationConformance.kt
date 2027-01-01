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
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/** The dataset every row is of, `shop.orders`. */
val CONFORMANCE_DATASET: DatasetName = DatasetName.of("shop", "orders")

/** The title of [version] of the dataset, which tells what of it is shown: a host publishes each version with it. */
fun conformanceTitle(version: Int): String = "orders v$version"

private fun ordersPublication(version: Int): Publication = Publication(
    name = CONFORMANCE_DATASET.toString(),
    context = CONFORMANCE_DATASET.context,
    dataset = CONFORMANCE_DATASET.name,
    title = conformanceTitle(version),
    schema = PublicationSchema(mapOf("tenant_id" to PublicationField(), "note" to PublicationField())),
    scope = PublicationScope(tenant = "tenant_id"),
    storage = PublicationStorage(backend = "clickhouse", table = "wow_datasets.ds_shop_orders_v$version"),
    catalogVersion = version,
)

/** What a catalog says of the dataset, as the [publication] a feed has of it; null for what is no such publication. */
enum class PublicationNews(val publication: Publication? = null) {
    V1(ordersPublication(1)),
    V2(ordersPublication(2)),
    V3(ordersPublication(3)),

    /** Version 2, which the catalog serves no more. */
    UNAVAILABLE(ordersPublication(2).copy(status = "NEEDS_REVISION", unavailable = "needs revision")),

    /** Version 2, whose protection a node cannot read. */
    UNDECODABLE(
        ordersPublication(2).copy(
            accessSources = listOf(
                PublicationAccessSource(
                    alias = "o",
                    context = "shop",
                    aggregate = "order",
                    policyMode = "declarative",
                    policyRule = "{}",
                ),
            ),
        ),
    ),

    /** Version 2, which a node reads no publication of. */
    UNREAD,

    RETIRED,

    /** The dataset is not mentioned. */
    NOTHING,
}

/** How a host reads the news. */
enum class PublicationRead {
    /** What changed alone: a dataset it does not mention is as it was. */
    INCREMENTAL,

    /** What changed alone, where every dataset was due and could not be read. */
    FULL_REFUSED,

    /** Every dataset: one it does not mention is gone. */
    COMPLETE,
}

/** What keeps a node's datasets in step with a catalog's publications, and is held to [PublicationConformance]. */
interface PublicationHost {
    /** Why each dataset listed is not served as published. */
    val refused: Map<DatasetName, String>

    /** Has the host read [news], by [read]; the changes it says it applied. */
    fun read(news: PublicationNews, read: PublicationRead): Int
}

/**
 * What becomes of a publication that a listener of the node's datasets refuses before it is served, or fails to commit
 * once it is: one table for every host of publications. Each row starts from version 1, served and followed.
 *
 * Whatever a row says, after each of its steps an unavailable or unreadable newest publication leaves no earlier version
 * served, a dataset that is retired or gone is not the catalog's any more, and a listener that hinders nothing holds
 * exactly what the datasets show.
 */
abstract class PublicationConformance {
    /** Whether the host has the `catalog-first` precedence; the rows that need it are left out of one without. */
    protected open val servesCatalogFirst: Boolean = true

    /** A host over [datasets], those of the dataset files now, whose publications replace them when [catalogFirst]. */
    protected abstract fun host(datasets: QueryDatasets, catalogFirst: Boolean): PublicationHost

    /**
     * When a listener stands in the way of a change: before it is made, or once it is, where a cancellation it throws
     * is a failure like any other.
     */
    private enum class Phase { PREPARE, COMMIT, COMMIT_CANCELLED }

    /** The phases a change is made in, which the listener has yet to follow. */
    private val madePhases = listOf(Phase.COMMIT, Phase.COMMIT_CANCELLED)

    /** The changes a listener stands in the way of. */
    private enum class Kind(val matches: (QueryDatasetChange) -> Boolean) {
        PUT({ it !is QueryDatasetChange.Removed }),
        PUT_UNAVAILABLE({ PUT.matches(it) && it.dataset.unavailable != null }),
        PUT_SERVABLE({ PUT.matches(it) && it.dataset.unavailable == null }),
        PUT_V2({ PUT.matches(it) && it.dataset.title == conformanceTitle(2) }),
        PUT_V3({ PUT.matches(it) && it.dataset.title == conformanceTitle(3) }),
        PUT_FILE({ PUT.matches(it) && it.dataset.title == FILE_TITLE }),
        REMOVAL({ it is QueryDatasetChange.Removed }),
    }

    private data class Hindrance(val phase: Phase, val kind: Kind)

    private infix fun Phase.of(kind: Kind): Set<Hindrance> = setOf(Hindrance(this, kind))

    /** What the datasets show under the name, by the title of what is served. */
    private enum class Shown(val title: String? = null) {
        V1(conformanceTitle(1)),
        V2(conformanceTitle(2)),
        V3(conformanceTitle(3)),
        FILE(FILE_TITLE),
        UNAVAILABLE,
        ABSENT,
    }

    /** One read, and what is to be after it: [failed] says that a listener has yet to follow the last change made. */
    private data class Step(
        val news: PublicationNews,
        val shown: Shown,
        val changes: Int,
        val read: PublicationRead,
        val hindered: Set<Hindrance>,
        val refused: Boolean,
        val failed: Boolean,
    )

    private class Row(val name: String, val catalogFirst: Boolean, val steps: List<Step>)

    private fun step(
        news: PublicationNews,
        shown: Shown,
        changes: Int,
        read: PublicationRead = PublicationRead.INCREMENTAL,
        hindered: Set<Hindrance> = emptySet(),
        refused: Boolean = false,
    ) = Step(news, shown, changes, read, hindered, refused, failed = false)

    /** A step whose change [hindered] keeps a listener from following: no change applied, and listed as such. */
    private fun unfollowed(
        news: PublicationNews,
        shown: Shown,
        hindered: Set<Hindrance>,
        read: PublicationRead = PublicationRead.INCREMENTAL,
    ) = Step(news, shown, changes = 0, read = read, hindered = hindered, refused = true, failed = true)

    private fun row(name: String, vararg steps: Step, catalogFirst: Boolean = false): Row {
        val first = step(PublicationNews.V1, Shown.V1, changes = 1, read = PublicationRead.COMPLETE)
        return Row(if (catalogFirst) "catalog-first: $name" else name, catalogFirst, listOf(first) + steps)
    }

    private fun rows(): List<Row> =
        servable() + madePhases.flatMap(::uncommitted) + WITHHELD.flatMap(::withheld) + leaving() +
            Phase.entries.flatMap(::replaced) + madePhases.flatMap(::unavailableReplaced) + restored() +
            Phase.entries.map(::neitherRestoredNorGone) + WITHHELD.map(::restoredAfterWithheld)

    private fun servable(): List<Row> = listOf(
        row(
            "a publication is served until a complete read mentions it no more",
            step(PublicationNews.V2, Shown.V2, 1),
            step(PublicationNews.NOTHING, Shown.V2, 0),
            step(PublicationNews.NOTHING, Shown.ABSENT, 1, PublicationRead.COMPLETE),
        ),
        row(
            "a publication refused leaves the one before it served",
            step(PublicationNews.V2, Shown.V1, 0, hindered = Phase.PREPARE of Kind.PUT, refused = true),
            step(PublicationNews.NOTHING, Shown.V1, 0, refused = true),
            step(PublicationNews.V1, Shown.V1, 0),
            step(PublicationNews.V2, Shown.V2, 1),
        ),
    )

    /** What becomes of a publication that is made, and that a listener does not follow in [phase]. */
    private fun uncommitted(phase: Phase): List<Row> {
        val uncommitted = phase of Kind.PUT
        return listOf(
            row(
                "a publication not committed in $phase is put again until it is",
                unfollowed(PublicationNews.V2, Shown.V2, uncommitted),
                unfollowed(PublicationNews.NOTHING, Shown.V2, uncommitted),
                unfollowed(PublicationNews.NOTHING, Shown.V2, uncommitted, PublicationRead.FULL_REFUSED),
                step(PublicationNews.NOTHING, Shown.V2, 1),
                step(PublicationNews.NOTHING, Shown.V2, 0),
            ),
            row(
                "a publication not committed in $phase leaves once it is retired",
                unfollowed(PublicationNews.V2, Shown.V2, uncommitted),
                step(PublicationNews.RETIRED, Shown.ABSENT, 1),
                step(PublicationNews.NOTHING, Shown.ABSENT, 0),
            ),
            row(
                "a publication not committed in $phase leaves once a complete read mentions it no more",
                unfollowed(PublicationNews.V2, Shown.V2, uncommitted),
                step(PublicationNews.NOTHING, Shown.ABSENT, 1, PublicationRead.COMPLETE),
                step(PublicationNews.NOTHING, Shown.ABSENT, 0),
            ),
            row(
                "a publication not committed in $phase is put again while the one after it is refused",
                unfollowed(PublicationNews.V2, Shown.V2, uncommitted),
                step(PublicationNews.V3, Shown.V2, 1, hindered = Phase.PREPARE of Kind.PUT_V3, refused = true),
                step(PublicationNews.V3, Shown.V2, 0, hindered = Phase.PREPARE of Kind.PUT_V3, refused = true),
                step(PublicationNews.V3, Shown.V3, 1),
            ),
        )
    }

    /** What becomes of [news], a version 2 that no node can query, after version 1. */
    private fun withheld(news: PublicationNews): List<Row> {
        // The reason a node withholds it for is listed; one the catalog says is unavailable is served as published.
        val listed = news != PublicationNews.UNAVAILABLE
        val unavailableRefused = Phase.PREPARE of Kind.PUT_UNAVAILABLE
        val served = listOf(
            row(
                "$news is served unavailable until a servable one",
                step(news, Shown.UNAVAILABLE, 1, refused = listed),
                step(news, Shown.UNAVAILABLE, 0, refused = listed),
                step(PublicationNews.V3, Shown.V3, 1),
            ),
            row(
                "$news refused unavailable is not served until a servable one",
                step(news, Shown.ABSENT, 1, hindered = unavailableRefused, refused = true),
                step(news, Shown.ABSENT, 0, hindered = unavailableRefused, refused = true),
                step(PublicationNews.NOTHING, Shown.ABSENT, 0, refused = true),
                step(PublicationNews.V3, Shown.V3, 1),
            ),
        )
        val madeAgain = QUIET.flatMap { quiet ->
            val neither = Phase.entries.map { phase ->
                val hindered = unavailableRefused + (phase of Kind.REMOVAL)
                row(
                    "$news refused unavailable, its removal hindered in $phase, is removed again by $quiet reads",
                    unfollowed(news, Shown.ABSENT, hindered),
                    unfollowed(PublicationNews.NOTHING, Shown.ABSENT, hindered, quiet),
                    step(PublicationNews.NOTHING, Shown.ABSENT, 1, quiet, unavailableRefused, refused = true),
                    step(PublicationNews.NOTHING, Shown.ABSENT, 0, refused = true),
                )
            }
            val uncommitted = madePhases.map { phase ->
                val hindered = phase of Kind.PUT
                row(
                    "$news not committed in $phase is put again by $quiet reads",
                    unfollowed(news, Shown.UNAVAILABLE, hindered),
                    unfollowed(PublicationNews.NOTHING, Shown.UNAVAILABLE, hindered, quiet),
                    step(PublicationNews.NOTHING, Shown.UNAVAILABLE, 1, quiet, refused = listed),
                    step(PublicationNews.NOTHING, Shown.UNAVAILABLE, 0, refused = listed),
                )
            }
            neither + uncommitted
        }
        return served + madeAgain
    }

    /** How a dataset leaves: it is retired, or a complete read mentions it no more. */
    private val gone = listOf(
        PublicationNews.RETIRED to PublicationRead.INCREMENTAL,
        PublicationNews.NOTHING to PublicationRead.COMPLETE,
    )

    private fun leaving(): List<Row> {
        val hindered = gone.flatMap { (news, read) ->
            Phase.entries.flatMap { phase ->
                PublicationRead.entries.map { quiet ->
                    val removal = phase of Kind.REMOVAL
                    row(
                        "$news by a $read read, hindered in $phase, is removed again by $quiet reads",
                        unfollowed(news, Shown.ABSENT, removal, read),
                        unfollowed(PublicationNews.NOTHING, Shown.ABSENT, removal, quiet),
                        step(PublicationNews.NOTHING, Shown.ABSENT, 1, quiet),
                        step(PublicationNews.NOTHING, Shown.ABSENT, 0),
                    )
                }
            }
        }
        return hindered + row(
            "a dataset retired is gone until it is published again",
            step(PublicationNews.RETIRED, Shown.ABSENT, 1),
            step(PublicationNews.RETIRED, Shown.ABSENT, 0),
            step(PublicationNews.V2, Shown.V2, 1),
        )
    }

    /** What becomes of a removal a listener hindered in [phase] as the publications after it come. */
    private fun replaced(phase: Phase): List<Row> {
        val removal = phase of Kind.REMOVAL
        val putRefused = Phase.PREPARE of Kind.PUT
        val drops = WITHHELD.map { news ->
            row(
                "$news to drop, hindered in $phase, is dropped while every publication after it is refused",
                unfollowed(news, Shown.ABSENT, (Phase.PREPARE of Kind.PUT_UNAVAILABLE) + removal),
                unfollowed(PublicationNews.V3, Shown.ABSENT, putRefused + removal),
                step(PublicationNews.V3, Shown.ABSENT, 1, hindered = putRefused, refused = true),
                step(PublicationNews.V3, Shown.ABSENT, 0, hindered = putRefused, refused = true),
                step(PublicationNews.NOTHING, Shown.ABSENT, 0, refused = true),
                step(PublicationNews.V3, Shown.V3, 1),
            )
        }
        return drops + listOf(
            row(
                "a removal hindered in $phase is made while every publication after it is refused",
                unfollowed(PublicationNews.RETIRED, Shown.ABSENT, removal),
                unfollowed(PublicationNews.V2, Shown.ABSENT, putRefused + removal),
                step(PublicationNews.V2, Shown.ABSENT, 1, hindered = putRefused, refused = true),
                step(PublicationNews.V2, Shown.ABSENT, 0, hindered = putRefused, refused = true),
                step(PublicationNews.NOTHING, Shown.ABSENT, 0, refused = true),
                step(PublicationNews.V2, Shown.V2, 1),
            ),
            row(
                "a removal hindered in $phase is not made once a publication is shown, though not committed",
                unfollowed(PublicationNews.RETIRED, Shown.ABSENT, removal),
                unfollowed(PublicationNews.V2, Shown.V2, Phase.COMMIT of Kind.PUT),
                step(PublicationNews.NOTHING, Shown.V2, 1),
                step(PublicationNews.NOTHING, Shown.V2, 0),
            ),
        )
    }

    private fun unavailableReplaced(phase: Phase): List<Row> = WITHHELD.map { news ->
        val servableRefused = Phase.PREPARE of Kind.PUT_SERVABLE
        row(
            "$news not committed in $phase is put again while every publication after it is refused",
            unfollowed(news, Shown.UNAVAILABLE, phase of Kind.PUT),
            unfollowed(PublicationNews.V3, Shown.UNAVAILABLE, servableRefused + (phase of Kind.PUT_UNAVAILABLE)),
            step(PublicationNews.V3, Shown.UNAVAILABLE, 1, hindered = servableRefused, refused = true),
            step(PublicationNews.V3, Shown.UNAVAILABLE, 0, hindered = servableRefused, refused = true),
            step(PublicationNews.V3, Shown.V3, 1),
        )
    }

    /** What becomes of a dataset file's dataset that the catalog's replaced, once that one leaves. */
    private fun restored(): List<Row> {
        val fileRefused = Phase.PREPARE of Kind.PUT_FILE
        val hindered = gone.flatMap { (news, read) ->
            PublicationRead.entries.flatMap { quiet ->
                val uncommitted = madePhases.map { phase ->
                    val unfollowedFile = phase of Kind.PUT_FILE
                    row(
                        "$news by a $read read shows the file's, not committed in $phase, which $quiet reads put again",
                        unfollowed(news, Shown.FILE, unfollowedFile, read),
                        unfollowed(PublicationNews.NOTHING, Shown.FILE, unfollowedFile, quiet),
                        // Shown already, the file's dataset stays, though a listener takes it no more.
                        unfollowed(PublicationNews.NOTHING, Shown.FILE, fileRefused, quiet),
                        step(PublicationNews.NOTHING, Shown.FILE, 1, quiet),
                        step(PublicationNews.NOTHING, Shown.FILE, 0),
                        catalogFirst = true,
                    )
                }
                uncommitted + row(
                    "$news by a $read read leaves nothing while the file's is refused, which $quiet reads put again",
                    step(news, Shown.ABSENT, 0, read, fileRefused, refused = true),
                    step(PublicationNews.NOTHING, Shown.ABSENT, 0, quiet, fileRefused, refused = true),
                    step(PublicationNews.NOTHING, Shown.FILE, 1, quiet),
                    step(PublicationNews.NOTHING, Shown.FILE, 0),
                    catalogFirst = true,
                )
            }
        }
        return hindered + listOf(
            row(
                "the file's dataset is served again whenever the catalog's leaves",
                step(PublicationNews.RETIRED, Shown.FILE, 1),
                step(PublicationNews.NOTHING, Shown.FILE, 0),
                step(PublicationNews.V2, Shown.V2, 1),
                step(PublicationNews.NOTHING, Shown.FILE, 1, PublicationRead.COMPLETE),
                catalogFirst = true,
            ),
            row(
                "the file's dataset is put again while every publication after it is refused",
                step(PublicationNews.RETIRED, Shown.ABSENT, 0, hindered = fileRefused, refused = true),
                step(PublicationNews.V2, Shown.ABSENT, 0, hindered = Phase.PREPARE of Kind.PUT, refused = true),
                step(PublicationNews.V2, Shown.FILE, 1, hindered = Phase.PREPARE of Kind.PUT_V2, refused = true),
                step(PublicationNews.NOTHING, Shown.FILE, 0, refused = true),
                step(PublicationNews.V2, Shown.V2, 1),
                catalogFirst = true,
            ),
        )
    }

    private fun neitherRestoredNorGone(phase: Phase): Row {
        val fileRefused = Phase.PREPARE of Kind.PUT_FILE
        return row(
            "the catalog's dataset leaves though the file's is refused and its removal hindered in $phase",
            unfollowed(PublicationNews.RETIRED, Shown.ABSENT, fileRefused + (phase of Kind.REMOVAL)),
            step(PublicationNews.NOTHING, Shown.ABSENT, 0, hindered = fileRefused, refused = true),
            step(PublicationNews.NOTHING, Shown.FILE, 1),
            catalogFirst = true,
        )
    }

    private fun restoredAfterWithheld(news: PublicationNews): Row = row(
        "$news keeps the file's dataset from being served until it is retired",
        step(news, Shown.ABSENT, 1, hindered = Phase.PREPARE of Kind.PUT_UNAVAILABLE, refused = true),
        step(PublicationNews.RETIRED, Shown.FILE, 1),
        catalogFirst = true,
    )

    /** A listener such as a gateway: it holds the datasets whose changes it followed, and hinders those of [hindered]. */
    private class Follower(datasets: Collection<QueryDataset>) : QueryDatasetListener {
        val held: MutableMap<DatasetName, QueryDataset> = datasets.associateByTo(HashMap()) { it.name }
        var hindered: Set<Hindrance> = emptySet()

        private fun hinders(change: QueryDatasetChange, phase: Phase): Boolean =
            hindered.any { it.phase == phase && it.kind.matches(change) }

        override fun validate(change: QueryDatasetChange) = check(!hinders(change, Phase.PREPARE)) { "refused" }

        override fun apply(change: QueryDatasetChange) {
            if (hinders(change, Phase.COMMIT_CANCELLED)) throw CancellationException("cancelled")
            check(!hinders(change, Phase.COMMIT)) { "failed" }
            val dataset = change.dataset
            if (change is QueryDatasetChange.Removed) held.remove(dataset.name) else held[dataset.name] = dataset
        }
    }

    private fun shownOf(dataset: QueryDataset?): Shown = when {
        dataset == null -> Shown.ABSENT
        dataset.unavailable != null -> Shown.UNAVAILABLE
        else -> Shown.entries.single { it.title == dataset.title }
    }

    /** What the datasets may show while [newest] is the newest word on the dataset, whatever hinders it. */
    private fun allowedOf(newest: PublicationNews): Collection<Shown> = when (newest) {
        PublicationNews.UNAVAILABLE, PublicationNews.UNDECODABLE, PublicationNews.UNREAD ->
            listOf(Shown.UNAVAILABLE, Shown.ABSENT)
        PublicationNews.RETIRED -> listOf(Shown.FILE, Shown.ABSENT)
        else -> Shown.entries
    }

    private fun assertRow(row: Row) {
        val file = QueryDataset.of(CONFORMANCE_DATASET) {
            tenant("tenant_id")
            title(FILE_TITLE)
            field("tenant_id") {}
        }
        val datasets = QueryDatasets(if (row.catalogFirst) listOf(file) else emptyList())
        val hindering = Follower(datasets.all).also { datasets.listen(it) }
        val following = Follower(datasets.all).also { datasets.listen(it) }
        val host = host(datasets, row.catalogFirst)
        var newest = PublicationNews.NOTHING
        row.steps.forEachIndexed { index, step ->
            val at = "step $index of '${row.name}': $step"
            hindering.hindered = step.hindered
            host.read(step.news, step.read).assert().describedAs("changes at $at").isEqualTo(step.changes)
            newest = when {
                step.news != PublicationNews.NOTHING -> step.news
                step.read == PublicationRead.COMPLETE -> PublicationNews.RETIRED
                else -> newest
            }

            val shown = shownOf(datasets[CONFORMANCE_DATASET])
            val registered = datasets.all.associateBy { it.name }
            (shown in allowedOf(newest)).assert().describedAs("$shown while the newest is $newest, at $at").isTrue()
            following.held.assert()
                .describedAs("what a listener that hinders nothing holds at $at")
                .isEqualTo(registered)

            shown.assert().describedAs("shown at $at").isEqualTo(step.shown)
            (CONFORMANCE_DATASET in host.refused).assert().describedAs("refused at $at").isEqualTo(step.refused)
            (CONFORMANCE_DATASET in datasets.failedCommits).assert().describedAs("failed at $at").isEqualTo(step.failed)
            if (!step.failed) {
                hindering.held.assert().describedAs("what the listener followed at $at").isEqualTo(registered)
            }
        }
    }

    private fun runs(row: Row): Boolean = servesCatalogFirst || !row.catalogFirst

    @TestFactory
    fun `every publication should be applied, refused, and made again as the table says`(): List<DynamicTest> =
        rows().filter(::runs).map { row -> DynamicTest.dynamicTest(row.name) { assertRow(row) } }

    @Test
    fun `no row should be left out but the catalog-first ones of a host without that precedence`() {
        val leftOut = rows().filterNot(::runs)
        leftOut.all { it.catalogFirst }.assert().isTrue()
        leftOut.isEmpty().assert().isEqualTo(servesCatalogFirst)
    }

    private companion object {
        const val FILE_TITLE = "From File"

        /** The publications that no node can query. */
        val WITHHELD = listOf(PublicationNews.UNAVAILABLE, PublicationNews.UNDECODABLE, PublicationNews.UNREAD)

        /** The reads that say nothing of a dataset they do not mention. */
        val QUIET = listOf(PublicationRead.INCREMENTAL, PublicationRead.FULL_REFUSED)
    }
}

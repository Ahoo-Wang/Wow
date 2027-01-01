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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

/** A publication of the catalog's feed this node could not read: the dataset it names, and why (#10158). */
internal data class UnreadPublication(val name: DatasetName, val reason: String)

/**
 * The catalog's publication feed, each publication read on its own (#10158): one that does not read as a [Publication]
 * (a value of another type, a `null` where the catalog writes none) is kept by the dataset it names, to be refused
 * under that name, and the rest of the feed goes on. One that names no dataset (a blank or missing context or dataset)
 * is logged, left out and counted ([Read.unnamed]). What the feed says of itself (its channel, its cursor, whether it is
 * incremental and its list of datasets) is read as a whole: an answer that leaves any of it out is not the catalog's,
 * whatever its HTTP status, and says nothing of the datasets.
 */
internal object CatalogFeedReading {
    private val logger = KotlinLogging.logger {}

    /**
     * Tree-only reader backed by `SafeNumberJsonFactory` (via [WowJson.peerReaderBuilder]) with strict duplicate-key
     * detection so an overflowing float exponent on Jackson 3.2 throws a [JacksonException] instead of leaking a raw
     * [NumberFormatException] (#11491) and duplicate JSON members (such as conflicting `next` fields) are refused
     * instead of silently taking the last value. Never used for `treeToValue` or `readValue`: deserialization into
     * [PublicationFeed] and [Publication] stays on the strict [WowJson.mapper] so unknown-enum tolerance never enters
     * catalog decoding.
     */
    private val treeReader: ObjectReader = WowJson.peerReaderBuilder()
        .build()
        .reader()
        .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)

    /** Parses raw JSON bytes into a [JsonNode] tree with safe-number and duplicate-key protection (#11491). */
    internal fun readTree(body: ByteArray): JsonNode = treeReader.readTree(body)

    /**
     * A feed of the publications that read, those that did not, and the number of those that name no dataset ([unnamed]):
     * an answer, full or incremental, with one of them is no copy to save, and a full one does not say which datasets
     * are gone.
     */
    data class Read(
        val feed: PublicationFeed,
        val unread: List<UnreadPublication> = emptyList(),
        val unnamed: Int = 0,
    ) {
        /** Refuses an answer for another channel than [channel], or in part when all was asked for ([full]). */
        fun requireAnswer(channel: String, full: Boolean) {
            check(feed.channel == channel) { "The analytics catalog's feed is of another channel than '$channel'." }
            check(!full || !feed.incremental) {
                "The analytics catalog's feed is incremental, where the node asked for every dataset."
            }
        }
    }

    fun read(body: ByteArray): Read {
        val root = try {
            readTree(body)
        } catch (unreadable: JacksonException) {
            throw IllegalStateException(
                "The analytics catalog's publication feed could not be read (${parseFailureReason(unreadable)}).",
            )
        }
        check(root is ObjectNode) { "The analytics catalog's publication feed is no JSON object." }
        val publications = root.get(DATASETS)
        // A feed whose list is no list says nothing of its datasets: the sync fails, and nothing is removed.
        check(
            publications != null && publications.isArray
        ) { "The analytics catalog's feed holds no list of datasets." }
        val envelope = root.deepCopy().apply { remove(DATASETS) }
        val feed = try {
            WowJson.mapper.treeToValue(envelope, PublicationFeed::class.java)
        } catch (unreadable: JacksonException) {
            throw IllegalStateException(
                "The analytics catalog's feed envelope could not be read (${parseFailureReason(unreadable)}).",
            )
        }
        requireEnvelope(root)
        val readable = ArrayList<Publication>()
        val unread = ArrayList<UnreadPublication>()
        var unnamed = 0
        publications.forEach { node ->
            val name = nameOf(node)
            if (name == null) {
                logger.warn { "A publication of the analytics catalog's feed names no dataset; it is left out." }
                unnamed++
                return@forEach
            }
            when (val read = publicationOf(node)) {
                is Publication -> readable += read
                // A retirement is taken whatever else it holds: the name leaves the node.
                else -> if (node.text(STATUS) == STATUS_RETIRED) {
                    readable += Publication(
                        "${name.context}.${name.name}",
                        name.context,
                        name.name,
                        status = STATUS_RETIRED,
                    )
                } else {
                    unread += UnreadPublication(name, read.toString())
                }
            }
        }
        return Read(feed.copy(datasets = readable), unread, unnamed)
    }

    /** Refuses the feed [root] when it does not state what the catalog writes of every feed, each in its own type. */
    private fun requireEnvelope(root: ObjectNode) {
        check(!root.text(CHANNEL).isNullOrBlank()) { "The analytics catalog's feed names no channel." }
        check(root.get(CURSOR)?.isIntegralNumber == true) { "The analytics catalog's feed holds no cursor." }
        check(root.get(INCREMENTAL)?.isBoolean == true) {
            "The analytics catalog's feed does not say whether it is incremental."
        }
        val next = root.get(NEXT)
        check(next != null && (next.isNull || !root.text(NEXT).isNullOrBlank())) {
            "The analytics catalog's feed does not say whether a page follows."
        }
    }

    /**
     * Combines paginated [pages] of one feed sync into a single atomic [Read]. Where the same dataset appears on more
     * than one page (as a publication, a retirement, or an unread entry), the later page supersedes the earlier one;
     * entries within a single page stay as read. The combined `cursor` is the minimum across pages so no concurrent
     * change is missed by the next incremental poll, `unnamed` is summed, and `next` is cleared.
     */
    fun whole(pages: List<Read>): Read {
        require(pages.isNotEmpty()) { "At least one feed page is required." }
        if (pages.size == 1) {
            val only = pages.single()
            return only.copy(feed = only.feed.copy(next = null))
        }
        val seenInLaterPages = HashSet<DatasetName>()
        val datasetsByPage = ArrayList<List<Publication>>(pages.size)
        val unreadByPage = ArrayList<List<UnreadPublication>>(pages.size)
        for (index in pages.lastIndex downTo 0) {
            val page = pages[index]
            datasetsByPage += page.feed.datasets.filter { it.datasetName !in seenInLaterPages }
            unreadByPage += page.unread.filter { it.name !in seenInLaterPages }
            page.feed.datasets.forEach { seenInLaterPages += it.datasetName }
            page.unread.forEach { seenInLaterPages += it.name }
        }
        val datasets = ArrayList<Publication>()
        for (index in datasetsByPage.lastIndex downTo 0) {
            datasets.addAll(datasetsByPage[index])
        }
        val unread = ArrayList<UnreadPublication>()
        for (index in unreadByPage.lastIndex downTo 0) {
            unread.addAll(unreadByPage[index])
        }
        val first = pages.first().feed
        return Read(
            feed = first.copy(
                cursor = pages.minOf { it.feed.cursor },
                datasets = datasets,
                next = null,
            ),
            unread = unread,
            unnamed = pages.sumOf { it.unnamed },
        )
    }

    /** The dataset [node] names: its context and its dataset, each a valid [DatasetName] segment. */
    private fun nameOf(node: JsonNode): DatasetName? {
        val context = node.text("context")?.takeIf(String::isNotBlank) ?: return null
        val dataset = node.text("dataset")?.takeIf(String::isNotBlank) ?: return null
        return datasetNameOrNull(context, dataset)
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()

    /** [node] as a publication, or why it is none. */
    private fun publicationOf(node: JsonNode): Any = try {
        when {
            holdsNullItem(node) -> "a list of it holds null"
            !hasValidStatus(node) -> "unsupported publication status"
            else -> WowJson.mapper.treeToValue(node, Publication::class.java)
        }
    } catch (unreadable: JacksonException) {
        parseFailureReason(unreadable)
    }

    /** Whether [node] leaves out its `status` or holds one of the statuses a publication has. */
    private fun hasValidStatus(node: JsonNode): Boolean = !node.has(STATUS) || node.text(STATUS) in VALID_STATUSES

    /** Whether a list at any depth of [node] holds `null`, which the catalog never writes and no publication reads. */
    private fun holdsNullItem(node: JsonNode): Boolean =
        node.isArray && node.any { it.isNull } || node.isContainer && node.any(::holdsNullItem)

    /** The list of publications, of a feed and of the copy a node saves alike. */
    internal const val DATASETS = "datasets"
    private const val CHANNEL = "channel"
    private const val CURSOR = "cursor"
    private const val INCREMENTAL = "incremental"
    private const val NEXT = "next"
    private const val STATUS = "status"
    private val VALID_STATUSES = setOf(STATUS_PUBLISHED, STATUS_NEEDS_REVISION, STATUS_RETIRED)
}

/** The status of a publication that serves its dataset. */
internal const val STATUS_PUBLISHED: String = "PUBLISHED"

/** The status of a publication whose dataset's next version awaits a revision. */
internal const val STATUS_NEEDS_REVISION: String = "NEEDS_REVISION"

/** The status of a publication that withdraws its dataset. */
internal const val STATUS_RETIRED: String = "RETIRED"

/**
 * Value-free parse failure diagnostic: delegates to [AccessRuleJson.parseFailureReason] so feed, LKG and policy rule
 * parsing share one value-free format.
 */
@OptIn(WowSpi::class)
internal fun parseFailureReason(failure: Throwable): String = AccessRuleJson.parseFailureReason(failure)

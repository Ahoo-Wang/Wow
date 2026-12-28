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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** A publication of the catalog's feed this node could not read: the dataset it names, and why (#10158). */
internal data class UnreadPublication(val name: DatasetName, val reason: String)

/**
 * The catalog's publication feed, each publication read on its own (#10158): one that does not read as a [Publication]
 * (a value of another type, a `null` where the catalog writes none) is kept by the dataset it names, to be refused
 * under that name, and the rest of the feed goes on. One that names no dataset (a blank or missing context or dataset)
 * is logged and left out. What the feed says of itself (its channel and cursor) is read as a whole.
 */
internal object CatalogFeedReading {
    private val logger = KotlinLogging.logger {}

    /**
     * Tree-only reader backed by `SafeNumberJsonFactory` (via [WowJson.peerReaderBuilder]) so an overflowing float
     * exponent on Jackson 3.2 throws a [JacksonException] instead of leaking a raw [NumberFormatException] (#11491).
     * Never used for `treeToValue` or `readValue`: deserialization into [PublicationFeed] and [Publication] stays on
     * the strict [WowJson.mapper] so unknown-enum tolerance never enters catalog decoding.
     */
    private val treeMapper: JsonMapper = WowJson.peerReaderBuilder().build()

    /** Parses raw JSON bytes into a [JsonNode] tree with `SafeNumberJsonFactory` protection (#11491). */
    internal fun readTree(body: ByteArray): JsonNode = treeMapper.readTree(body)

    /** A feed of the publications that read, and those that did not. */
    data class Read(
        val feed: PublicationFeed,
        val unread: List<UnreadPublication> = emptyList(),
    )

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
            publications == null || publications.isArray
        ) { "The analytics catalog's feed holds no list of datasets." }
        val envelope = root.deepCopy().apply { remove(DATASETS) }
        val feed = try {
            WowJson.mapper.treeToValue(envelope, PublicationFeed::class.java)
        } catch (unreadable: JacksonException) {
            throw IllegalStateException(
                "The analytics catalog's feed envelope could not be read (${parseFailureReason(unreadable)}).",
            )
        }
        val readable = ArrayList<Publication>()
        val unread = ArrayList<UnreadPublication>()
        publications?.forEach { node ->
            val name = nameOf(node)
            if (name == null) {
                logger.warn { "A publication of the analytics catalog's feed names no dataset; it is left out." }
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
        return Read(feed.copy(datasets = readable), unread)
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

    private const val DATASETS = "datasets"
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
 * Value-free parse failure diagnostic: names only the exception class and, when a [JacksonException] carries a known
 * token stream location, the line/column or offset — never raw parser messages or payload snippets.
 */
internal fun parseFailureReason(failure: Throwable): String {
    val name = failure.javaClass.name
    val location = (failure as? JacksonException)?.location ?: return name
    val position = when {
        location.lineNr > 0 && location.columnNr > 0 -> "line ${location.lineNr}, column ${location.columnNr}"
        location.lineNr > 0 -> "line ${location.lineNr}"
        location.columnNr > 0 -> "column ${location.columnNr}"
        location.byteOffset >= 0L -> "byte offset ${location.byteOffset}"
        location.charOffset >= 0L -> "char offset ${location.charOffset}"
        else -> return name
    }
    return "$name at $position"
}

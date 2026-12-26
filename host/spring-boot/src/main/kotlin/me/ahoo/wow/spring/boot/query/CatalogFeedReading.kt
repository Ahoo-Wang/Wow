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

package me.ahoo.wow.spring.boot.query

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** A publication of the catalog's feed this node could not read: the dataset it names, and why (#10158). */
internal data class UnreadPublication(val name: AggregateType, val reason: String)

/**
 * The catalog's publication feed, each publication read on its own (#10158): one that does not read as a descriptor
 * (a value of another type, a `null` where the catalog writes none) is kept by the dataset it names, to be refused
 * under that name, and the rest of the feed goes on. One that names no dataset (a blank or missing context or dataset)
 * is logged and left out. What the feed says of itself (its channel and cursor) is read as a whole, as before.
 */
internal object CatalogFeedReading {
    private val logger = KotlinLogging.logger {}

    /** A feed of the publications that read, and those that did not. */
    data class Read(
        val feed: CatalogDatasetPublications.Feed,
        val unread: List<UnreadPublication> = emptyList(),
    )

    fun read(body: ByteArray): Read {
        val root = try {
            WowJson.mapper.readTree(body)
        } catch (unreadable: JacksonException) {
            throw IllegalStateException(
                "The analytics catalog's publication feed could not be read (${parseFailureReason(unreadable)}).",
            )
        }
        check(root is ObjectNode) { "The analytics catalog's publication feed is no JSON object." }
        val publications = root.get(DATASETS)
        // A feed whose list is no list says nothing of its datasets: the sync fails, as before, and nothing is removed.
        check(
            publications == null || publications.isArray
        ) { "The analytics catalog's feed holds no list of datasets." }
        val envelope = root.deepCopy().apply { remove(DATASETS) }
        val feed = try {
            WowJson.mapper.treeToValue(envelope, CatalogDatasetPublications.Feed::class.java)
        } catch (unreadable: JacksonException) {
            throw IllegalStateException(
                "The analytics catalog's feed envelope could not be read (${parseFailureReason(unreadable)}).",
            )
        }
        val readable = ArrayList<CatalogDatasetPublications.Descriptor>()
        val unread = ArrayList<UnreadPublication>()
        publications?.forEach { publication ->
            val name = nameOf(publication)
            if (name == null) {
                logger.warn { "A publication of the analytics catalog's feed names no dataset; it is left out." }
                return@forEach
            }
            when (val read = descriptorOf(publication)) {
                is CatalogDatasetPublications.Descriptor -> readable += read
                // A retirement is taken whatever else it holds: the name leaves the node.
                else -> if (publication.text("status") == CatalogDatasetPublications.STATUS_RETIRED) {
                    readable += CatalogDatasetPublications.Descriptor(
                        "${name.context}.${name.name}",
                        name.context,
                        name.name,
                        status = CatalogDatasetPublications.STATUS_RETIRED,
                    )
                } else {
                    unread += UnreadPublication(name, read.toString())
                }
            }
        }
        return Read(feed.copy(datasets = readable), unread)
    }

    /** The dataset [publication] names: its context and its dataset, each a string that is not blank. */
    private fun nameOf(publication: JsonNode): AggregateType? {
        val context = publication.text("context")?.takeIf(String::isNotBlank) ?: return null
        val dataset = publication.text("dataset")?.takeIf(String::isNotBlank) ?: return null
        return AggregateType(context, dataset)
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()

    /** [publication] as a descriptor, or why it is none. */
    private fun descriptorOf(publication: JsonNode): Any = try {
        when {
            holdsNullItem(publication) -> "a list of it holds null"
            !hasValidStatus(publication) -> "unsupported publication status"
            else -> WowJson.mapper.treeToValue(publication, CatalogDatasetPublications.Descriptor::class.java)
        }
    } catch (unreadable: JacksonException) {
        parseFailureReason(unreadable)
    }

    /** Whether [publication]'s optional `status` field is omitted or one of the known publication statuses. */
    private fun hasValidStatus(publication: JsonNode): Boolean {
        val status = publication.get(STATUS) ?: return true
        return status.isString && status.stringValue() in VALID_STATUSES
    }

    /** Whether a list at any depth of [node] holds `null`, which the catalog never writes and no descriptor reads. */
    private fun holdsNullItem(node: JsonNode): Boolean =
        node.isArray && node.any { it.isNull } || node.isContainer && node.any(::holdsNullItem)

    private const val DATASETS = "datasets"
    private const val STATUS = "status"
    private val VALID_STATUSES = setOf(
        CatalogDatasetPublications.STATUS_PUBLISHED,
        CatalogDatasetPublications.STATUS_NEEDS_REVISION,
        CatalogDatasetPublications.STATUS_RETIRED,
    )
}

/**
 * Value-free parse failure diagnostic: names only the exception class and, when a [JacksonException] carries a known
 * token stream location, the line/column or offset — never raw parser messages or payload snippets.
 */
internal fun parseFailureReason(failure: Throwable): String =
    CatalogDatasetPublications.parseFailureReason(failure)

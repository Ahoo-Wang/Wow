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

package me.ahoo.wow.mongo.ledger

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import org.bson.Document
import org.bson.conversions.Bson

/**
 * How a document of the failure ledger holds whether its entry parks the aggregate, and what it keeps besides, or once
 * the parking ended ([ParkedAggregate.parked]): [PARKED] in every document, [SKIPPED] and [AWAITED] only in one that
 * skipped or awaits something, [HELD_THROUGH] only in one told of an entry its parking holds back. The two in the middle
 * are written whole; a member this version does not know is passed over.
 */
internal object MongoLedgerRemains {
    /** Whether the entry parks its aggregate, a boolean every document has. */
    const val PARKED = "parked"

    /** What was skipped: the first ordinal and the last sequence. */
    const val SKIPPED = "skipped"
    private const val FROM = "from"
    private const val THROUGH = "through"

    /**
     * What is awaited: an execution's version and retries, the commands without a receipt, the last one answered, left
     * out when there is none, and the versions an operator skipped (`skippedVersions`) or displaced/absorbed while
     * parked (`coveredVersions`), each left out when empty.
     */
    const val AWAITED = "awaited"
    private const val VERSION = "version"
    private const val RETRIES = "retries"
    private const val AUTOMATIC = "automatic"
    private const val COMMANDS = "commands"
    private const val RECEIPT = "receipt"
    private const val PARTITION = "partition"
    private const val POSITION = "position"
    private const val INCARNATION = "incarnation"
    private const val SKIPPED_VERSIONS = "skippedVersions"
    private const val COVERED_VERSIONS = "coveredVersions"

    /** The last sequence held back behind the parking, a long. */
    const val HELD_THROUGH = "held_through"

    /** The entries that park their aggregate: what a listing, a count and a hold see. */
    val IS_PARKED: Bson = Filters.eq(PARKED, true)

    /** Raises [HELD_THROUGH] to [through], or sets it where the document has none; a higher one stays. */
    fun heldThrough(through: Long): Bson = Updates.max(HELD_THROUGH, through)

    /** Adds to [fields], a document to insert, what [entry] holds besides its parking. */
    fun appendTo(fields: Document, entry: ParkedAggregate) {
        fields.append(PARKED, entry.parked)
        entry.skipped?.let { fields.append(SKIPPED, documentOf(it)) }
        entry.awaited?.let { fields.append(AWAITED, documentOf(it)) }
        entry.heldThrough?.let { fields.append(HELD_THROUGH, it) }
    }

    /** What an update from [before] to [after] changes of it. */
    fun updates(before: ParkedAggregate, after: ParkedAggregate): List<Bson> = buildList {
        if (before.parked != after.parked) add(Updates.set(PARKED, after.parked))
        if (before.skipped != after.skipped) add(setOrUnset(SKIPPED, after.skipped?.let { documentOf(it) }))
        if (before.awaited != after.awaited) add(setOrUnset(AWAITED, after.awaited?.let { documentOf(it) }))
        if (before.heldThrough != after.heldThrough) add(setOrUnset(HELD_THROUGH, after.heldThrough))
    }

    fun skippedOf(document: Document): SkippedRange? = document.get(SKIPPED, Document::class.java)?.let {
        SkippedRange(from = it.getLong(FROM), through = it.getLong(THROUGH))
    }

    fun awaitedOf(document: Document): AwaitedReceipts? = document.get(AWAITED, Document::class.java)?.let {
        AwaitedReceipts(
            version = it.getInteger(VERSION),
            retries = it.getInteger(RETRIES),
            automatic = it.getBoolean(AUTOMATIC),
            commands = it.getList(COMMANDS, String::class.java).toSet(),
            receipt = it.get(RECEIPT, Document::class.java)?.let(::markOf),
            skippedVersions = it.getList(SKIPPED_VERSIONS, Int::class.javaObjectType).orEmpty().toSet(),
            coveredVersions = it.getList(COVERED_VERSIONS, Int::class.javaObjectType).orEmpty().toSet(),
        )
    }

    private fun setOrUnset(field: String, value: Any?): Bson =
        if (value == null) Updates.unset(field) else Updates.set(field, value)

    private fun documentOf(skipped: SkippedRange): Document =
        Document(FROM, skipped.from).append(THROUGH, skipped.through)

    /** [awaited] as a document: its commands and versions in order, so equal values are equal documents. */
    private fun documentOf(awaited: AwaitedReceipts): Document {
        val document = Document(VERSION, awaited.version)
            .append(RETRIES, awaited.retries)
            .append(AUTOMATIC, awaited.automatic)
            .append(COMMANDS, awaited.commands.sorted())
        awaited.receipt?.let { document.append(RECEIPT, documentOf(it)) }
        if (awaited.skippedVersions.isNotEmpty()) document.append(SKIPPED_VERSIONS, awaited.skippedVersions.sorted())
        if (awaited.coveredVersions.isNotEmpty()) document.append(COVERED_VERSIONS, awaited.coveredVersions.sorted())
        return document
    }

    private fun documentOf(mark: ReceiptMark): Document {
        val document = Document(PARTITION, mark.partition).append(POSITION, mark.position)
        mark.incarnation?.let { document.append(INCARNATION, it) }
        return document
    }

    private fun markOf(document: Document): ReceiptMark = ReceiptMark(
        partition = document.getInteger(PARTITION),
        position = document.getLong(POSITION),
        incarnation = document.getString(INCARNATION),
    )
}

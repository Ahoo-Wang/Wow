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

package me.ahoo.wow.mongo.reservation

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.bson.Document
import org.bson.conversions.Bson

/**
 * MongoDB BSON filters, aggregation pipelines, and document mappers for [MongoReservationStore].
 */
internal object MongoReservationQueries {
    const val PREFIX = "wow_reservation"
    const val ID_FIELD = "_id"
    const val T = "t"
    const val N = "n"
    const val K = "k"
    const val TENANT_ID = "tenant_id"
    const val KEY_DIGEST = "key_digest"

    /** What a release candidate stored a key as, instead of [KEY_DIGEST]: its text. */
    const val KEY_TEXT = "key"
    const val NATURAL = "\$natural"

    /** The aggregate holding the key, `{tenant_id, id}`. */
    const val OWNER = "aggregate"
    const val ID = "id"
    const val OWNER_TENANT_ID = "$OWNER.$TENANT_ID"
    const val OWNER_ID = "$OWNER.$ID"
    const val EXPIRES_AT = "expires_at"
    const val HOLDS = "holds"
    const val ATTEMPT = "attempt"
    const val REQUEST_ID = "request_id"
    const val HOLD_ATTEMPT = "$HOLDS.$ATTEMPT"

    /** The expiry of a reservation a release left without holds, about to be deleted: pending and expired. */
    const val RELEASED = 0L
    const val VERSION = "version"

    fun requireOwnType(scope: ReservationScope, owner: AggregateRef) =
        require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }

    /**
     * The key's document: its `_id`, and the shard key's tenant and digest, so a write routes to one shard and an
     * upsert inserts all three. Refuses a text that is no digest.
     */
    fun keyFilter(scope: ReservationScope, digest: String): Bson {
        ReservationKey.requireDigest(digest)
        return Filters.and(
            Filters.eq(ID_FIELD, Document(T, scope.tenantId).append(N, scope.namespace).append(K, digest)),
            Filters.eq(TENANT_ID, scope.tenantId),
            Filters.eq(KEY_DIGEST, digest),
        )
    }

    fun ownerFilter(owner: AggregateRef): Bson = Filters.and(
        Filters.eq(OWNER_TENANT_ID, owner.tenantId),
        Filters.eq(OWNER_ID, owner.id),
    )

    /**
     * Filter matching only a document that `confirm` must actually modify: the owner's document while pending, at a
     * lower/missing version, or still holding attempts at `<= version`; or another owner's expired pending document.
     */
    fun needsConfirmFilter(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
        now: Long,
    ): Bson = Filters.and(
        keyFilter(scope, digest),
        Filters.or(
            Filters.and(
                ownerFilter(owner),
                Filters.or(
                    Filters.ne(EXPIRES_AT, null),
                    Filters.lt(VERSION, version),
                    Filters.eq(VERSION, null),
                    Filters.elemMatch(HOLDS, Filters.lte(VERSION, version)),
                ),
            ),
            Filters.lte(EXPIRES_AT, now),
        ),
    )

    fun Reservation.alreadyConfirmed(owner: AggregateRef, version: Int): Boolean =
        this.owner == owner &&
            confirmed &&
            this.version >= version &&
            holds.none { it.attempt.version <= version }

    /**
     * Pipeline update for `takeOver`: another owner replaces `aggregate` and `holds` with its own; the same owner
     * leaves `aggregate` and every existing hold's extra fields untouched, merging the renewed hold's known fields into
     * its existing element or appending it when not present.
     */
    fun takeOverPipeline(owner: AggregateRef, expired: Reservation, hold: ReservationHold): List<Document> {
        if (owner != expired.owner) {
            return listOf(
                Document(
                    "\$set",
                    Document(OWNER, ownerDocument(owner))
                        .append(EXPIRES_AT, hold.expiresAt)
                        .append(HOLDS, listOf(holdLiteral(hold)))
                        .append(VERSION, ReservationStore.UNVERSIONED),
                ),
            )
        }
        val earlierHolds = Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>()))
        val attemptId = literal(hold.attempt.id)
        val holding = Document(
            "\$in",
            listOf(attemptId, Document("\$map", Document("input", earlierHolds).append("in", "\$\$this.$ATTEMPT"))),
        )
        val renewed = Document(
            "\$map",
            Document("input", earlierHolds).append(
                "in",
                cond(
                    Document("\$eq", listOf("\$\$this.$ATTEMPT", attemptId)),
                    Document("\$mergeObjects", listOf("\$\$this", holdLiteral(hold))),
                    "\$\$this",
                ),
            ),
        )
        val added = Document("\$concatArrays", listOf(earlierHolds, listOf(holdLiteral(hold))))
        return listOf(
            Document(
                "\$set",
                Document(EXPIRES_AT, hold.expiresAt)
                    .append(HOLDS, cond(holding, renewed, added))
                    .append(VERSION, ReservationStore.UNVERSIONED),
            ),
        )
    }

    fun takePipeline(owner: AggregateRef, hold: ReservationHold): List<Document> {
        val sameOwner = sameOwner(owner)
        val confirmedBySame = Document("\$and", listOf(sameOwner, Document("\$eq", listOf("$$EXPIRES_AT", null))))
        val earlierHolds = Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>()))
        val attemptId = literal(hold.attempt.id)
        val holding = Document(
            "\$in",
            listOf(attemptId, Document("\$map", Document("input", earlierHolds).append("in", "\$\$this.$ATTEMPT"))),
        )
        // An attempt that holds the key already keeps its place, with the later of its expiries.
        val renewed = Document(
            "\$map",
            Document("input", earlierHolds).append(
                "in",
                cond(
                    Document("\$eq", listOf("\$\$this.$ATTEMPT", attemptId)),
                    Document(
                        "\$mergeObjects",
                        listOf(
                            "\$\$this",
                            Document(EXPIRES_AT, Document("\$max", listOf("\$\$this.$EXPIRES_AT", hold.expiresAt))),
                        ),
                    ),
                    "\$\$this",
                ),
            ),
        )
        val added = Document("\$concatArrays", listOf(earlierHolds, listOf(holdLiteral(hold))))
        return listOf(
            Document(
                "\$set",
                Document(OWNER, ownerDocument(owner))
                    .append(
                        EXPIRES_AT,
                        cond(
                            confirmedBySame,
                            null,
                            // The owner's pending one, live or expired, keeps the later expiry; a new one has none.
                            Document("\$max", listOf("$$EXPIRES_AT", hold.expiresAt)),
                        ),
                    )
                    // The owner's reservation, confirmed or pending, keeps its earlier holds and gains this one: an
                    // earlier attempt may have committed with the key, and a release by an earlier fact leaves the key
                    // to a later attempt; a new one has none.
                    .append(HOLDS, cond(holding, renewed, added)),
            ),
        )
    }

    /**
     * Removes [attempt]'s hold and puts a pending reservation's expiry back to that of the holds left in one atomic
     * update; a confirmed reservation keeps no expiry, and one left without holds is deleted next.
     */
    fun abandonPipeline(attempt: ReservationAttempt): List<Document> {
        val left = Document(
            "\$filter",
            Document("input", "$$HOLDS")
                .append("cond", Document("\$ne", listOf("\$\$this.$ATTEMPT", literal(attempt.id)))),
        )
        return listOf(
            Document("\$set", Document(HOLDS, left)),
            Document(
                "\$set",
                Document(
                    EXPIRES_AT,
                    cond(
                        Document(
                            "\$or",
                            listOf(
                                Document("\$eq", listOf("$$EXPIRES_AT", null)),
                                Document("\$eq", listOf(Document("\$size", "$$HOLDS"), 0)),
                            ),
                        ),
                        "$$EXPIRES_AT",
                        Document("\$max", "$$HOLDS.$EXPIRES_AT"),
                    ),
                ),
            ),
        )
    }

    /**
     * The owner's reservation confirmed at the greater of its version and [version]: of the owner's own, the holds of
     * attempts at later versions stay; another owner's expired pending one is taken without holds.
     */
    fun confirmPipeline(owner: AggregateRef, version: Int): List<Document> {
        val later = Document(
            "\$filter",
            Document("input", Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>())))
                .append("cond", Document("\$gt", listOf("\$\$this.$VERSION", version))),
        )
        return listOf(
            Document(
                "\$set",
                Document(OWNER, ownerDocument(owner))
                    .append(EXPIRES_AT, null)
                    .append(HOLDS, cond(sameOwner(owner), later, emptyList<Any>()))
                    // A pending reservation has none, so only the owner's own confirmed one keeps a greater version.
                    .append(VERSION, Document("\$max", listOf(Document("\$ifNull", listOf("$$VERSION", 0)), version))),
            ),
        )
    }

    fun releasePipeline(version: Int): List<Document> {
        val later = Document(
            "\$filter",
            Document("input", Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>())))
                .append("cond", Document("\$gt", listOf("\$\$this.$VERSION", version))),
        )
        return listOf(
            Document("\$set", Document(HOLDS, later)),
            Document(
                "\$set",
                Document(
                    EXPIRES_AT,
                    cond(
                        Document("\$eq", listOf(Document("\$size", "$$HOLDS"), 0)),
                        RELEASED,
                        Document("\$ifNull", listOf("$$EXPIRES_AT", Document("\$max", "$$HOLDS.$EXPIRES_AT"))),
                    ),
                ).append(VERSION, ReservationStore.UNVERSIONED),
            ),
        )
    }

    /**
     * Matches `holds` projected to the four fields this version knows (`attempt`, `request_id`, `version`,
     * `expires_at`), in order, so extra fields a later version added to a hold do not break CAS matching.
     */
    fun knownHoldsFilter(expected: List<ReservationHold>): Bson {
        val projected = Document(
            "\$map",
            Document("input", Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>())))
                .append(
                    "in",
                    Document(ATTEMPT, "\$\$this.$ATTEMPT")
                        .append(REQUEST_ID, "\$\$this.$REQUEST_ID")
                        .append(VERSION, "\$\$this.$VERSION")
                        .append(EXPIRES_AT, "\$\$this.$EXPIRES_AT"),
                ),
        )
        return Filters.expr(Document("\$eq", listOf(projected, expected.map(::holdLiteral))))
    }

    fun reservationOf(scope: ReservationScope, digest: String, document: Document): Reservation {
        val owner = document.get(OWNER, Document::class.java)
        return Reservation(
            scope = scope,
            digest = digest,
            owner = scope.type.ref(owner.getString(TENANT_ID), owner.getString(ID)),
            expiresAt = document.getLong(EXPIRES_AT),
            holds = document.getList(HOLDS, Document::class.java).orEmpty().map(::holdOf),
            version = document.getInteger(VERSION) ?: ReservationStore.UNVERSIONED,
        )
    }

    /** A string in a pipeline that is never read as a field path, whatever it starts with. */
    private fun literal(value: String) = Document("\$literal", value)

    /** The owner's fields in a pipeline, literal whatever they start with. */
    private fun ownerDocument(owner: AggregateRef) = Document(TENANT_ID, literal(owner.tenantId))
        .append(ID, literal(owner.id))

    private fun cond(condition: Any, then: Any?, otherwise: Any?) =
        Document("\$cond", listOf(condition, then, otherwise))

    /** Whether the document is [owner]'s, in a pipeline. */
    private fun sameOwner(owner: AggregateRef) = Document(
        "\$and",
        listOf(
            Document("\$eq", listOf("$$OWNER_TENANT_ID", literal(owner.tenantId))),
            Document("\$eq", listOf("$$OWNER_ID", literal(owner.id))),
        ),
    )

    /** [hold]'s subdocument in a pipeline, its strings literal whatever they start with. */
    private fun holdLiteral(hold: ReservationHold) = Document(ATTEMPT, literal(hold.attempt.id))
        .append(REQUEST_ID, literal(hold.attempt.requestId))
        .append(VERSION, hold.attempt.version)
        .append(EXPIRES_AT, hold.expiresAt)

    private fun holdOf(document: Document) = ReservationHold(
        ReservationAttempt(
            document.getString(ATTEMPT),
            document.getString(REQUEST_ID),
            document.getInteger(VERSION),
        ),
        document.getLong(EXPIRES_AT),
    )
}

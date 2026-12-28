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

package me.ahoo.wow.mongo.query

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.backend.CursorKey
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.KeysetPlan
import org.bson.Document
import org.bson.RawBsonDocument
import org.bson.codecs.DocumentCodec
import org.bson.conversions.Bson
import org.bson.types.Decimal128
import java.math.BigDecimal

/**
 * Cursor positions as the raw BSON of `{values: [...]}`: every scalar keeps its BSON type, so a keyset condition
 * compares a `Decimal128` sort key against exactly the value the row held. Only BSON scalars a
 * snapshot document holds decode; anything else is not a position this backend wrote.
 */
internal object MongoCursorCodec : CursorPositionCodec {
    private const val VALUES = "values"
    private val documentCodec = DocumentCodec()

    override fun encode(position: CursorPosition): ByteArray {
        val values = position.values
        require(values.size <= Sort.MAX_FIELDS && values.all(Any?::isMongoCursorScalar)) {
            "Cursor values must be BSON scalar values."
        }
        val raw = RawBsonDocument(Document(VALUES, values), documentCodec)
        val buffer = raw.byteBuffer.asNIO()
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    override fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition {
        require(keys.size in 1..Sort.MAX_FIELDS)
        val document = RawBsonDocument(payload).decode(documentCodec)
        require(VALUES in document)
        val values = document[VALUES] as? List<*> ?: throw IllegalArgumentException("Cursor values are missing.")
        require(values.size == keys.size)
        values.forEachIndexed { index, value ->
            require(value.isMongoCursorScalar())
            require(keys[index].holds(value.toCursorKeyValue()))
        }
        return CursorPosition(values.toList())
    }
}

/** Whether this is a finite scalar a snapshot document holds: what a sort key can be. */
internal fun Any?.isMongoCursorScalar(): Boolean = when (this) {
    null, is String, is Boolean, is Int, is Long -> true
    is Double -> isFinite()
    is Decimal128 -> isFinite
    else -> false
}

// `BigDecimal` has no negative zero, which `Decimal128.bigDecimalValue()` refuses (`-0` / `-0.00` read as text).
private fun Any?.toCursorKeyValue(): Any? = when (this) {
    is Decimal128 -> if (isNegative) BigDecimal(toString()) else bigDecimalValue()
    else -> this
}

/** The keyset condition and the sort of a cursor's physical sort. */
internal object MongoKeyset {
    /**
     * The documents strictly after [values] in [sort], printed from [KeysetPlan] honoring each field's direction and
     * nulls: a missing field and `null` sort first ascending and last descending, as MongoDB sorts. A document's `_id`
     * is never null, so descending it is one range of its index, with no branch for null.
     */
    fun after(sort: List<Sort>, values: List<Any?>): Bson {
        require(sort.size == values.size) { "Cursor values must match effective sort fields." }
        val keys = sort.map { KeysetPlan.Key(it.direction, mayHoldNull = it.field.path != MongoSnapshotDocuments.ID) }
        val plan = KeysetPlan.of(keys, values)
        if (plan.branches.isEmpty()) return MATCH_NONE_FILTER
        val branches = plan.branches.map { branch ->
            val terms = buildList {
                branch.ties.forEach { tie -> add(Filters.eq(sort[tie.key].field.path, values[tie.key])) }
                add(
                    when (val step = branch.step) {
                        is KeysetPlan.Step.NotNull -> Filters.ne(sort[step.key].field.path, null)
                        is KeysetPlan.Step.After -> {
                            val path = sort[step.key].field.path
                            val value = checkNotNull(values[step.key])
                            val comparison = if (sort[step.key].direction == Sort.Direction.ASC) {
                                Filters.gt(path, value)
                            } else {
                                Filters.lt(path, value)
                            }
                            if (step.orNull) Filters.or(comparison, Filters.eq(path, null)) else comparison
                        }
                    },
                )
            }
            terms.singleOrNull() ?: Filters.and(terms)
        }
        return branches.singleOrNull() ?: Filters.or(branches)
    }

    /** [values], a cursor's position under [sort], checked: one BSON scalar per sort field. */
    fun checked(sort: List<Sort>, values: List<Any?>): List<Any?> {
        require(sort.size == values.size) { "Cursor values must match effective sort fields." }
        require(values.all(Any?::isMongoCursorScalar)) { "Cursor values must be BSON scalar values." }
        return values
    }

    /** [sort], over physical paths, as a MongoDB sort; `null` when it is empty. */
    fun sort(sort: List<Sort>): Bson? {
        if (sort.isEmpty()) return null
        return Sorts.orderBy(
            sort.map {
                when (it.direction) {
                    Sort.Direction.ASC -> Sorts.ascending(it.field.path)
                    Sort.Direction.DESC -> Sorts.descending(it.field.path)
                }
            },
        )
    }

    /** The value at the dotted [path] of [document], or `null` when it is missing. */
    fun valueAt(document: Document, path: String): Any? =
        path.split('.').fold(document as Any?) { current, part -> (current as? Document)?.get(part) }
}

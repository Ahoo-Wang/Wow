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

package me.ahoo.wow.mongo.log

import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCursor
import io.mockk.every
import io.mockk.mockk
import org.bson.BsonDocument
import org.bson.BsonNumber
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document
import org.bson.conversions.Bson

/** A fixed primary for unit tests that do not exercise replica-set failover. */
internal val FIXED_PRIMARY = ElectedPrimary(ServerAddress(), election = null)

/** What a mocked `find` answers: [docs], whatever its projection, order, limit, hint and batch size. */
internal fun foundOf(docs: List<Document>): FindIterable<Document> = finding { docs }

/**
 * What a mocked `find` by [filter] answers of a collection's [docs]: those that fit it, ordered and limited as the read
 * asks, whatever its projection, hint and batch size.
 */
internal fun foundIn(docs: List<Document>, filter: Bson): FindIterable<Document> {
    val asked = filter.toBsonDocument()
    var found = docs.filter { it.toBsonDocument().fits(asked) }
    return finding { found }.apply {
        every { sort(any()) } answers {
            found = found.sortedWith(orderOf(firstArg<Bson>().toBsonDocument()))
            this@apply
        }
        every { limit(any()) } answers {
            found = found.take(firstArg<Int>())
            this@apply
        }
    }
}

private fun finding(docs: () -> List<Document>): FindIterable<Document> {
    fun cursor(): MongoCursor<Document> {
        val inner = docs().iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { inner.hasNext() }
            every { next() } answers { inner.next() }
        }
    }
    return mockk(relaxed = true) {
        every { projection(any()) } returns this
        every { sort(any()) } returns this
        every { limit(any()) } returns this
        every { hint(any<Bson>()) } returns this
        every { batchSize(any()) } returns this
        every { first() } answers { docs().firstOrNull() }
        every { iterator() } answers { cursor() }
        every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
    }
}

/** Whether this document fits [filter], of the operators the log's reads by position, request and version send. */
private fun BsonDocument.fits(filter: BsonDocument): Boolean = filter.all { (key, asked) ->
    when (key) {
        "\$and" -> asked.asArray().all { fits(it.asDocument()) }
        "\$or" -> asked.asArray().any { fits(it.asDocument()) }
        else -> meets(this[key], asked)
    }
}

/** Whether a field's value [held], null when the document has none, meets [asked]: a value, or operators. */
private fun meets(held: BsonValue?, asked: BsonValue): Boolean {
    if (held == null) return asked is BsonDocument && asked["\$exists"]?.asBoolean()?.value == false
    if (asked !is BsonDocument) return compared(held, asked) == 0
    return asked.all { (operator, operand) ->
        when (operator) {
            "\$exists" -> operand.asBoolean().value
            "\$in" -> operand.asArray().any { compared(held, it) == 0 }
            "\$gt" -> compared(held, operand) > 0
            "\$gte" -> compared(held, operand) >= 0
            "\$lt" -> compared(held, operand) < 0
            "\$lte" -> compared(held, operand) <= 0
            else -> error("This mock does not know $operator.")
        }
    }
}

private fun compared(one: BsonValue, other: BsonValue): Int = when {
    one is BsonNumber && other is BsonNumber -> one.longValue().compareTo(other.longValue())
    one is BsonString && other is BsonString -> one.value.compareTo(other.value)
    else -> error("This mock does not compare $one with $other.")
}

/** The order [sort] asks, a document without a field of it first, as MongoDB orders them. */
private fun orderOf(sort: BsonDocument): Comparator<Document> = Comparator { one, other ->
    sort.firstNotNullOfOrNull { (field, direction) ->
        val left = one.toBsonDocument()[field]
        val right = other.toBsonDocument()[field]
        val order = if (left == null || right == null) {
            (left != null).compareTo(right != null)
        } else {
            compared(left, right)
        }
        (order * direction.asNumber().intValue()).takeIf { it != 0 }
    } ?: 0
}

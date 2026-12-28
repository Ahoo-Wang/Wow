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
import org.bson.Document
import org.bson.conversions.Bson

/** A fixed primary for unit tests that do not exercise replica-set failover. */
internal val FIXED_PRIMARY = ElectedPrimary(ServerAddress(), election = null)

/** What a mocked `find` answers: [docs], whatever its projection, order, limit, hint and batch size. */
internal fun foundOf(docs: List<Document>): FindIterable<Document> {
    fun cursor(): MongoCursor<Document> {
        val inner = docs.iterator()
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
        every { first() } answers { docs.firstOrNull() }
        every { iterator() } answers { cursor() }
        every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
    }
}

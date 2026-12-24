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

package me.ahoo.wow.mongo

import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import io.mockk.every
import io.mockk.mockk
import org.bson.Document
import org.bson.conversions.Bson

/**
 * The `wow_format` collection of a database that records every collection in format 1, the one each store reads, as one
 * made by `ddl: auto` does; a read of several names finds [collections]. A store under `none` checks such a database's
 * collections once each, and never asks whether they exist.
 */
internal fun recordedFormats(vararg collections: String): MongoCollection<Document> {
    fun record(collection: String) = Document("_id", collection).append("version", 1)
    val found = mockk<FindIterable<Document>>(relaxed = true) {
        every { first() } returns record("any")
        every { iterator() } answers {
            val records = collections.map(::record).iterator()
            mockk<MongoCursor<Document>>(relaxed = true) {
                every { hasNext() } answers { records.hasNext() }
                every { next() } answers { records.next() }
            }
        }
    }
    return mockk(relaxed = true) {
        every { find(any<Bson>()) } returns found
        every { withTimeout(any(), any()) } returns this
    }
}

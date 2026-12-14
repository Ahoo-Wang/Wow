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

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/** A registry document's `access_walk`: a walk read back as written, and fenced advances. */
class MongoAccessWalksTest {
    @Test
    fun `a walk reads back as written, its cursor null too`() {
        val heads = mapOf(1 to 4L, 0 to 9L)
        val walk = AccessWalk("region:string", heads, cursor = "0/1:at", walked = 12, completed = true)
        MongoLogAccess.walkOf(MongoLogAccess.documentOf(walk)).assert().isEqualTo(walk)
        val begun = AccessWalk("region:string", mapOf(0 to 0L))
        MongoLogAccess.walkOf(MongoLogAccess.documentOf(begun)).assert().isEqualTo(begun)
    }

    @Test
    fun `advance refuses a completed expected walk without touching MongoDB and fences uncompleted ones on every field`(): Unit =
        runBlocking {
            val type = AggregateType("shop", "order")
            var capturedFilter: Bson? = null
            var matched = 1L
            val walks = mockk<MongoCollection<Document>>(relaxed = true) {
                every { updateOne(any<Bson>(), any<Bson>()) } answers {
                    capturedFilter = firstArg()
                    UpdateResult.acknowledged(matched, matched, null)
                }
            }
            val collections = mockk<MongoLogCollections>(relaxed = true) {
                every { registryOf(type) } returns Filters.eq("_id", "wow_log__shop__order")
            }
            val access = MongoLogAccess(
                Dispatchers.Unconfined,
                collections,
                mockk(relaxed = true),
                walks,
                partitions = 2,
            )

            val done = AccessWalk("region:string", mapOf(0 to 1L), cursor = "0/3:a-1t", walked = 1, completed = true)
            access.advance(type, done, cursor = "0/3:a-1t", walked = 1, completed = false).assert().isFalse()
            verify(exactly = 0) { walks.updateOne(any<Bson>(), any<Bson>()) }

            val expected = AccessWalk(
                "region:string",
                mapOf(1 to 2L, 0 to 1L),
                cursor = null,
                walked = 0,
                completed = false,
            )
            access.advance(type, expected, cursor = "0/3:a-1t", walked = 1, completed = false).assert().isTrue()
            val filter = checkNotNull(capturedFilter).toBsonDocument()
            filter.toJson().assert()
                .contains("\"access_walk.schema\": \"region:string\"")
                .contains("\"access_walk.completed\": false")
                .contains("\"access_walk.cursor\": null")
                .contains("\"access_walk.walked\": 0")

            matched = 0L
            access.advance(type, expected, cursor = "0/3:a-1t", walked = 1, completed = false).assert().isFalse()
        }
}

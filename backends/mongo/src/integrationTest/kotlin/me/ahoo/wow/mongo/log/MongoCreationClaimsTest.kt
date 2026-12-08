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

import com.mongodb.client.model.Filters
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.log.CreationClaim
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.Date
import kotlin.time.Duration.Companion.milliseconds

/** A claim stores the time it was first made, `claimed_at`, by which an operator may trim old claims (#8550). */
class MongoCreationClaimsTest {
    @Test
    fun `a claim should store the node's time of its first claim as a date, which a later claim keeps`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("claims")
            val log = MongoLogFixture.log(1, context, aggregates = listOf("order"))
            val type = AggregateType(context, "order")
            val claims = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(MongoNames.of("wow_claim", context, "order"))
            val before = Date()
            log.claimCreation(type, "tenant", "request", CreationClaim.of("a", Scope.NONE))
            val after = Date()
            val first = claimedAt(claims.find(Filters.eq("request_id", "request")).single())
            first.assert().isBetween(before, after)

            delay(5.milliseconds)
            log.claimCreation(type, "tenant", "request", CreationClaim.of("b", Scope.NONE)).aggregateId.assert()
                .isEqualTo("a")
            claimedAt(claims.find(Filters.eq("request_id", "request")).single()).assert().isEqualTo(first)
        }

    /** The claim's `claimed_at`, which must be a BSON date: what a TTL index and a trim by age read. */
    private fun claimedAt(claim: Document): Date {
        claim["claimed_at"].assert().isInstanceOf(Date::class.java)
        return claim.getDate("claimed_at")
    }
}

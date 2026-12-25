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

import com.mongodb.MongoCommandException
import com.mongodb.ServerAddress
import com.mongodb.client.MongoCollection
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import me.ahoo.test.asserts.assert
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #7332: the update that verifies a store's account may record the access walks, writing nothing: an `Unauthorized`
 * refusal is thrown naming the registry, the grant and the types; any other failure of the store as it is. The
 * authenticated container test (`MongoLogRegistryGrantTest`) holds the refusal against a real server.
 */
class MongoLogWalkGrantTest {
    private val walks = mockk<MongoCollection<Document>>()
    private val orders = mockk<MongoCollection<Document>>()
    private val collections = mockk<MongoLogCollections> {
        every { unensuredLogOf("order") } returns orders
        every { logNameOf("order") } returns "wow_log__shop__order"
    }
    private val access = MongoLogAccess(
        mockk(),
        standalone = true,
        Dispatchers.Unconfined,
        collections,
        mockk(),
        walks,
        1
    )

    private fun failure(code: Int, message: String) = MongoCommandException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(code)).append("errmsg", BsonString(message)),
        ServerAddress(),
    )

    @Test
    fun `an Unauthorized update is refused naming the registry, the grant and the types`() {
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws failure(UNAUTHORIZED, "not authorized")
        assertThrows<IllegalStateException> { access.verifyWalkGrant("shop", listOf("order", "cart")) }.message!!
            .assert()
            .startsWith("This store's account may not update the registry wow_log_aggregate")
            .contains("where the access walks of [shop.order, shop.cart] record their claim")
            .endsWith("Grant the store's account update on wow_log_aggregate.")
    }

    @Test
    fun `any other failure of the update is thrown as it is, and a node that walks nothing verifies nothing`() {
        val timedOut = failure(MAX_TIME_EXPIRED, "operation exceeded time limit")
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws timedOut
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(timedOut)
        // No type to verify: no update, which the mock would refuse.
        access.verifyWalkGrant("shop", emptyList())
    }

    @Test
    fun `an Unauthorized update of a walked type's log collection is refused naming the collection (#7474)`() {
        every { walks.updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throws failure(UNAUTHORIZED, "not authorized")
        assertThrows<IllegalStateException> { access.verifyWalkGrant("shop", listOf("order")) }.message!!
            .assert()
            .startsWith("This store's account may not update the log collection wow_log__shop__order")
            .contains("where the access walk of shop.order and the subscription wow.access stamp its streams")
            .endsWith("update on wow_log__shop__order, as on every log collection of the context.")
        val timedOut = failure(MAX_TIME_EXPIRED, "operation exceeded time limit")
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throws timedOut
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(timedOut)
    }

    private companion object {
        const val UNAUTHORIZED = 13
        const val MAX_TIME_EXPIRED = 50
    }
}

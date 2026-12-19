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

package me.ahoo.wow.migrate

import com.mongodb.client.ListCollectionsIterable
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import org.bson.Document
import org.bson.types.Binary
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.ByteBuffer
import java.util.UUID

/** The 9.x source's identity, by its event collections' UUIDs (#9850), as each MongoDB version answers them. */
class NineXSourceIdentityTest {
    private val aggregates = listOf(NineXAggregate("shop", "order"), NineXAggregate("shop", "cart"))

    private fun sourceOf(vararg collections: Document): MongoNineXEventSource {
        val listed = mockk<ListCollectionsIterable<Document>> {
            every { filter(any()) } returns this
            every { into(any<MutableList<Document>>()) } answers {
                firstArg<MutableList<Document>>().apply { addAll(collections) }
            }
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { name } returns "nine_x"
            every { withCodecRegistry(any()) } returns this
            every { listCollections() } returns listed
        }
        return MongoNineXEventSource(database)
    }

    private fun collection(name: String, uuid: Any?) = Document("name", name).append("type", "collection")
        .append("info", Document("readOnly", false).also { if (uuid != null) it.append("uuid", uuid) })

    @Test
    fun `the same collections give the same identity, in any order and as either encoding of their UUIDs`() {
        val order = UUID.randomUUID()
        val cart = UUID.randomUUID()
        val identity = sourceOf(
            collection("order_event_stream", order),
            collection("cart_event_stream", cart),
        ).identity(aggregates)
        sourceOf(collection("cart_event_stream", cart), collection("order_event_stream", order)).identity(aggregates)
            .assert().isEqualTo(identity)
        sourceOf(
            collection("order_event_stream", UUID.randomUUID()),
            collection("cart_event_stream", cart),
        ).identity(aggregates).assert().isNotEqualTo(identity)
        // A client without uuidRepresentation=standard reads the same UUID as its 16 bytes.
        sourceOf(
            collection("order_event_stream", Binary(4, bytesOf(order))),
            collection("cart_event_stream", Binary(4, bytesOf(cart))),
        ).identity(aggregates).assert().isEqualTo(identity)
    }

    @Test
    fun `each mapped collection is named with its UUID, one not created yet with none`() {
        val order = UUID.randomUUID()
        sourceOf(collection("order_event_stream", order)).identity(aggregates).assert().isEqualTo(
            mapOf("cart_event_stream" to null, "order_event_stream" to order.toString().replace("-", "")),
        )
    }

    private fun bytesOf(uuid: UUID): ByteArray =
        ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()

    @Test
    fun `a collection without a UUID should refuse the run, naming it`() {
        assertThrows<MigrationException> {
            sourceOf(collection("order_event_stream", null), collection("cart_event_stream", UUID.randomUUID()))
                .identity(aggregates)
        }.message.assert().isEqualTo(
            "The 9.x collections order_event_stream of the MongoDB database nine_x carry no UUID (MongoDB gives " +
                "every collection one since 3.6), so the checkpoints cannot tell this store from another: the tool " +
                "does not run against it.",
        )
    }
}

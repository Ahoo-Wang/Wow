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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.migrate.UnstorableTextsTest.Companion.order
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.random.Random

/**
 * 9.x texts too long together for a row of an index of a PostgreSQL target's (#10387): the stream is refused by the
 * fields the row holds and their lengths, as one holding U+0000 is ([UnstorableTextsTest]), which holds what `check`,
 * `import` and `tail` do with a refused stream. What PostgreSQL itself takes and refuses is the integration test's.
 */
internal class OverlongIdsTest {
    private fun converter(map: MigrationMap = NineXExample.map, keepsNul: Boolean = false) =
        StreamConverter(MigrationPlan(map, NineXExample.manifest, keepsNul = keepsNul))

    private fun refused(stream: NineXStream, map: MigrationMap = NineXExample.map): String? =
        assertThrows<MigrationException> { converter(map).convert(stream) }.message

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a stream filling an index row past the bound is refused by the field, and taken up to it and by MongoDB`(
        field: String,
        rest: Int,
        fill: NineXStream.(String) -> NineXStream,
    ) {
        converter().convert(order("long") { fill(text(MAX_INDEXED - rest)) })
        val past = order("long") { fill(text(MAX_INDEXED - rest + 1)) }
        refused(past).assert().contains("$field (${MAX_INDEXED - rest + 1} bytes)")
        converter(keepsNul = true).convert(past)
    }

    @Test
    fun `the refusal names the row's fields and their lengths, the ways out, and no value`() {
        val long = text(3000)
        refused(order("long") { copy(requestId = long, ownerId = long) }).assert().isEqualTo(
            "9.x stream s-long (example-service.order/(0)/long v1): PostgreSQL's indexes take no row longer than 2704 " +
                "bytes, so a stream's texts in one are at most 2600 bytes together, an owner or a space 2048 alone, and " +
                "this one's are longer: " +
                "tenantId (3 bytes), requestId (3000 bytes), _id (6 bytes), ownerId (3000 bytes); correct it in the " +
                "9.x store, in the instance's streams and its snapshot, or exclude it with {\"aggregate\": " +
                "\"example-service.order\", \"stream\": \"long\", \"reason\": \"…\"}.",
        )
    }

    @Test
    fun `the tenant counts with the aggregate id too`() {
        fun stream(tenant: Int) = order("long") { copy(aggregateId = NineXAggregateId(text(200), text(tenant))) }
        converter().convert(stream(MAX_INDEXED - 200))
        refused(stream(MAX_INDEXED - 199)).assert().contains("tenantId (2401 bytes), aggregateId (200 bytes);")
    }

    @Test
    fun `the tenant counts with the owner and the space too`() {
        fun owned(owner: Int) = order("long") {
            copy(aggregateId = aggregateId.copy(tenantId = text(MAX_INDEXED - 2000)), ownerId = text(owner))
        }
        converter().convert(owned(2000))
        refused(owned(2001)).assert().contains("tenantId (600 bytes), ownerId (2001 bytes);")

        fun spaced(tenant: Int, space: Int) = order("long") {
            copy(aggregateId = aggregateId.copy(tenantId = text(tenant)), spaceId = text(space))
        }
        converter().convert(spaced(MAX_INDEXED - 2000, 2000))
        refused(spaced(MAX_INDEXED - 2000, 2001)).assert().contains("tenantId (600 bytes), spaceId (2001 bytes);")
        refused(spaced(700, AccessValues.MAX_VALUE_BYTES)).assert()
            .contains("tenantId (700 bytes), spaceId (${AccessValues.MAX_VALUE_BYTES} bytes);")
    }

    @Test
    fun `the length is the bytes of UTF-8`() {
        refused(order("long") { copy(requestId = "中".repeat(900)) }).assert().contains("requestId (2700 bytes)")
        converter().convert(order("long") { copy(requestId = "中".repeat(800)) })
    }

    @Test
    fun `the owner and space count as V10 records them, after a transfer, naming the event field`() {
        val ownerTransferred = EventMapping(
            "owner_transferred",
            to = Lifecycle.OWNER_TRANSFERRED,
            fields = mapOf("toOwnerId" to "ownerId"),
        )
        val spaceTransferred = EventMapping(
            "space_transferred",
            to = Lifecycle.SPACE_TRANSFERRED,
            fields = mapOf("toSpaceId" to "spaceId"),
        )
        val composedSpace = EventMapping(
            "order_moved",
            to = "OrderCreated",
            lifecycle = LifecycleMapping(Lifecycle.SPACE_TRANSFERRED, mapOf("newSpace" to "spaceId")),
        )
        val map = NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map {
                it.copy(events = it.events + listOf(ownerTransferred, spaceTransferred, composedSpace))
            },
        )
        fun transferOwner(from: String, to: String) = order("long") {
            val body = WowJson.mapper.createObjectNode().put("toOwnerId", to)
            val transfer = NineXEvent("e-1", ownerTransferred.from, NineXStream.DEFAULT_REVISION, body)
            copy(ownerId = from, events = listOf(transfer))
        }
        refused(transferOwner("customer-1", text(3000)), map).assert()
            .contains("tenantId (3 bytes), event 0 (owner_transferred) toOwnerId (3000 bytes);")
        converter(map).convert(transferOwner(text(3000), "customer-2")).scope.ownerId.assert().isEqualTo("customer-2")

        fun transferSpace(from: String, to: String) = order("long") {
            val body = WowJson.mapper.createObjectNode().put("toSpaceId", to)
            val transfer = NineXEvent("e-1", spaceTransferred.from, NineXStream.DEFAULT_REVISION, body)
            copy(spaceId = from, events = listOf(transfer))
        }
        refused(transferSpace("space-1", text(3000)), map).assert()
            .contains("tenantId (3 bytes), event 0 (space_transferred) toSpaceId (3000 bytes);")
        converter(map).convert(transferSpace(text(3000), "space-2")).scope.spaceId.assert().isEqualTo("space-2")

        val composed = order("long") {
            val body = WowJson.mapper.createObjectNode().put("newSpace", text(3000))
            val event = NineXEvent("e-1", composedSpace.from, NineXStream.DEFAULT_REVISION, body)
            copy(spaceId = "space-1", events = listOf(event))
        }
        refused(composed, map).assert()
            .contains("tenantId (3 bytes), event 0 (order_moved) newSpace (3000 bytes);")
    }

    companion object {
        private val CHARACTERS = ('a'..'z') + ('A'..'Z') + ('0'..'9')

        /** A text of [length] bytes no compression shortens much, the same on every run. */
        fun text(length: Int): String = Random(length).let { random ->
            String(CharArray(length) { CHARACTERS[random.nextInt(CHARACTERS.size)] })
        }

        private fun row(field: String, rest: Int, fill: NineXStream.(String) -> NineXStream): Arguments =
            Arguments.of(field, rest, fill)

        /**
         * Each field of a stream that can fill a row of an index: how a message names it, the bytes of the others in its
         * longest row for an order of a four-letter id, and how a stream holds a text there. An owner or a space reaches
         * its own bound first. The aggregate id fills none alone: V10 refuses one past 512 bytes ([RefusedIds]).
         */
        @JvmStatic
        fun rows(): List<Arguments> = listOf(
            row("tenantId", 12) { copy(aggregateId = aggregateId.copy(tenantId = it)) },
            row("requestId", 9) { copy(requestId = it) },
            row("commandId", 9) { copy(requestId = "", commandId = it) },
            row("_id", 9) { copy(id = it) },
            row("ownerId", MAX_INDEXED - AccessValues.MAX_VALUE_BYTES) { copy(ownerId = it) },
            row("spaceId", MAX_INDEXED - AccessValues.MAX_VALUE_BYTES) { copy(spaceId = it) },
        )
    }
}

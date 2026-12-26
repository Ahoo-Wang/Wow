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
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal

class NineXSnapshotTest {
    @Test
    fun `the example's snapshots read, holding the captured 9x states`() {
        val order = NineXExample.snapshot("order-snapshot.json")
        order.aggregate.assert().isEqualTo(NineXAggregate("example-service", "order"))
        order.aggregateId.assert().isEqualTo(NineXAggregateId("0VY3GwaK4OmV00E", "(0)"))
        order.version.assert().isEqualTo(4)
        order.ownerId.assert().isEqualTo("customer-1")
        order.spaceId.assert().isEmpty()
        order.deleted.assert().isFalse()
        order.tags.assert().isEmpty()
        order.state.assert().isEqualTo(WowJson.mapper.readTree(NineXExample.resource("order-state.json")))
        order.snapshotTime.assert().isEqualTo(1792004186981)
        NineXExample.snapshot("cart-snapshot.json").state.assert()
            .isEqualTo(WowJson.mapper.readTree(NineXExample.resource("cart-state.json")))
    }

    @Test
    fun `a MongoDB document has its aggregate id as _id, and tags as lists`() {
        val snapshot = NineXSnapshot.parse(
            """{"_id":"o-1","contextName":"c","aggregateName":"a","tenantId":"t","version":2,"state":{},
               "tags":{"region":["east","west"]},"deleted":true}""",
        )
        snapshot.aggregateId.assert().isEqualTo(NineXAggregateId("o-1", "t"))
        snapshot.tags.assert().containsEntry("region", listOf("east", "west"))
        snapshot.deleted.assert().isTrue()
        snapshot.ownerId.assert().isEmpty()
        // Without a numeric snapshotTime, it has none: a comparison again reads it as taken since.
        snapshot.snapshotTime.assert().isNull()
        NineXSnapshot.parse(
            """{"_id":"o-1","contextName":"c","aggregateName":"a","version":2,"state":{},"snapshotTime":"now"}""",
        ).snapshotTime.assert().isNull()
    }

    /** The numbers of a 9.x snapshot as the old mongo shell writes each: a double, or a `Decimal128`. */
    @Test
    fun `a version and a snapshotTime stored as whole doubles or decimals read as those numbers (#10300)`() {
        fun read(version: Any, snapshotTime: Any) = NineXSnapshot.parse(
            NineXBson.toNode(
                Document(
                    "_id",
                    "o-1"
                ).append("contextName", "c").append("aggregateName", "a").append("state", Document())
                    .append("version", version).append("snapshotTime", snapshotTime),
            ),
        )
        listOf(
            read(4, 1_792_004_186_981L),
            read(4L, 1_792_004_186_981L),
            read(4.0, 1.792004186981E12),
            read(Decimal128(BigDecimal("4.0")), Decimal128(BigDecimal("1792004186981"))),
        ).forEach {
            it.version.assert().isEqualTo(4)
            it.snapshotTime.assert().isEqualTo(1_792_004_186_981L)
        }
        // Never rounded, nor taken for missing.
        mapOf<Any, String>(4.5 to "4.5", 3_000_000_000L to "3000000000", "4" to "\"4\"", Double.NaN to "\"NaN\"")
            .forEach { (version, printed) ->
                assertThrows<MigrationException> { read(version, 1L) }.message.assert()
                    .isEqualTo("9.x snapshot o-1 has version $printed, not a whole number an Int holds.")
            }
    }

    @Test
    fun `a snapshot's text leaves its state out (#7658)`() {
        val snapshot = NineXSnapshot.parse(
            """{"_id":"o-1","contextName":"c","aggregateName":"a","tenantId":"t","version":2,"state":{"pin":"1234"}}""",
        )
        snapshot.toString().assert().doesNotContain("1234").doesNotContain("state=").startsWith("NineXSnapshot(")
        // Equal by its state still: the text alone changed.
        snapshot.assert().isNotEqualTo(snapshot.copy(state = WowJson.mapper.readTree("""{"pin":"4321"}""")))
    }

    @Test
    fun `a snapshot's text names its tag keys, never their values (#8117)`() {
        val snapshot = NineXSnapshot.parse(
            """{"_id":"o-1","contextName":"c","aggregateName":"a","version":2,"state":{},
               "tags":{"region":["north-7"],"team":["ops"]}}""",
        )
        snapshot.toString().assert().doesNotContain("north-7", "ops").contains("tags=[region, team]")
        // Equal by their values still: the text alone changed.
        snapshot.assert().isNotEqualTo(snapshot.copy(tags = mapOf("region" to listOf("south-1"))))
    }

    @Test
    fun `a snapshot without what it needs is refused, naming the field`() {
        val whole = """"contextName":"c","aggregateName":"a","tenantId":"t","version":2,"state":{}"""
        assertThrows<MigrationException> { NineXSnapshot.parse("{$whole}") }.message!!.assert()
            .contains("no aggregateId")
        // One without a tenant reads as of the blank one, which an exclusion passes over.
        NineXSnapshot.parse("""{"_id":"o-1",${whole.replace("\"tenantId\":\"t\",", "")}}""").aggregateId
            .assert().isEqualTo(NineXAggregateId("o-1", ""))
        assertThrows<MigrationException> {
            NineXSnapshot.parse("""{"_id":"o-1",${whole.replace("\"version\":2,", "")}}""")
        }.message!!.assert().contains("no version")
        assertThrows<MigrationException> {
            NineXSnapshot.parse("""{"_id":"o-1",${whole.replace("{}", "null")}}""")
        }.message!!.assert().contains("no state")
        assertThrows<IllegalArgumentException> { NineXSnapshot.parse("[]") }
    }

    /** #10589: a tenant, owner or space that is no text is refused by name instead of read as none. */
    @ParameterizedTest
    @ValueSource(strings = ["tenantId", "ownerId", "spaceId"])
    fun `a snapshot whose tenant, owner or space is no text is refused by its name`(field: String) {
        fun snapshot(value: String) =
            """{"_id":"o-1","contextName":"c","aggregateName":"a","$field":$value,"version":2,"state":{}}"""
        listOf("7", "true", """{"a":1}""", "[1]").forEach { value ->
            assertThrows<MigrationException> { NineXSnapshot.parse(snapshot(value)) }.message.assert().isEqualTo(
                "9.x snapshot o-1 has $field $value, which is no text, as 9.x writes it; correct it in the 9.x " +
                    "store, or exclude the instance.",
            )
        }
        // Null still reads as absent.
        NineXSnapshot.parse(snapshot("null")).aggregateId.id.assert().isEqualTo("o-1")
        // Non-text _id and non-boolean deleted are also refused by name.
        assertThrows<MigrationException> {
            NineXSnapshot.parse("""{"_id":5,"contextName":"c","aggregateName":"a","version":2,"state":{}}""")
        }.message.assert().isEqualTo(
            "A 9.x snapshot has _id 5, which is no text, as 9.x writes it; correct it in the 9.x store, or exclude " +
                "the instance.",
        )
        assertThrows<MigrationException> {
            NineXSnapshot.parse(
                """{"_id":"o-1","contextName":"c","aggregateName":"a","version":2,"deleted":"yes","state":{}}""",
            )
        }.message.assert().isEqualTo(
            "9.x snapshot o-1 has deleted \"yes\", which is no boolean, as 9.x writes it; correct it in the 9.x " +
                "store, or exclude the instance.",
        )
    }
}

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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class StreamReverterTest : TagsMigrationFixtures() {
    private val orderType = AggregateType("example", "order")

    /** The example's Manifest, its order declaring an attribute of each type, and one of the name 9.x's tags have. */
    private val declaring = AccessAttributeManifest(TAGS, AccessAttributeManifest.Type.STRING)
        .let { named -> manifestOf(listOf(region, teams, flag, scores, named)) }

    private fun plan(map: MigrationMap = NineXExample.map) = MigrationPlan(map, declaring)

    private fun reverter(map: MigrationMap = NineXExample.map, revisions: List<String> = emptyList()) =
        StreamReverter(plan(map)) { _, _ -> revisions }

    private fun MigrationMap.order(change: AggregateMapping.() -> AggregateMapping): MigrationMap =
        copy(aggregates = aggregates.map { if (it.source() == order) it.change() else it })

    private val paid = StreamConverter(
        plan()
    ) { NineXExample.IMPORTED_AT }.convert(NineXExample.stream("order-stream-v3.json"))

    @Test
    fun `every stream of the 9x example should go back to the 9x stream it was imported from`() {
        val converter = StreamConverter(plan()) { NineXExample.IMPORTED_AT }
        NineXExample.streams().forEach { stream ->
            val record = converter.convert(stream)
            val back = reverter().revert(record)
            val reconverted = converter.convert(back)
            reconverted.appendId.isNotBlank().assert().isTrue()
            reconverted.copyWith(appendId = record.appendId).assert().isEqualTo(record)
            back.aggregate.assert().isEqualTo(stream.aggregate)
            back.aggregateId.assert().isEqualTo(stream.aggregateId)
            back.ownerId.assert().isEqualTo(stream.ownerId)
            back.spaceId.assert().isEqualTo(stream.spaceId)
            back.commandId.assert().isEqualTo(stream.commandId)
            back.requestId.assert().isEqualTo(stream.requestId)
            back.createTime.assert().isEqualTo(stream.createTime)
            back.header.assert().isEqualTo(stream.header)
            back.events.map { it.name to it.revision }.assert().isEqualTo(stream.events.map { it.name to it.revision })
            back.events.map { it.body }.assert().isEqualTo(stream.events.map { it.body })
        }
    }

    @Test
    fun `the stream and event ids should be derived from the ref and version, the same on every run`() {
        val back = reverter().revert(paid)
        back.id.assert().isEqualTo(StreamReverter.streamIdOf(paid)).isEqualTo(reverter().revert(paid).id)
        back.events.map { it.id }.assert().containsExactly("${back.id}-1")
        StreamReverter.streamIdOf(paid.copyWith(version = 4)).assert().isNotEqualTo(back.id)
    }

    @Test
    fun `an event V10 moved to a later revision should be a V10-only type 9x cannot read`() {
        val created = paid.copyWith(events = listOf(EventRecord("example.order.OrderCreated", 2, "{}")))
        reverter().problemsOf(created).assert()
            .containsExactly("the V10 event example.order.OrderCreated@2 of example.order has no 9.x event in the map")
        assertThrows<MigrationException> { reverter().revert(created) }
            .message.assert().contains("example.order.OrderCreated@2")
    }

    @Test
    fun `an event the map does not name and an aggregate no 9x aggregate maps to should have no way back`() {
        val noted = paid.copyWith(
            events = listOf(
                EventRecord("example.order.OrderNoted", 1, "{}"),
                EventRecord("example.order.OrderNoted", 1, "{}")
            ),
        )
        reverter().problemsOf(noted).assert()
            .containsExactly("the V10 event example.order.OrderNoted@1 of example.order has no 9.x event in the map")
        val invoice = paid.copyWith(ref = AggregateType("example", "invoice").ref("(0)", "i-1"))
        reverter().problemsOf(invoice).assert()
            .containsExactly("the V10 aggregate example.invoice has no 9.x aggregate in the map")
        reverter().aggregateOf(invoice.ref.type).assert().isNull()
    }

    @Test
    fun `a V10 aggregate two 9x aggregates map to should have no way back`() {
        val map = NineXExample.map.let { map ->
            map.copy(
                aggregates = map.aggregates + map.aggregates.first { it.source() == order }.copy(from = "legacy-service.order")
            )
        }
        reverter(map).aggregateOf(orderType).assert().isNull()
        reverter(map).problemsOf(paid).single().assert().contains("is mapped from several 9.x aggregates")
    }

    @Test
    fun `renamed fields and kept headers should get their 9x names back`() {
        val map = NineXExample.map.copy(headers = mapOf("app_id" to "app")).order {
            copy(
                events = events + EventMapping(
                    from = "owner_transferred",
                    to = Lifecycle.OWNER_TRANSFERRED,
                    fields = mapOf("toOwnerId" to "ownerId"),
                ),
            )
        }
        val transferred = paid.copyWith(
            events = listOf(EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2","note":"n"}""")),
            headers = mapOf("app" to "shop"),
            scope = Scope("customer-2", null),
        )
        val back = reverter(map).revert(transferred)
        back.events.single().name.assert().isEqualTo("owner_transferred")
        back.events.single().body.toString().assert().isEqualTo("""{"toOwnerId":"customer-2","note":"n"}""")
        back.header["app_id"].assert().isEqualTo("shop")
        back.ownerId.assert().isEqualTo("customer-2")
        back.spaceId.assert().isEmpty()

        // A header the map does not keep stays behind; a space goes back; a payload that is no object is as stored.
        val other = reverter(map).revert(
            transferred.copyWith(
                events = listOf(EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, "[1]")),
                headers = mapOf("app" to "shop", "trace" to "t"),
                scope = Scope("customer-2", "space-1"),
            ),
        )
        other.header.keys.assert().doesNotContain("trace")
        other.spaceId.assert().isEqualTo("space-1")
        other.events.single().body.toString().assert().isEqualTo("[1]")
    }

    @Test
    fun `an event mapped from any revision should go back at the latest revision the 9x store holds`() {
        reverter(revisions = listOf("0.0.1", "0.0.2")).revert(paid).events.single().revision.assert().isEqualTo("0.0.2")
        reverter().revert(paid).events.single().revision.assert().isEqualTo(NineXStream.DEFAULT_REVISION)
    }

    /** The example's map, `order_paid` of the 9.x [revision] alone imported as an event of its own. */
    private fun splitting(revision: String): MigrationMap = NineXExample.map.order {
        copy(events = events + EventMapping("order_paid", to = "OrderSettled", fromRevision = revision))
    }

    @Test
    fun `an event mapped from any revision should go back at none that a mapping of its own takes`() {
        val settled = holding("OrderSettled", """{"amount":5}""")
        val cases = listOf(
            // The revision split off, those the 9.x store holds, and the one the event goes back at.
            Triple("0.0.2", listOf("0.0.1", "0.0.2"), "0.0.1"),
            Triple("0.0.2", listOf("0.0.10", "0.0.2", "0.0.9"), "0.0.10"),
            Triple("0.0.10", listOf("0.0.10", "0.0.2", "0.0.9"), "0.0.9"),
            Triple("0.0.2", emptyList(), NineXStream.DEFAULT_REVISION),
            Triple("0.0.2", listOf("0.0.2"), null),
            Triple(NineXStream.DEFAULT_REVISION, emptyList(), null),
        )
        cases.forEach { (split, held, expected) ->
            val about = "$split split off, $held held"
            val map = splitting(split)
            val reverter = reverter(map, held)
            val converter = StreamConverter(plan(map)) { NineXExample.IMPORTED_AT }
            if (expected == null) {
                val problem = "the V10 event example.order.OrderPaid@1 of example.order has no 9.x revision of " +
                    "order_paid that maps back to example.order.OrderPaid@1"
                reverter.problemsOf(paid).assert().describedAs(about).containsExactly(problem)
                assertThrows<MigrationException> { reverter.revert(paid) }.message.assert().contains(problem)
            } else {
                reverter.problemsOf(paid).assert().describedAs(about).isEmpty()
                val back = reverter.revert(paid)
                back.events.single().revision.assert().describedAs(about).isEqualTo(expected)
                val reconverted = converter.convert(back)
                reconverted.appendId.isNotBlank().assert().isTrue()
                reconverted.copyWith(appendId = paid.appendId).assert().describedAs(about).isEqualTo(paid)
            }
            // The event of the revision split off goes back at it, whatever the store holds.
            val settledBack = reverter.revert(settled)
            settledBack.events.single().revision.assert().describedAs(about).isEqualTo(split)
            converter.convert(settledBack).copyWith(appendId = settled.appendId)
                .assert().describedAs(about).isEqualTo(settled)
        }
    }

    @Test
    fun `a command the map does not name should keep its V10 name, and a stream without causation or operator none`() {
        val bare = paid.copyWith(commandType = "example.order.RefundOrder", causation = null, operator = null)
        val back = reverter().revert(bare)
        back.header.assert().isEqualTo(
            mapOf(
                NineXHeaders.UPSTREAM_ID to bare.commandId,
                NineXHeaders.UPSTREAM_NAME to "example.order.RefundOrder"
            ),
        )
    }

    private val lifecycleMap: MigrationMap = NineXExample.map.order {
        copy(
            events = events + listOf(
                EventMapping(
                    from = "order_cancelled",
                    to = "OrderCancelled",
                    lifecycle = LifecycleMapping(Lifecycle.AGGREGATE_DELETED),
                ),
                EventMapping(
                    from = "order_transferred",
                    to = "OrderTransferred",
                    lifecycle = LifecycleMapping(
                        Lifecycle.OWNER_TRANSFERRED,
                        fields = mapOf("toOwnerId" to "ownerId"),
                    ),
                ),
                EventMapping(
                    from = "order_reassigned",
                    to = "OrderReassigned",
                    fields = mapOf("toOwnerId" to "newOwner"),
                    lifecycle = LifecycleMapping(
                        Lifecycle.OWNER_TRANSFERRED,
                        fields = mapOf("toOwnerId" to "ownerId"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `a domain event and its composed deletion lifecycle event should go back as the one 9x event`() {
        val reverter = reverter(lifecycleMap)
        val converter = StreamConverter(plan(lifecycleMap)) { NineXExample.IMPORTED_AT }
        val deleted = paid.copyWith(
            events = listOf(
                EventRecord("example.order.OrderCancelled", 1, """{"reason":"customer"}"""),
                EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}"),
                EventRecord("example.order.OrderPaid", 1, """{"amount":5,"paid":true}"""),
            ),
        )
        reverter.problemsOf(deleted).assert().isEmpty()
        val back = reverter.revert(deleted)
        back.events.map { it.id to it.name }.assert().containsExactly(
            "${back.id}-1" to "order_cancelled",
            "${back.id}-2" to "order_paid",
        )
        back.events.first().body.toString().assert().isEqualTo("""{"reason":"customer"}""")
        converter.convert(back).copyWith(appendId = deleted.appendId).assert().isEqualTo(deleted)
    }

    @Test
    fun `a domain event and its composed transfer lifecycle event with fields should go back as the one 9x event`() {
        val reverter = reverter(lifecycleMap)
        val converter = StreamConverter(plan(lifecycleMap)) { NineXExample.IMPORTED_AT }

        val transferred = paid.copyWith(
            scope = Scope("customer-2", null),
            events = listOf(
                EventRecord("example.order.OrderTransferred", 1, """{"toOwnerId":"customer-2","note":"moved"}"""),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2"}"""),
            ),
        )
        reverter.problemsOf(transferred).assert().isEmpty()
        val transferredBack = reverter.revert(transferred)
        transferredBack.events.single().name.assert().isEqualTo("order_transferred")
        transferredBack.events.single().body.toString().assert()
            .isEqualTo("""{"toOwnerId":"customer-2","note":"moved"}""")
        converter.convert(transferredBack).copyWith(appendId = transferred.appendId).assert().isEqualTo(transferred)

        val reassigned = paid.copyWith(
            scope = Scope("customer-2", null),
            events = listOf(
                EventRecord("example.order.OrderReassigned", 1, """{"newOwner":"customer-2"}"""),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2"}"""),
            ),
        )
        reverter.problemsOf(reassigned).assert().isEmpty()
        val reassignedBack = reverter.revert(reassigned)
        reassignedBack.events.single().name.assert().isEqualTo("order_reassigned")
        reassignedBack.events.single().body.toString().assert().isEqualTo("""{"toOwnerId":"customer-2"}""")
        converter.convert(reassignedBack).copyWith(appendId = reassigned.appendId).assert().isEqualTo(reassigned)
    }

    @Test
    fun `a lifecycle event alone or with another payload than lifecycle fields build should be refused`() {
        val reverter = reverter(lifecycleMap)
        val cases = listOf(
            listOf(EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}")) to Lifecycle.AGGREGATE_DELETED,
            listOf(
                EventRecord("example.order.OrderTransferred", 1, """{"toOwnerId":"customer-2"}"""),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-3"}"""),
            ) to Lifecycle.OWNER_TRANSFERRED,
            listOf(
                EventRecord("example.order.OrderCancelled", 1, "{}"),
                EventRecord(Lifecycle.AGGREGATE_DELETED, 1, """{"extra":true}"""),
            ) to Lifecycle.AGGREGATE_DELETED,
            listOf(
                EventRecord("example.order.OrderTransferred", 1, """{"toOwnerId":"customer-2"}"""),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2","extra":"x"}"""),
            ) to Lifecycle.OWNER_TRANSFERRED,
        )
        cases.forEach { (events, refused) ->
            val record = paid.copyWith(events = events)
            reverter.problemsOf(record).assert()
                .containsExactly("the V10 event $refused@1 of example.order has no 9.x event in the map")
            assertThrows<MigrationException> { reverter.revert(record) }
        }
    }

    @Test
    fun `a misplaced, duplicated, upgraded or unbuilt lifecycle event should be refused`() {
        val reverter = reverter(lifecycleMap)
        val cases = listOf(
            listOf(
                EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}"),
                EventRecord("example.order.OrderCancelled", 1, "{}"),
            ) to "${Lifecycle.AGGREGATE_DELETED}@1",
            listOf(
                EventRecord("example.order.OrderCancelled", 1, "{}"),
                EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}"),
                EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}"),
            ) to "${Lifecycle.AGGREGATE_DELETED}@1",
            listOf(
                EventRecord("example.order.OrderCancelled", 1, "{}"),
                EventRecord(Lifecycle.AGGREGATE_DELETED, 2, "{}"),
            ) to "${Lifecycle.AGGREGATE_DELETED}@2",
            listOf(
                EventRecord("example.order.OrderTransferred", 1, "{}"),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2"}"""),
            ) to "${Lifecycle.OWNER_TRANSFERRED}@1",
            listOf(
                EventRecord("example.order.OrderTransferred", 1, """{"toOwnerId":null}"""),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":null}"""),
            ) to "${Lifecycle.OWNER_TRANSFERRED}@1",
            listOf(
                EventRecord("example.order.OrderTransferred", 1, "[1]"),
                EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2"}"""),
            ) to "${Lifecycle.OWNER_TRANSFERRED}@1",
        )
        cases.forEach { (events, refused) ->
            reverter.problemsOf(paid.copyWith(events = events)).assert()
                .containsExactly("the V10 event $refused of example.order has no 9.x event in the map")
        }
    }

    @Test
    fun `a decimal Decimal128 cannot hold exactly is refused by event and field name instead of NumberFormatException`() {
        val tooManyDigits = "12345678901234567890123456789012345.67"
        val outOfRange = "1e7000"
        val wideEvent = paid.copyWith(
            events = listOf(
                EventRecord(
                    "example.order.OrderPaid",
                    1,
                    """{"amount":$tooManyDigits,"items":[{"rate":$outOfRange}],"count":42,"big":9223372036854775807}""",
                ),
            ),
        )
        val problems = reverter().problemsOf(wideEvent)
        problems.size.assert().isEqualTo(2)
        problems[0].assert().contains("example.order.OrderPaid@1", "at amount", "Decimal128")
        problems[1].assert().contains("example.order.OrderPaid@1", "at items[0].rate", "Decimal128")
        assertThrows<MigrationException> { reverter().revert(wideEvent) }
            .message.assert().contains("example.order.OrderPaid@1", "at amount", "Decimal128")

        val rootWide = paid.copyWith(
            events = listOf(EventRecord("example.order.OrderPaid", 1, tooManyDigits)),
        )
        reverter().problemsOf(rootWide).single().assert().contains("example.order.OrderPaid@1", "Decimal128")

        // Each by the kind of its reason, never by the number, nor when a tag attribute of another type holds it.
        problems[0].assert().contains("(more than 34 significant digits)")
        problems[1].assert().contains("(exponent outside Decimal128 range)")
        val tagged = reverter(taggingEach).problemsOf(
            holding("OrderTagged", """{"region":$tooManyDigits,"teams":[],"flag":null,"scores":[$outOfRange]}"""),
        )
        listOf("attribute region", "attribute scores", "at region", "at scores[0]").forEachIndexed { index, named ->
            tagged[index].assert().contains("example.order.OrderTagged@1", named)
        }
        (problems + reverter().problemsOf(rootWide) + tagged).forEach {
            it.assert().doesNotContain(tooManyDigits, outOfRange, "1E+7000")
        }

        assertThrows<MigrationException> {
            NineXBson.bsonOf(
                WowJson.mapper.readTree("""{"items":[{"amount":$tooManyDigits}]}"""),
                context = "example.order v3 event OrderPaid@1",
            )
        }.also { failure ->
            failure.message.assert().contains(
                "example.order v3 event OrderPaid@1",
                "field items[0].amount",
                "Decimal128",
            )
            failure.cause.assert().isInstanceOf(NumberFormatException::class.java)
        }
        assertThrows<MigrationException> {
            NineXBson.bsonOf(WowJson.mapper.readTree(outOfRange))
        }.message.assert().contains("Cannot write value as BSON Decimal128")
    }

    @Test
    fun `a V10 event carrying a renamed 9x field name should be refused on rollback`() {
        val renamedMap = NineXExample.map.order {
            copy(
                events = events.map { event ->
                    if (event.from == "order_paid") {
                        event.copy(fields = mapOf("oldAmount" to "amount"))
                    } else {
                        event
                    }
                },
            )
        }
        val colliding = paid.copyWith(
            events = listOf(
                EventRecord("example.order.OrderPaid", 1, """{"amount":100,"oldAmount":20}"""),
            ),
        )
        reverter(renamedMap).problemsOf(colliding).single().assert().contains("oldAmount", "amount")
        assertThrows<MigrationException> { reverter(renamedMap).revert(colliding) }
            .message.assert().contains("oldAmount", "amount")
    }

    /** The example's map, its `order_paid` renaming [fields]. */
    private fun renaming(vararg fields: Pair<String, String>): MigrationMap = NineXExample.map.order {
        copy(events = events.map { if (it.from == "order_paid") it.copy(fields = mapOf(*fields)) else it })
    }

    /** The example's map with 9.x's tags event, its tag key `region` written as [attribute] and its [fields] renamed. */
    private fun tagging(vararg fields: Pair<String, String>, attribute: String = "region"): MigrationMap =
        NineXExample.map.order {
            copy(
                tags = listOf(TagMapping("region", attribute)),
                events = events +
                    EventMapping(MapDrafter.TAGS_EVENT, to = "OrderTagged", tags = true, fields = mapOf(*fields)),
            )
        }

    /** A stream of one V10 event [name] holding [body]. */
    private fun holding(name: String, body: String) =
        paid.copyWith(events = listOf(EventRecord("example.order.$name", 1, body)))

    /** The refusal of the field [field] of the event [name], as 9.x's field of that name is its field [renamed]. */
    private fun renamedProblem(name: String, field: String, renamed: String): String =
        "the V10 event example.order.$name@1 of example.order holds the field $field, but 9.x's $field is its field " +
            "$renamed in the map"

    @Test
    fun `a field that bears the 9x name of a renamed one should be refused in any order, and its value never named`() {
        val rename = renaming("oldAmount" to "amount")
        val chain = renaming("a" to "b", "b" to "c")
        val cases = listOf(
            Triple(rename, """{"amount":100,"oldAmount":"private-text"}""", "oldAmount" to "amount"),
            Triple(rename, """{"oldAmount":"private-text","amount":100}""", "oldAmount" to "amount"),
            Triple(rename, """{"oldAmount":"private-text"}""", "oldAmount" to "amount"),
            Triple(rename, """{"oldAmount":null}""", "oldAmount" to "amount"),
            Triple(chain, """{"a":1,"b":2}""", "a" to "b"),
            Triple(chain, """{"c":3,"b":2,"a":"private-text"}""", "a" to "b"),
        )
        cases.forEach { (map, body, refused) ->
            val record = holding("OrderPaid", body)
            val (field, renamed) = refused
            reverter(map).problemsOf(record).assert().describedAs(body)
                .containsExactly(renamedProblem("OrderPaid", field, renamed))
            assertThrows<MigrationException> { reverter(map).revert(record) }
                .message.assert().contains(field).doesNotContain("private-text")
        }
    }

    @Test
    fun `chained, swapped and unchanged names should go back one to one and convert into the same event`() {
        val cases = listOf(
            Triple(renaming("oldAmount" to "amount"), """{"amount":1,"note":"n"}""", """{"oldAmount":1,"note":"n"}"""),
            Triple(renaming("a" to "b", "b" to "c"), """{"b":1,"c":2}""", """{"a":1,"b":2}"""),
            Triple(renaming("a" to "b", "b" to "a"), """{"a":1,"b":2}""", """{"b":1,"a":2}"""),
            Triple(renaming("x" to "x"), """{"x":1,"y":2}""", """{"x":1,"y":2}"""),
        )
        cases.forEach { (map, body, nineX) ->
            val record = holding("OrderPaid", body)
            reverter(map).problemsOf(record).assert().describedAs(body).isEmpty()
            val back = reverter(map).revert(record)
            back.events.single().body.toString().assert().isEqualTo(nineX)
            StreamConverter(
                plan(map)
            ) { NineXExample.IMPORTED_AT }.convert(back).events.assert().isEqualTo(record.events)
        }
    }

    @Test
    fun `a field of the tags event that would go back as its tags should be refused in any order`() {
        val goesBackAsTags = "which would go back as 9.x's tags, where the event's tags go"
        val cases = listOf(
            Triple(tagging(), """{"region":"east","tags":"private-text"}""", "holds the field tags, $goesBackAsTags"),
            Triple(tagging(), """{"tags":"private-text","region":"east"}""", "holds the field tags, $goesBackAsTags"),
            Triple(
                tagging("tags" to "labels"),
                """{"region":"east","labels":"private-text"}""",
                "holds the field labels, $goesBackAsTags",
            ),
            Triple(
                tagging("tags" to "labels"),
                """{"labels":"private-text","region":"east"}""",
                "holds the field labels, $goesBackAsTags",
            ),
        )
        cases.forEach { (map, body, refused) ->
            val record = holding("OrderTagged", body)
            reverter(map).problemsOf(record).assert().describedAs(body)
                .containsExactly("the V10 event example.order.OrderTagged@1 of example.order $refused")
            assertThrows<MigrationException> { reverter(map).revert(record) }
                .message.assert().doesNotContain("private-text")
        }
        // Its other fields are refused as any event's are.
        reverter(tagging("dept" to "division")).problemsOf(holding("OrderTagged", """{"region":"east","dept":"d"}"""))
            .assert().containsExactly(renamedProblem("OrderTagged", "dept", "division"))
    }

    @Test
    fun `an access attribute should go back into the tags, whatever field of the event has its name`() {
        val cases = listOf(
            // The attribute has the 9.x name of a renamed field, then the name of the tags themselves.
            Triple(
                tagging("region" to "area"),
                """{"region":"east","area":"north"}""",
                """{"region":"north","tags":{"region":["east"]}}""",
            ),
            Triple(
                tagging(attribute = "tags"),
                """{"tags":"east","note":"n"}""",
                """{"note":"n","tags":{"region":["east"]}}""",
            ),
        )
        cases.forEach { (map, body, nineX) -> goesBack(map, body, nineX) }
    }

    /** The tags event of [body] goes back as [nineX] by [map], and that converts into the same event. */
    private fun goesBack(map: MigrationMap, body: String, nineX: String) {
        val record = holding("OrderTagged", body)
        reverter(map).problemsOf(record).assert().describedAs(body).isEmpty()
        val back = reverter(map).revert(record)
        back.events.single().body.assert().describedAs(body).isEqualTo(json(nineX))
        val converted = StreamConverter(plan(map)) { NineXExample.IMPORTED_AT }.convert(back).events.single()
        json(converted.body).assert().describedAs(body).isEqualTo(json(body))
    }

    /** The example's map with 9.x's tags event, its tag keys written as an attribute of each type. */
    private val taggingEach: MigrationMap = tagging().order {
        copy(
            tags = tags + TagMapping("team", "teams") + TagMapping("paid", "flag") + TagMapping("score", "scores"),
        )
    }

    @Test
    fun `an access attribute of each type should go back as strings, and convert into the same values`() {
        goesBack(
            taggingEach,
            """{"region":"east","teams":["b","a"],"flag":true,"scores":[3,-1,9223372036854775807],"note":"n"}""",
            """{"note":"n","tags":{"region":["east"],"team":["b","a"],"paid":["true"],""" +
                """"score":["3","-1","9223372036854775807"]}}""",
        )
        goesBack(
            taggingEach,
            """{"region":null,"teams":[],"flag":null,"scores":[]}""",
            """{"tags":{}}""",
        )
    }

    @Test
    fun `an access attribute 9x's tags would not give back as it is should be refused by name, its value never named`() {
        val whole = mapOf("region" to "\"east\"", "teams" to "[\"a\"]", "flag" to "true", "scores" to "[1]")
        val long = "\"${"private-text".repeat(AccessValues.MAX_VALUE_BYTES)}\""
        val cases = mapOf(
            "region" to listOf(null, "7", "[\"private-text\"]", "[\"private-text\",\"b\"]", "{\"private-text\":1}", long),
            "teams" to listOf(
                null,
                "null",
                "\"private-text\"",
                "[\"private-text\",\"private-text\"]",
                "[\"private-text\",null]",
                "[7]",
                "[[\"private-text\"]]",
                "{\"private-text\":1}",
            ),
            "flag" to listOf(null, "\"true\"", "\"private-text\"", "1", "[true]"),
            "scores" to listOf(null, "3", "[\"3\"]", "[3,3]", "[1.5]", "[9223372036854775808]", "[\"private-text\"]"),
        )
        cases.forEach { (name, values) ->
            values.forEach { value ->
                val fields = if (value == null) whole - name else whole + (name to value)
                val body = fields.entries.joinToString(",", "{", "}") { (field, text) -> "\"$field\":$text" }
                val record = holding("OrderTagged", body)
                val about = "$name: ${value?.take(40)}"
                reverter(taggingEach).problemsOf(record).assert().describedAs(about).containsExactly(
                    "the V10 event example.order.OrderTagged@1 of example.order does not hold the access attribute " +
                        "$name as 9.x's tags would give it back: it lacks it, holds it in another type or too long, " +
                        "or lists a value twice or a null",
                )
                assertThrows<MigrationException> { reverter(taggingEach).revert(record) }
                    .message.assert().contains(name).doesNotContain("private-text")
            }
        }
        reverter(taggingEach).problemsOf(holding("OrderTagged", "{}")).size.assert().isEqualTo(cases.size)
    }

    @Test
    fun `an access attribute the V10 aggregate does not declare should be refused, as the conversion refuses it`() {
        val reverter = StreamReverter(MigrationPlan(tagging(), NineXExample.manifest)) { _, _ -> emptyList() }
        reverter.problemsOf(holding("OrderTagged", """{"region":"east"}""")).single()
            .assert().contains("does not hold the access attribute region")
    }

    @Test
    fun `a payload that is no object should be refused of the tags event, and go back as stored of another`() {
        val payloads = mapOf("[\"private-text\"]" to "ARRAY", "\"private-text\"" to "STRING", "null" to "NULL")
        payloads.forEach { (body, type) ->
            val tagged = holding("OrderTagged", body)
            reverter(tagging()).problemsOf(tagged).assert().describedAs(body).containsExactly(
                "the V10 event example.order.OrderTagged@1 of example.order has a non-object payload ($type), which " +
                    "9.x's tags event does not hold",
            )
            assertThrows<MigrationException> { reverter(tagging()).revert(tagged) }
                .message.assert().doesNotContain("private-text")
            reverter(tagging()).revert(holding("OrderPaid", body)).events.single().body
                .assert().describedAs(body).isEqualTo(json(body))
        }
    }

    @Test
    fun `a refused field should not decide whether the lifecycle event after it is the composed one`() {
        val reverter = reverter(lifecycleMap)
        listOf(
            """{"newOwner":"customer-2","toOwnerId":"customer-3"}""",
            """{"toOwnerId":"customer-3","newOwner":"customer-2"}""",
        ).forEach { body ->
            val record = paid.copyWith(
                events = listOf(
                    EventRecord("example.order.OrderReassigned", 1, body),
                    EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2"}"""),
                ),
            )
            reverter.problemsOf(record).assert().describedAs(body)
                .containsExactly(renamedProblem("OrderReassigned", "toOwnerId", "newOwner"))
            assertThrows<MigrationException> { reverter.revert(record) }
        }
    }

    @Test
    fun `an event without the lifecycle event its mapping composes should be refused, as 9x would read one`() {
        val reverter = reverter(lifecycleMap)
        val cancelled = EventRecord("example.order.OrderCancelled", 1, """{"reason":"private-text"}""")
        val problem = "the V10 event example.order.OrderCancelled@1 of example.order has no " +
            "${Lifecycle.AGGREGATE_DELETED} right after it, which the map composes with its 9.x event order_cancelled"
        listOf(
            listOf(cancelled),
            listOf(cancelled, EventRecord("example.order.OrderPaid", 1, """{"amount":5,"paid":true}""")),
        ).forEach { events ->
            val record = paid.copyWith(events = events)
            reverter.problemsOf(record).assert().containsExactly(problem)
            assertThrows<MigrationException> { reverter.revert(record) }
                .message.assert().contains(problem).doesNotContain("private-text")
        }

        // Beside another problem, which may be why it is lacking, that one alone is named.
        val noted = listOf(cancelled, EventRecord("example.order.OrderNoted", 1, "{}"))
        reverter.problemsOf(paid.copyWith(events = noted)).assert()
            .containsExactly("the V10 event example.order.OrderNoted@1 of example.order has no 9.x event in the map")
    }
}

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

package me.ahoo.wow.spi.json.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** A snapshot as the record a snapshot query and a state read answer, and back. */
class ReadRecordsTest {
    private val type = AggregateType("shop", "cart")
    private val ref = type.ref("acme", "c-1")
    private val state: JsonNode = WowJson.mapper.createObjectNode().put("items", 2)

    @Test
    fun `a snapshot should be its record and read back, an anonymous operator as null`() {
        val snapshot = Snapshot.of(
            ref,
            3,
            Scope("alice", null),
            mapOf("region" to listOf("east")),
            false,
            null,
            10,
            20,
            state,
            Operator.of("creator", "acme"),
            mapOf("remind" to ScheduleRule.At.of(5)),
        )
        val record = snapshot.toRecord()
        record[SnapshotFields.OPERATOR].isNull.assert().isTrue()
        record[SnapshotFields.FIRST_OPERATOR][OperatorFields.ID].asString().assert().isEqualTo("creator")
        record[SnapshotFields.SPACE_ID].isNull.assert().isTrue()
        record.toSnapshot(type, JsonNode::class.java).assert().isEqualTo(snapshot)
    }

    /** A state holding its collections in getter-only properties, filled by sourcing. */
    class Basket(val id: String) {
        val items = sortedSetOf<String>()
        val counts = mutableMapOf<String, Int>()
    }

    @Test
    fun `a typed snapshot record should fill the state's getter-only collections`() {
        val basket = Basket("c-1").apply {
            items += listOf("pear", "apple")
            counts["apple"] = 2
        }
        val snapshot = Snapshot.of(
            ref,
            2,
            Scope.NONE,
            emptyMap(),
            false,
            null,
            10,
            20,
            WowJson.mapper.valueToTree<JsonNode>(basket),
            null,
            emptyMap(),
        )
        val read = snapshot.toRecord().toSnapshot(type, Basket::class.java).state
        read.items.assert().containsExactly("apple", "pear")
        read.counts.assert().isEqualTo(mapOf("apple" to 2))
    }

    /** A state holding an enumeration, which every state, event and command may (#6657). */
    data class Order(val id: String, val status: Status) {
        enum class Status { PAID, SHIPPED }
    }

    @Test
    fun `a typed snapshot record should read the state's enumerations by name`() {
        val order = Order("o-1", Order.Status.SHIPPED)
        val snapshot = Snapshot.of(
            ref,
            2,
            Scope.NONE,
            emptyMap(),
            false,
            null,
            10,
            20,
            WowJson.mapper.valueToTree<JsonNode>(order),
            null,
            emptyMap(),
        )
        snapshot.toRecord().toSnapshot(type, Order::class.java).state.assert().isEqualTo(order)
    }

    @Test
    fun `a record without operators or schedules should read as none`() {
        val record = WowJson.mapper.createObjectNode()
            .put(SnapshotFields.TENANT_ID, "acme")
            .put(SnapshotFields.AGGREGATE_ID, "c-1")
            .put(SnapshotFields.VERSION, 1)
            .put(SnapshotFields.DELETED, false)
            .put(SnapshotFields.FIRST_EVENT_TIME, 1)
            .put(SnapshotFields.LAST_EVENT_TIME, 2)
        record.set(SnapshotFields.STATE, state)
        val read = record.toSnapshot(type, JsonNode::class.java)
        read.operator.assert().isNull()
        read.firstOperator.assert().isNull()
        read.schedules.assert().isEmpty()
        read.access.assert().isEmpty()
        read.scope.assert().isEqualTo(Scope.NONE)
        // An explicit null too.
        record.putNull(SnapshotFields.SCHEDULES)
        record.toSnapshot(type, JsonNode::class.java).schedules.assert().isEmpty()
    }

    @Test
    fun `an operator stored without actedElsewhere should read as one that acted in its own scope`() {
        val record = Snapshot.of(ref, 1, Scope.NONE, emptyMap(), false, null, 1, 2, state, null, emptyMap()).toRecord()
        record.putObject(SnapshotFields.OPERATOR).put(OperatorFields.ID, "alice").put(OperatorFields.TENANT_ID, "acme")
        record.toSnapshot(type, JsonNode::class.java).operator.assert().isEqualTo(Operator.of("alice", "acme"))
    }

    @Test
    fun `an events record should keep a body masked whole as null, and refuse an event whose body it does not hold`() {
        fun record(vararg events: String) = WowJson.mapper.readTree(
            """{"tenantId":"acme","aggregateId":"c-1","version":2,"commitTime":5,"commandId":"c","requestId":"r",""" +
                """"commandType":"shop.cart.Add","events":[${events.joinToString(",")}]}""",
        ) as ObjectNode
        val stream = record(
            """{"name":"shop.cart.Frozen","revision":1,"body":null}""",
            """{"name":"shop.cart.Noted","revision":1,"body":{"n":1}}""",
        ).toEventStream(type) { _, _ -> null }
        // A body the node masked whole stays the JSON null; one of no class is the tree.
        (stream.events[0].body as JsonNode).isNull.assert().isTrue()
        (stream.events[1].body as ObjectNode)["n"].asInt().assert().isEqualTo(1)
        // A record a projection left without the body is no masked event: a typed row refuses it.
        assertThrows<IllegalStateException> {
            record("""{"name":"shop.cart.Noted","revision":1}""").toEventStream(type) { _, _ -> null }
        }.message.assert().isEqualTo("A typed row needs the field body: query it through dynamic().")
    }

    @Test
    fun `a schedule's event whose command is masked whole reads as no body, one whose command is held as its class`() {
        fun record(command: String?) = WowJson.mapper.readTree(
            """{"tenantId":"acme","aggregateId":"c-1","version":2,"commitTime":5,"commandId":"c","requestId":"r",""" +
                """"commandType":"shop.cart.Add","events":[{"name":"${Schedules.SCHEDULE_SET}","revision":1,""" +
                """"body":{"key":"k","rule":{"type":"after","millis":60000},""" +
                """"target":{"type":{"context":"notice","name":"letter"},"tenantId":"acme","id":"l-1"},""" +
                """"commandType":"notice.letter.SendLetter"${command?.let { ""","command":$it""" }.orEmpty()}}}]}""",
        ) as ObjectNode
        val classOf: (String, Int) -> Class<*>? = { name, _ ->
            if (name == Schedules.SCHEDULE_SET) ScheduleSet::class.java else null
        }
        // The node holds no schema of the command: it answered the command `null`, which a ScheduleSet cannot hold.
        val masked = record("null").toEventStream(type, classOf).events.single()
        masked.name.assert().isEqualTo(Schedules.SCHEDULE_SET)
        (masked.body as JsonNode).isNull.assert().isTrue()
        val held = record("""{"note":"n"}""").toEventStream(type, classOf).events.single().body as ScheduleSet
        held.commandType.assert().isEqualTo("notice.letter.SendLetter")
        held.command["note"].asString().assert().isEqualTo("n")
        // A body that holds no command at all is no masked one: it does not read as its class.
        assertThrows<RuntimeException> { record(null).toEventStream(type, classOf) }
    }

    @Test
    fun `a schedule's event read as a tree keeps its body, the masked command null in it`() {
        // A reader that knows no class of the schedule's event, as the client knows a contract's events alone.
        val record = WowJson.mapper.readTree(
            """{"tenantId":"acme","aggregateId":"c-1","version":2,"commitTime":5,"commandId":"c","requestId":"r",""" +
                """"commandType":"shop.cart.Add","events":[{"name":"${Schedules.SCHEDULE_SET}","revision":1,""" +
                """"body":{"key":"k","commandType":"notice.letter.SendLetter","command":null}}]}""",
        ) as ObjectNode
        val body = record.toEventStream(type) { _, _ -> null }.events.single().body as ObjectNode
        body["key"].asString().assert().isEqualTo("k")
        body["commandType"].asString().assert().isEqualTo("notice.letter.SendLetter")
        body["command"].isNull.assert().isTrue()
    }

    @Test
    fun `snapshot records should refuse coerced scalar and container kinds without quoting values`() {
        val canary = "secret-canary"
        val baseSnapshot = Snapshot.of(
            ref,
            2,
            Scope("alice", "s-1"),
            emptyMap(),
            false,
            Operator.of("alice", "acme"),
            10,
            20,
            state,
            Operator.of("creator", "acme"),
            mapOf("remind" to ScheduleRule.At.of(5)),
        ).toRecord()
        // Unknown fields are ignored, and an explicit null actedElsewhere reads as false.
        baseSnapshot.deepCopy().apply {
            put("unknownField", 1)
            (get(SnapshotFields.OPERATOR) as ObjectNode).put("futureField", true)
                .putNull(OperatorFields.ACTED_ELSEWHERE)
        }.toSnapshot(type, JsonNode::class.java).operator!!.actedElsewhere.assert().isFalse()

        fun badSnapshot(field: String, mutate: ObjectNode.() -> Unit) {
            val copy = baseSnapshot.deepCopy().apply(mutate)
            val failure = assertThrows<IllegalArgumentException> { copy.toSnapshot(type, JsonNode::class.java) }
            failure.message.assert().describedAs(field).contains(field).doesNotContain(canary)
        }
        listOf("1.9", "1.0", "\"2-$canary\"", "true", "999999999999").map(WowJson.mapper::readTree).forEach { badInt ->
            badSnapshot(SnapshotFields.VERSION) { set(SnapshotFields.VERSION, badInt) }
        }
        listOf("2.9", "2.0", "\"5-$canary\"", "false", "999999999999999999999").map(WowJson.mapper::readTree)
            .forEach { badLong ->
                badSnapshot(SnapshotFields.FIRST_EVENT_TIME) { set(SnapshotFields.FIRST_EVENT_TIME, badLong) }
                badSnapshot(SnapshotFields.LAST_EVENT_TIME) { set(SnapshotFields.LAST_EVENT_TIME, badLong) }
            }
        badSnapshot(SnapshotFields.DELETED) { put(SnapshotFields.DELETED, "false-$canary") }
        badSnapshot(SnapshotFields.DELETED) { put(SnapshotFields.DELETED, 0) }
        badSnapshot(SnapshotFields.TENANT_ID) { put(SnapshotFields.TENANT_ID, 7) }
        badSnapshot(SnapshotFields.AGGREGATE_ID) { put(SnapshotFields.AGGREGATE_ID, false) }
        badSnapshot(SnapshotFields.OWNER_ID) { put(SnapshotFields.OWNER_ID, true) }
        badSnapshot(SnapshotFields.SPACE_ID) { put(SnapshotFields.SPACE_ID, 9) }
        badSnapshot(SnapshotFields.OPERATOR) { put(SnapshotFields.OPERATOR, "alice-$canary") }
        badSnapshot(SnapshotFields.FIRST_OPERATOR) { putArray(SnapshotFields.FIRST_OPERATOR) }
        badSnapshot(OperatorFields.ACTED_ELSEWHERE) {
            (get(SnapshotFields.OPERATOR) as ObjectNode).put(OperatorFields.ACTED_ELSEWHERE, "yes-$canary")
        }
        badSnapshot(SnapshotFields.SCHEDULES) { put(SnapshotFields.SCHEDULES, false) }
        badSnapshot(SnapshotFields.SCHEDULES) { putArray(SnapshotFields.SCHEDULES) }
        badSnapshot(SnapshotFields.SCHEDULES) { putObject(SnapshotFields.SCHEDULES).putNull("remind-$canary") }
        badSnapshot(SnapshotFields.SCHEDULES) { putObject(SnapshotFields.SCHEDULES).put("remind-$canary", 7) }
    }

    @Test
    fun `event stream records should refuse coerced scalar and container kinds without quoting values`() {
        val canary = "secret-canary"
        val baseStream = WowJson.mapper.readTree(
            """{"tenantId":"acme","aggregateId":"c-1","version":2,"commitTime":5,"commandId":"c","requestId":"r",""" +
                """"commandType":"shop.cart.Add","events":[{"name":"shop.cart.Noted","revision":1,"body":{"n":1}}]}""",
        ) as ObjectNode
        baseStream.deepCopy().apply {
            put("futureField", "x")
            (get(EventStreamFields.EVENTS)[0] as ObjectNode).put("futureEventField", 1)
        }.toEventStream(type) { _, _ -> null }.version.assert().isEqualTo(2)

        fun badStream(field: String, mutate: ObjectNode.() -> Unit) {
            val copy = baseStream.deepCopy().apply(mutate)
            val failure = assertThrows<IllegalArgumentException> { copy.toEventStream(type) { _, _ -> null } }
            failure.message.assert().describedAs(field).contains(field).doesNotContain(canary)
        }
        badStream(EventStreamFields.VERSION) { set(EventStreamFields.VERSION, WowJson.mapper.readTree("1.9")) }
        badStream(EventStreamFields.VERSION) { put(EventStreamFields.VERSION, "2-$canary") }
        badStream(EventStreamFields.COMMIT_TIME) { set(EventStreamFields.COMMIT_TIME, WowJson.mapper.readTree("2.9")) }
        badStream(EventStreamFields.COMMIT_TIME) { put(EventStreamFields.COMMIT_TIME, "5-$canary") }
        badStream(EventStreamFields.COMMAND_ID) { put(EventStreamFields.COMMAND_ID, 42) }
        badStream(EventStreamFields.REQUEST_ID) { put(EventStreamFields.REQUEST_ID, true) }
        badStream(EventStreamFields.COMMAND_TYPE) { putObject(EventStreamFields.COMMAND_TYPE) }
        badStream(EventStreamFields.EVENTS) { put(EventStreamFields.EVENTS, false) }
        badStream(EventStreamFields.EVENTS) { putObject(EventStreamFields.EVENTS) }
        badStream(EventStreamFields.EVENTS) { put(EventStreamFields.EVENTS, "[]-$canary") }
        badStream("${EventStreamFields.EVENTS}[0]") { putArray(EventStreamFields.EVENTS).add("bad-$canary") }
        badStream("${EventStreamFields.EVENTS}[0]") { putArray(EventStreamFields.EVENTS).addNull() }
        badStream(EventFields.NAME) { (get(EventStreamFields.EVENTS)[0] as ObjectNode).put(EventFields.NAME, 123) }
        badStream(EventFields.REVISION) {
            (get(EventStreamFields.EVENTS)[0] as ObjectNode).set(EventFields.REVISION, WowJson.mapper.readTree("1.9"))
        }
        badStream(EventFields.REVISION) {
            (get(EventStreamFields.EVENTS)[0] as ObjectNode).put(EventFields.REVISION, "2-$canary")
        }
    }
}

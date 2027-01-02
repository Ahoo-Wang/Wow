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

package me.ahoo.wow.spi.transport

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** The Kafka envelope of design 08 §8 (decisions D58, D59) and the state events it carries. */
class EnvelopeCodecTest {
    private val ref = AggregateType("shop", "order").ref("t1", "o-1")
    private val wait = WaitContext(
        "w-1",
        Origin("shop-service", "node-1"),
        listOf(Hop.handled("OrderView.onEvent", "shop")),
        1_000L,
    )

    private fun tree(json: String) = WowJson.mapper.readTree(json)

    private fun record(state: PublishedState? = PublishedState(2, "f1", tree(ExactJson.NUMBERS))) = StateEventRecord(
        ref = ref,
        version = 2,
        commandId = "c-2",
        requestId = "r-2",
        commandType = "shop.order.Pay",
        commitTime = 42L,
        events = listOf(StateEventPayload("shop.order.Paid", 2, tree("""{"amount":2.50}"""))),
        state = state,
        scope = Scope("alice", "space-1"),
        deleted = false,
        access = mapOf(
            "owner" to "alice",
            "space" to "space-1",
            "region" to "eu",
            "level" to 2L,
            "teams" to listOf("a", "b")
        ),
        causation = Causation("root", "shop.cart/t1/alice@3"),
        headers = mapOf("app" to "web"),
        operator = Operator("alice", "t0", actedElsewhere = true),
        transport = Transport(wait, mapOf("traceparent" to "00-1-2-01")),
        appendId = "append-2",
    )

    @Test
    fun `a state event should keep its facts, state and numbers through the wire`() {
        val record = record()
        val read = EnvelopeCodec.stateEventOf(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(record)))
        read.assert().isEqualTo(record)
        read.id.assert().isEqualTo("shop.order/t1/o-1@2")
        val state = WowJson.mapper.writeValueAsString(read.state!!.state)
        ExactJson.of(state).assert().isEqualTo(ExactJson.of(ExactJson.NUMBERS))
        WowJson.mapper.writeValueAsString(read.events.single().body).assert().isEqualTo("""{"amount":2.50}""")
    }

    @Test
    fun `the value should embed the payload and the state as JSON objects`() {
        val value = tree(String(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(record()))))
        value.properties().map { it.key }.assert()
            .containsExactly("format", "kind", "id", "type", "payload", "transport")
        value["format"].intValue().assert().isEqualTo(1)
        value["kind"].stringValue().assert().isEqualTo("state-event")
        value["id"].stringValue().assert().isEqualTo("shop.order/t1/o-1@2")
        value["type"].stringValue().assert().isEqualTo("shop.order")
        val payload = value["payload"]
        payload.properties().map { it.key }.assert().containsExactly(
            "ref", "version", "commandId", "requestId", "commandType", "commitTime", "appendId", "events", "state",
            "scope", "deleted", "access", "accessVersion", "accessEpoch", "causation", "headers", "operator",
        )
        payload["operator"].properties().map { it.key }.assert().containsExactly("id", "tenantId", "actedElsewhere")
        payload["events"][0]["body"]["amount"].isNumber.assert().isTrue()
        payload["state"]["schemaFingerprint"].stringValue().assert().isEqualTo("f1")
        payload["state"]["state"].isObject.assert().isTrue()
        value["transport"].properties().map { it.key }.assert().containsExactly("wait", "trace")
        val origin = value["transport"]["wait"]["origin"]
        origin.properties().map { it.key }.assert().containsExactly("node", "service")
        origin["node"].stringValue().assert().isEqualTo("node-1")
        origin["service"].stringValue().assert().isEqualTo("shop-service")
        origin.has("address").assert().isFalse()
    }

    @Test
    fun `a state event without its state should carry a null state`() {
        val record = record(state = null).copyWith(transport = null)
        val value = tree(String(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(record))))
        value["payload"]["state"].isNull.assert().isTrue()
        value["transport"].isNull.assert().isTrue()
        EnvelopeCodec.stateEventOf(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(record))).assert().isEqualTo(record)
    }

    @Test
    fun `a state event should name the append of its commit, and one that names none be refused by the field`() {
        val written = EnvelopeCodec.stateEvent(record())
        written.payload["appendId"].stringValue().assert().isEqualTo(record().appendId)
        EnvelopeCodec.stateEventOf(EnvelopeCodec.encode(written)).appendId.assert().isEqualTo(record().appendId)
        unnamed(written).forEach { payload ->
            assertThrows<IllegalArgumentException> {
                EnvelopeCodec.stateEventOf(Envelope(written.kind, written.id, written.type, payload))
            }.message.assert().contains("appendId")
        }
    }

    /** [written]'s payload with no append named: the field missing, null, not a text, or a text that says nothing. */
    private fun unnamed(written: Envelope): List<ObjectNode> {
        val payload = written.payload as ObjectNode
        return listOf(
            payload.deepCopy().apply { remove("appendId") },
            payload.deepCopy().putNull("appendId"),
            payload.deepCopy().put("appendId", 7),
            payload.deepCopy().put("appendId", ""),
            payload.deepCopy().put("appendId", " "),
        )
    }

    /** The id is whatever text the producer of the message wrote: an error that quoted it would carry it into a log. */
    @Test
    fun `the refusal of a state event that names no append should quote nothing of the envelope's id`() {
        val written = EnvelopeCodec.stateEvent(record())
        unnamed(written).forEach { payload ->
            assertThrows<IllegalArgumentException> {
                EnvelopeCodec.stateEventOf(Envelope(written.kind, "secret-canary\ninjected", written.type, payload))
            }.message.assert().contains("appendId").doesNotContain("secret-canary", "injected", "\n")
        }
    }

    /** No record is made without one, so its field is blanked behind its constructor: the wire holds by itself. */
    @Test
    fun `a record that names no append should be written into no envelope and no message`() {
        val record = record()
        StateEventRecord::class.java.getDeclaredField("appendId").apply { isAccessible = true }.set(record, " ")
        listOf<() -> Any>(
            { EnvelopeCodec.stateEvent(record) },
            { EnvelopeCodec.placed(record, partitions = 4) },
        ).forEach { write ->
            assertThrows<IllegalArgumentException> { write() }.message.assert().contains(record.id, "appendId")
        }
    }

    @Test
    fun `an imported commit should carry the mark, which a commit of V10 leaves out of the payload`() {
        val imported = record().copyWith(transport = null, imported = true)
        listOf(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(imported)), EnvelopeCodec.placed(imported, 1).value)
            .forEach { bytes ->
                tree(String(bytes))["payload"]["imported"].booleanValue().assert().isTrue()
                EnvelopeCodec.stateEventOf(bytes).assert().isEqualTo(imported)
            }
        val made = record().copyWith(transport = null)
        tree(String(EnvelopeCodec.placed(made, 1).value))["payload"].has("imported").assert().isFalse()
        EnvelopeCodec.stateEventOf(EnvelopeCodec.placed(made, 1).value).imported.assert().isFalse()
    }

    @Test
    fun `an envelope a version that recorded tags wrote should read as one not stamped`() {
        val written = EnvelopeCodec.stateEvent(record())
        val payload = (written.payload as ObjectNode).deepCopy().apply {
            remove("access")
            putObject("tags").putArray("region").add("eu")
        }
        EnvelopeCodec.stateEventOf(Envelope(written.kind, written.id, written.type, payload)).access.assert().isNull()
        EnvelopeCodec.stateEventOf(EnvelopeCodec.stateEvent(record())).access.assert().isEqualTo(record().access)
    }

    /** The fields of a state event a reader of a version before the attributes' version knew of them. */
    private data class EarlierStateEvent(val ref: AggregateRef, val version: Int, val access: JsonNode? = null)

    @Test
    fun `the version of the attributes should travel with them, an earlier envelope's reading as none`() {
        // Stamped by the commit at 7, claim epoch 3.
        val stamped = record().copyWith(transport = null, accessVersion = 7, accessEpoch = 3)
        val written = EnvelopeCodec.stateEvent(stamped)
        written.payload["accessVersion"].intValue().assert().isEqualTo(7)
        written.payload["accessEpoch"].intValue().assert().isEqualTo(3)
        EnvelopeCodec.stateEventOf(EnvelopeCodec.encode(written)).assert().isEqualTo(stamped)
        // A commit carries its attributes as of its own version, default epoch 0.
        record().accessVersion.assert().isEqualTo(2)
        record().accessEpoch.assert().isEqualTo(0)
        // An envelope of a version before the fields reads with the attributes, no version, and epoch 0.
        val earlier = (written.payload as ObjectNode).deepCopy().apply {
            remove("accessVersion")
            remove("accessEpoch")
        }
        EnvelopeCodec.stateEventOf(Envelope(written.kind, written.id, written.type, earlier)).let {
            it.access.assert().isEqualTo(record().access)
            it.accessVersion.assert().isNull()
            it.accessEpoch.assert().isEqualTo(0)
        }
        // A reader of that version reads this one's payload into the fields it knows, the version passed over.
        WowJson.mapper.treeToValue(written.payload, EarlierStateEvent::class.java).let {
            it.version.assert().isEqualTo(2)
            it.access!!["region"].stringValue().assert().isEqualTo("eu")
        }
        // Not stamped, none.
        val none = record().copyWith(transport = null, access = null, accessVersion = null)
        EnvelopeCodec.stateEvent(none).payload["accessVersion"].isNull.assert().isTrue()
        EnvelopeCodec.stateEventOf(EnvelopeCodec.stateEvent(none)).accessVersion.assert().isNull()
    }

    @Test
    fun `an envelope of any format or kind should be one, and another producer's value not`() {
        EnvelopeCodec.isEnvelope(EnvelopeCodec.placed(record(), 1).value).assert().isTrue()
        EnvelopeCodec.isEnvelope("""{"format":2,"kind":"state-event","payload":{}}""".toByteArray()).assert().isTrue()
        EnvelopeCodec.isEnvelope("""{"format":1,"kind":"snapshot"}""".toByteArray()).assert().isTrue()
        // A 9.x state event: its event stream with the state, and no format.
        val nineX = """{"id":"s-1","contextName":"shop","aggregateName":"order","aggregateId":"o-1","version":1,""" +
            """"body":[{"name":"order_paid","revision":"0.0.1","body":{}}],"state":{},"deleted":false}"""
        listOf(
            nineX,
            """{"format":"1","kind":"state-event"}""",
            """{"format":1}""",
            """{"format":1,"kind":123}""",
            "[1]",
            "not json",
            "",
        )
            .forEach { EnvelopeCodec.isEnvelope(it.toByteArray()).assert().describedAs(it).isFalse() }
    }

    @Test
    fun `a message should be keyed by the aggregate ref and repeat the envelope in its headers`() {
        val message = EnvelopeCodec.placed(record(), 8)
        message.key.assert().isEqualTo("shop.order/t1/o-1")
        message.partition.assert().isEqualTo(Partitioner.partitionOf(record().ref, 8))
        // A state event names its log's partition count, for a reader of another log (#6783).
        message.headers.assert().isEqualTo(
            mapOf(
                "wow-format" to "1",
                "wow-kind" to "state-event",
                "wow-type" to "shop.order",
                "wow-partitions" to "8",
            ),
        )
        EnvelopeCodec.stateEventOf(message.value).version.assert().isEqualTo(2)
    }

    @Test
    fun `an envelope placed by its lane should be keyed by it and name no partition count`() {
        val lane = record().ref
        val envelope = Envelope(EnvelopeKind.COMMAND, "c-1", "shop.order.Place", tree("""{"a":1}"""))
        val message = EnvelopeCodec.placed(lane, envelope, 8)
        message.key.assert().isEqualTo("shop.order/t1/o-1")
        message.partition.assert().isEqualTo(Partitioner.partitionOf(lane, 8))
        message.headers.assert().isEqualTo(EnvelopeCodec.headers(envelope))
            .doesNotContainKey(EnvelopeHeaders.PARTITIONS)
        EnvelopeCodec.decode(message.value).assert().isEqualTo(envelope)
        assertThrows<IllegalArgumentException> { EnvelopeCodec.placed(lane, envelope, 3) }
    }

    @Test
    fun `a message should be written byte for byte as its envelope through the JSON tree`() {
        // D269: placed(record, partitions) writes the record at once; the wire must not change from the envelope's tree.
        val bare = record(state = null).let {
            StateEventRecord(
                ref = it.ref,
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Place",
                commitTime = 1L,
                events = listOf(StateEventPayload("shop.order.Placed", 1, tree("""{"items":[]}"""))),
                appendId = "append-1",
            )
        }
        val texts = record(
            state = PublishedState(
                2,
                "f3",
                tree(
                    """{"name":"ü \" é ☃","nested":{"list":[1,2.0,-0.0,1e400,null,true],"big":123456789012345678901234567890.123400},"empty":{}}"""
                ),
            ),
        )
        listOf(record(), record(state = null), bare, texts).forEach { record ->
            val message = EnvelopeCodec.placed(record, 1)
            val envelope = EnvelopeCodec.stateEvent(record)
            String(message.value).assert().isEqualTo(String(EnvelopeCodec.encode(envelope)))
            message.headers.assert().isEqualTo(EnvelopeCodec.headers(envelope) + (EnvelopeHeaders.PARTITIONS to "1"))
            message.key.assert().isEqualTo(record.ref.toString())
        }
    }

    @Test
    fun `a reader should ignore the fields it does not know`() {
        val json = """{"format":1,"kind":"command","id":"c-1","type":"shop.order.Place","payload":{"a":1},
            |"added":true,"transport":{"trace":{"t":"1"},"later":1}}
        """.trimMargin()
        val envelope = EnvelopeCodec.decode(json.toByteArray())
        envelope.assert().isEqualTo(
            Envelope(
                EnvelopeKind.COMMAND,
                "c-1",
                "shop.order.Place",
                tree("""{"a":1}"""),
                Transport(trace = mapOf("t" to "1"))
            ),
        )
    }

    @Test
    fun `a reader should read a hop's stage a newer writer added as UNKNOWN`() {
        val json = """{"format":1,"kind":"command","id":"c-1","type":"shop.order.Place","payload":{},
            |"transport":{"wait":{"waitId":"w-1","origin":{"node":"n-1","service":"s"},
            |"remaining":[{"stage":"delivered","context":"shop","subscription":"OrderView.onEvent"},
            |{"stage":"committed","context":"shop"}],"deadline":1000}}}
        """.trimMargin()
        val hops = checkNotNull(checkNotNull(EnvelopeCodec.decode(json.toByteArray()).transport).wait).remaining
        hops.map { it.stage }.assert().containsExactly(Stage.UNKNOWN, Stage.COMMITTED)
        hops.first().subscription.assert().isEqualTo("OrderView.onEvent")
    }

    @Test
    fun `a reader should refuse another format and an unknown kind`() {
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.decode("""{"format":2,"kind":"command","id":"c","type":"t","payload":{}}""".toByteArray())
        }.message.assert().contains("Envelope format 2")
        // A higher format whose fields changed shape still reports the format mismatch before mapping EnvelopeWire.
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.decode("""{"format":2,"kind":"state-event","body":"binary"}""".toByteArray())
        }.message.assert().contains("Envelope format 2")
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.decode("""{"format":1,"kind":"other","id":"c","type":"t","payload":{}}""".toByteArray())
        }.message.assert().contains("Unknown envelope kind other")
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.decode("""{"format":1,"kind":"future-kind"}""".toByteArray())
        }.message.assert().contains("Unknown envelope kind future-kind")
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.decode("[1,2,3]".toByteArray())
        }
        assertThrows<Exception> {
            EnvelopeCodec.decode("""{"kind":"command","id":"c","type":"t","payload":{}}""".toByteArray())
        }
        assertThrows<Exception> {
            EnvelopeCodec.decode("""{"format":"1","kind":"command","id":"c","type":"t","payload":{}}""".toByteArray())
        }
        assertThrows<Exception> {
            EnvelopeCodec.decode("""{"format":1,"id":"c","type":"t","payload":{}}""".toByteArray())
        }
        assertThrows<Exception> {
            EnvelopeCodec.decode("""{"format":1,"kind":123,"id":"c","type":"t","payload":{}}""".toByteArray())
        }
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.stateEventOf(Envelope(EnvelopeKind.COMMAND_RECEIPT, "c", "t", tree("{}")))
        }
    }

    @Test
    fun `envelope header helpers should recognise Wow headers and refuse higher format or unknown kind`() {
        EnvelopeCodec.hasEnvelopeHeader(mapOf(EnvelopeHeaders.FORMAT to "2")).assert().isTrue()
        EnvelopeCodec.hasEnvelopeHeader(mapOf(EnvelopeHeaders.KIND to "future-kind")).assert().isTrue()
        EnvelopeCodec.hasEnvelopeHeader(mapOf(EnvelopeHeaders.KIND to "   ")).assert().isFalse()
        EnvelopeCodec.hasEnvelopeHeader(emptyMap()).assert().isFalse()
        EnvelopeCodec.hasEnvelopeHeader(mapOf(EnvelopeHeaders.FORMAT to "not-a-number")).assert().isFalse()
        EnvelopeCodec.hasEnvelopeHeader(mapOf(EnvelopeHeaders.FORMAT to "0")).assert().isFalse()
        EnvelopeCodec.checkHeaders(
            mapOf(EnvelopeHeaders.FORMAT to "1", EnvelopeHeaders.KIND to "state-event"),
            EnvelopeKind.STATE_EVENT,
        )
        EnvelopeCodec.checkHeaders(emptyMap(), EnvelopeKind.STATE_EVENT)
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.checkHeaders(mapOf(EnvelopeHeaders.FORMAT to "2"), EnvelopeKind.STATE_EVENT)
        }.message.assert().contains("Envelope format 2")
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.checkHeaders(
                mapOf(EnvelopeHeaders.FORMAT to "1", EnvelopeHeaders.KIND to "future-kind"),
                EnvelopeKind.STATE_EVENT,
            )
        }.message.assert().contains("Unknown envelope kind future-kind")
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.checkHeaders(
                mapOf(EnvelopeHeaders.FORMAT to "1", EnvelopeHeaders.KIND to "command"),
                EnvelopeKind.STATE_EVENT,
            )
        }
    }

    @Test
    fun `stateEventOf should refuse an outer envelope id or type that mismatches its payload without quoting it`() {
        val written = EnvelopeCodec.stateEvent(record())
        val canary = "secret-canary\ninjected"
        listOf(
            "shop.order/t1/o-1@3" to written.type,
            "shop.order/t1/o-2@2" to written.type,
            "shop.order/t2/o-1@2" to written.type,
            canary to written.type,
            written.id to "shop.cart",
            written.id to canary,
        ).forEach { (id, type) ->
            val failure = assertThrows<IllegalArgumentException> {
                EnvelopeCodec.stateEventOf(Envelope(written.kind, id, type, written.payload, written.transport))
            }
            failure.message.assert().doesNotContain("secret-canary", "injected", "\n")
        }
        val mismatchedBytes = EnvelopeCodec.encode(
            Envelope(written.kind, "shop.order/t1/o-1@99", written.type, written.payload, written.transport),
        )
        assertThrows<IllegalArgumentException> { EnvelopeCodec.stateEventOf(mismatchedBytes) }

        listOf("\"PAID\"", "[1]", "7", "true").forEach { nonObjectBody ->
            val nonObjectEvent = record().copyWith(
                events = listOf(StateEventPayload.ofText("shop.order.Paid", 2, nonObjectBody)),
            )
            val decoded = EnvelopeCodec.stateEventOf(EnvelopeCodec.placed(nonObjectEvent, 1).value)
            decoded.events.single().body.assert().isEqualTo(tree(nonObjectBody))
        }
        val payload = written.payload as ObjectNode
        val nullEventBody = payload.deepCopy().apply {
            (get("events")[0] as ObjectNode).putNull("body")
        }
        val nullBodyBytes = EnvelopeCodec.encode(
            Envelope(written.kind, written.id, written.type, nullEventBody, written.transport),
        )
        assertThrows<Exception> { EnvelopeCodec.stateEventOf(nullBodyBytes) }
            .message.assert().contains("body")

        listOf("\"{}\"", "\"secret-canary\"", "[1]", "7", "true").forEach { nonObject ->
            val badState = payload.deepCopy().apply {
                (get("state") as ObjectNode).set("state", tree(nonObject))
            }
            val badStateBytes = EnvelopeCodec.encode(
                Envelope(written.kind, written.id, written.type, badState, written.transport),
            )
            assertThrows<Exception> { EnvelopeCodec.stateEventOf(badStateBytes) }
                .message.assert().contains("state").doesNotContain("secret-canary")
        }
    }

    @Test
    fun `stateEventOf should ignore unknown fields added by a newer minor writer`() {
        val written = EnvelopeCodec.stateEvent(record())
        val payload = (written.payload as ObjectNode).deepCopy().apply {
            put("futureField", "v10.1")
            (get("operator") as ObjectNode).put("futureRole", "admin")
            (get("scope") as ObjectNode).put("futureTenant", "t2")
            (get("causation") as ObjectNode).put("futureHop", 3)
            (get("events").get(0) as ObjectNode).put("futureMeta", true)
            (get("state") as ObjectNode).put("futureChecksum", "abc")
        }
        val read = EnvelopeCodec.stateEventOf(
            Envelope(written.kind, written.id, written.type, payload, written.transport),
        )
        read.assert().isEqualTo(record())
    }

    @Test
    fun `the kinds should be named as on the wire`() {
        EnvelopeKind.entries.map { it.toString() }.assert()
            .containsExactly("state-event", "command", "command-receipt")
        EnvelopeKind.of("command-receipt").assert().isEqualTo(EnvelopeKind.COMMAND_RECEIPT)
        EnvelopeKind.of("unknown").assert().isNull()
    }

    @Test
    fun `a record of a commit whose events were all retired should hold none, and read back so`() {
        val retired = record().copyWith(events = emptyList())
        val read = EnvelopeCodec.stateEventOf(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(retired)))
        read.assert().isEqualTo(retired)
        tree(String(EnvelopeCodec.placed(retired, 1).value))["payload"]["events"].size().assert().isZero()
    }

    /** [record] with one event per entry of [indexes], at that stored position. */
    private fun recordAt(indexes: List<Int?>) = record().copyWith(
        events = indexes.map { StateEventPayload("shop.order.Paid", 2, tree("""{"amount":2.50}"""), it) },
    )

    @Test
    fun `stored positions should travel with their events through the wire`() {
        listOf(listOf(null, 2), listOf(1, 3), listOf(0, 1)).forEach { indexes ->
            val record = recordAt(indexes)
            val message = EnvelopeCodec.placed(record, 1)
            String(message.value).assert()
                .isEqualTo(String(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(record))))
            val read = EnvelopeCodec.stateEventOf(message.value)
            read.assert().isEqualTo(record)
            read.events.map { it.index }.assert().isEqualTo(indexes)
        }
    }

    @Test
    fun `a record should give the stored positions only when an event is not at its place`() {
        recordAt(listOf(null, null)).storedPositions().assert().isNull()
        recordAt(listOf(0, 1)).storedPositions().assert().isNull()
        recordAt(listOf(null, 2)).storedPositions().assert().isEqualTo(listOf(0, 2))
        recordAt(listOf(1, 3)).storedPositions().assert().isEqualTo(listOf(1, 3))
    }

    @Test
    fun `stored positions that do not rise strictly should be refused, made or read`() {
        listOf(
            listOf(1, 1),
            listOf(2, 1),
            listOf(null, 0),
            listOf(2, null),
            listOf(Int.MAX_VALUE, Int.MAX_VALUE),
        ).forEach { indexes ->
            assertThrows<IllegalArgumentException> { recordAt(indexes) }
        }
        val written = EnvelopeCodec.stateEvent(recordAt(listOf(1, 3)))
        val payload = (written.payload as ObjectNode).deepCopy().apply {
            (get("events").get(1) as ObjectNode).put("index", 1)
        }
        assertThrows<IllegalArgumentException> {
            EnvelopeCodec.stateEventOf(Envelope(written.kind, written.id, written.type, payload))
        }
    }

    @Test
    fun `a record should hold a consistent commit`() {
        assertThrows<IllegalArgumentException> { StateEventPayload("e", 1, tree("{}"), -1) }
        assertThrows<IllegalArgumentException> { record(state = PublishedState(3, "f1", tree("{}"))) }
        assertThrows<IllegalArgumentException> { record().copyWith(version = 0) }
        assertThrows<IllegalArgumentException> { record().copyWith(commandId = " ") }
        assertThrows<IllegalArgumentException> { record().copyWith(commandType = "") }
        val blankAppend = assertThrows<IllegalArgumentException> { record().copyWith(appendId = " ") }
        blankAppend.message.assert().contains("appendId")
        assertThrows<IllegalArgumentException> { PublishedState(0, "f1", tree("{}")) }
        assertThrows<IllegalArgumentException> { PublishedState(1, " ", tree("{}")) }
        assertThrows<IllegalArgumentException> { StateEventPayload("", 1, tree("{}")) }
        assertThrows<IllegalArgumentException> { StateEventPayload("e", 0, tree("{}")) }
        assertThrows<IllegalArgumentException> { Envelope(EnvelopeKind.COMMAND, " ", "t", tree("{}")) }
        assertThrows<IllegalArgumentException> { Envelope(EnvelopeKind.COMMAND, "c", "", tree("{}")) }
        assertThrows<IllegalArgumentException> { Envelope(EnvelopeKind.COMMAND, "c", "t", tree("{}"), format = 0) }
        assertThrows<IllegalArgumentException> { PartitionOffsets.of(2, 1) }
    }
}

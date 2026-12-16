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

package me.ahoo.wow.spi.log

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.node.ObjectNode

/** The one form of a transport (finding R5.B-3): the bytes a log stores and the object a message embeds. */
class TransportCodecTest {
    private val wait = WaitContext(
        "w-1",
        Origin("bank-service", "node-1"),
        listOf(Hop.handled("bank.projector", "bank"), Hop.snapshot()),
        1_000L,
    )
    private val full = Transport(
        wait = wait,
        reservations = listOf(ReservationKey("email", "a@b ü"), ReservationKey("login", "x", system = true)),
        trace = mapOf("traceparent" to "00-1-2-01"),
        releases = listOf(ReservationKey("email", "old")),
    )

    @Test
    fun `a transport round-trips through its bytes`() {
        TransportCodec.decode(TransportCodec.encode(full)).assert().isEqualTo(full)
        TransportCodec.decode(TransportCodec.encode(Transport())).assert().isEqualTo(Transport())
    }

    @Test
    fun `absent and empty parts are left out, and a key's system flag only when set`() {
        TransportCodec.encode(Transport()).decodeToString().assert().isEqualTo("{}")
        TransportCodec.encode(Transport(trace = mapOf("t" to "1"))).decodeToString()
            .assert().isEqualTo("""{"trace":{"t":"1"}}""")
        val tree = WowJson.mapper.readTree(TransportCodec.encode(full))
        tree.properties().map { it.key }.assert().containsExactly("wait", "reservations", "trace", "releases")
        tree["wait"].properties().map { it.key }.assert().containsExactly("waitId", "origin", "remaining", "deadline")
        tree["wait"]["origin"].properties().map { it.key }.assert().containsExactly("node", "service")
        tree["wait"]["origin"].has("address").assert().isFalse()
        tree["reservations"][0].has("system").assert().isFalse()
        tree["reservations"][1]["system"].booleanValue().assert().isTrue()
    }

    @Test
    fun `a field a newer version adds is ignored by this one, at every level`() {
        val newer = WowJson.mapper.readTree(TransportCodec.encode(full)) as ObjectNode
        newer.put("priority", 7)
        val wait = newer["wait"] as ObjectNode
        wait.put("hops", 3)
        (wait["origin"] as ObjectNode).put("zone", "z")
        (wait["remaining"][0] as ObjectNode).put("group", "g")
        (newer["reservations"][0] as ObjectNode).put("ttl", 5)
        TransportCodec.decode(WowJson.mapper.writeValueAsBytes(newer)).assert().isEqualTo(full)
    }

    @Test
    fun `a hop's stage a newer writer added should read as UNKNOWN, its subscription kept`() {
        val newer = WowJson.mapper.readTree(TransportCodec.encode(full)) as ObjectNode
        (newer["wait"]["remaining"][0] as ObjectNode).put("stage", "delivered")
        val hops = checkNotNull(TransportCodec.decode(WowJson.mapper.writeValueAsBytes(newer)).wait).remaining
        hops.map { it.stage }.assert().containsExactly(Stage.UNKNOWN, Stage.HANDLED)
        hops.first().subscription.assert().isEqualTo("bank.projector")
        hops.first().context.assert().isEqualTo("bank")
    }

    @Test
    fun `Wow's mapper embeds a transport in the same form`() {
        val embedded = WowJson.mapper.writeValueAsBytes(mapOf("transport" to full))
        val expected = """{"transport":${TransportCodec.encode(full).decodeToString()}}"""
        embedded.decodeToString().assert().isEqualTo(expected)
        WowJson.mapper.readValue(TransportCodec.encode(full), Transport::class.java).assert().isEqualTo(full)
    }

    @Test
    fun `streaming decoder handles explicit nulls, empty collections, all stages, and unknown fields`() {
        val emptyParts = """
            {
              "wait": null,
              "reservations": [],
              "trace": {},
              "releases": [],
              "unknownTop": {"nested": [1, 2]}
            }
        """.trimIndent().toByteArray()
        TransportCodec.decode(emptyParts).assert().isEqualTo(Transport())

        val allStages = """
            {
              "wait": {
                "waitId": "w-all",
                "origin": {"node": "n-1", "service": "svc-1"},
                "remaining": [
                  {"stage": "accepted", "context": "ctx", "subscription": null},
                  {"stage": "committed", "context": null, "subscription": null},
                  {"stage": "handled", "context": "ctx", "subscription": "sub"},
                  {"stage": "future-stage", "context": null, "subscription": "sub-2"}
                ],
                "deadline": 42
              },
              "reservations": [
                {"namespace": "ns", "key": "k1", "system": false},
                {"namespace": "ns", "key": "k2", "system": true}
              ],
              "trace": {"a": "1", "b": "2"},
              "releases": [{"namespace": "ns", "key": "k3"}]
            }
        """.trimIndent().toByteArray()
        val decoded = TransportCodec.decode(allStages)
        decoded.wait!!.remaining.assert().containsExactly(
            Hop.accepted("ctx"),
            Hop.committed(),
            Hop.handled("sub", "ctx"),
            Hop(Stage.UNKNOWN, null, "sub-2"),
        )
        decoded.reservations.assert().containsExactly(
            ReservationKey("ns", "k1", system = false),
            ReservationKey("ns", "k2", system = true),
        )
        decoded.trace.assert().isEqualTo(mapOf("a" to "1", "b" to "2"))
        decoded.releases.assert().containsExactly(ReservationKey("ns", "k3"))
    }

    @Test
    fun `streaming decoder rejects malformed shapes, wrong field types, missing fields, and invalid domain values`() {
        val validWait = """{"waitId":"w-1","origin":{"node":"n-1","service":"svc"},"remaining":[],"deadline":10}"""
        val invalidPayloads = listOf(
            "[]",
            "123",
            "",
            "{} {}",
            """{"wait":123}""",
            """{"wait":{"origin":{"node":"n","service":"s"},"remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":[]}}""",
            """{"wait":{"waitId":" ","origin":{"node":"n","service":"s"},"remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":"bad","remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"service":"s"},"remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n"},"remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":" ","service":"s"},"remaining":[],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":{},"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":["bad"],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":[{}],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":[{"stage":1}],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":[{"stage":"handled"}],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":[{"stage":"committed","context":9}],"deadline":1}}""",
            """{"wait":{"waitId":"w","origin":{"node":"n","service":"s"},"remaining":[],"deadline":"10"}}""",
            """{"wait":$validWait,"reservations":"bad"}""",
            """{"reservations":["bad"]}""",
            """{"reservations":[{"key":"k"}]}""",
            """{"reservations":[{"namespace":"ns"}]}""",
            """{"reservations":[{"namespace":" ","key":"k"}]}""",
            """{"reservations":[{"namespace":"ns","key":"k","system":"yes"}]}""",
            """{"releases":{}}""",
            """{"trace":[]}""",
            """{"trace":{"k":123}}""",
        )
        for (payload in invalidPayloads) {
            assertThrows<MismatchedInputException> {
                TransportCodec.decode(payload.toByteArray())
            }
        }
        assertThrows<MismatchedInputException> {
            WowJson.mapper.readValue("123", Transport::class.java)
        }
    }
}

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

package me.ahoo.wow.runtime.cluster

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WaitWire
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.WaitHops
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Node-to-node wire shape compatibility across adjacent minors (#8637):
 * - Golden raw-JSON shape checks (never round trips) that fail if a member is renamed, removed or made required.
 * - Unknown members, unknown enum values and unknown formats on every cluster, wait and call wire reader.
 * - Unknown wait hops dropped safely by [WaitHops] without signalling a wrong answer.
 */
class NodeWireCompatibilityTest {
    private val accountType = AggregateType("bank", "account")
    private val accountRef = accountType.ref("t1", "acc-1")

    // --- 1. Golden raw-JSON shape & tolerance tests ---

    @Test
    fun `ForwardCommand golden shape reads minimal JSON with optional members omitted`() {
        val minimalJson = """
            {
              "command": {
                "type": "bank.account.Deposit",
                "id": "c-1",
                "requestId": "r-1",
                "ref": {"type": {"context": "bank", "name": "account"}, "tenantId": "t1", "id": "acc-1"},
                "body": {"amount": 5}
              },
              "deadline": 1760950810000
            }
        """.trimIndent()
        val minimal = ClusterCodec.decodeCommand(minimalJson.toByteArray())
        minimal.format.assert().isEqualTo(ForwardCommand.FORMAT)
        minimal.transport.assert().isNull()
        minimal.deadline.assert().isEqualTo(1760950810000L)
        minimal.command.expectedVersion.assert().isNull()
        minimal.command.scope.assert().isEqualTo(Scope.NONE)
        minimal.command.headers.assert().isEmpty()
        minimal.command.causation.assert().isNull()
        minimal.command.operator.assert().isNull()
        minimal.command.replyTo.assert().isNull()
        minimal.command.caller.assert().isNull()
        minimal.command.actingTenant.assert().isNull()
        minimal.command.target.assert().isNull()
        minimal.command.relayed.assert().isFalse()
        minimal.command.assigned.assert().isFalse()
    }

    private val fullForwardJson = """
        {
          "format": 1,
          "futureEnvelope": "ignored",
          "command": {
            "type": "bank.account.Deposit",
            "id": "c-2",
            "requestId": "r-2",
            "ref": {"type": {"context": "bank", "name": "account"}, "tenantId": "t1", "id": "acc-1"},
            "body": {"amount": 9},
            "expectedVersion": 3,
            "scope": {"ownerId": "u-1", "spaceId": "s-1", "futureScope": 1},
            "headers": {"app_id": "web"},
            "causation": {"correlationId": "root-1", "causationId": "bank.order/t1/o-1@1", "futureCause": true},
            "operator": {"id": "u-1", "tenantId": "t0", "actedElsewhere": true, "futureOp": "x"},
            "replyTo": {
              "context": "sales",
              "subscription": "OrderSaga.onPlaced",
              "ref": {"type": {"context": "sales", "name": "order"}, "tenantId": "t1", "id": "o-1"},
              "version": 1,
              "committed": true,
              "futureReply": 2
            },
            "caller": {
              "tenantId": "t1",
              "scope": {"ownerId": "u-1", "spaceId": null},
              "subject": "u-1",
              "crossScope": true,
              "attributes": {"roles": ["clerk"]},
              "service": false,
              "futureCaller": "x"
            },
            "actingTenant": "t1",
            "target": {"tenantId": "t2", "scope": {"ownerId": "u-2", "spaceId": null}},
            "relayed": true,
            "assigned": true,
            "futureCommand": [1, 2]
          },
          "transport": {
            "wait": {
              "waitId": "w-1",
              "origin": {"node": "n-1", "service": "bank-service", "futureOrigin": "z"},
              "remaining": [
                {"stage": "future-stage", "context": "bank"},
                {"stage": "handled", "context": "bank", "subscription": "wow.snapshot"}
              ],
              "deadline": 1760950810000,
              "futureWait": true
            },
            "trace": {"traceparent": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"},
            "futureTransport": 7
          },
          "deadline": 1760950810000
        }
    """.trimIndent()

    @Test
    fun `ForwardCommand golden shape reads full JSON ignoring unknown members and writes pinned fields`() {
        val full = ClusterCodec.decodeCommand(fullForwardJson.toByteArray())
        full.command.expectedVersion.assert().isEqualTo(3)
        full.command.replyTo!!.committed.assert().isTrue()
        full.command.caller!!.subject.assert().isEqualTo("u-1")
        full.command.actingTenant.assert().isEqualTo("t1")
        full.command.target.assert().isEqualTo(TargetScope.of("t2", Scope("u-2")))
        full.command.relayed.assert().isTrue()
        full.command.assigned.assert().isTrue()
        full.transport!!.wait!!.remaining.map { it.stage }.assert().containsExactly(Stage.UNKNOWN, Stage.HANDLED)

        val encoded = WowJson.mapper.readTree(ClusterCodec.encode(full))
        encoded.propertyNames().toSet().assert().containsExactlyInAnyOrder("format", "command", "transport", "deadline")
        encoded["command"].propertyNames().toSet().assert().containsExactlyInAnyOrder(
            "type", "id", "requestId", "ref", "body", "expectedVersion", "scope", "headers",
            "causation", "operator", "replyTo", "caller", "actingTenant", "target", "relayed", "assigned",
        )
    }

    @Test
    fun `ForwardReply golden shape reads result, refusal and unknown refusal code, and tolerates unknown enum values`() {
        val unknownStatusJson = """
            {
              "format": 1,
              "futureReply": true,
              "result": {
                "format": 1,
                "commandId": "c-1",
                "requestId": "r-1",
                "correlationId": "c-1",
                "ref": {"type": {"context": "bank", "name": "account"}, "tenantId": "t1", "id": "acc-1"},
                "hop": {"stage": "verified", "context": "bank", "futureHop": 1},
                "function": {"kind": "workflow", "context": "bank", "processor": "account", "name": "Deposit"},
                "status": "deferred",
                "signalTime": 100,
                "futureResult": "ok"
              },
              "reached": []
            }
        """.trimIndent()
        val decoded = ClusterCodec.decodeReply(unknownStatusJson.toByteArray())
        decoded.refused.assert().isNull()
        decoded.result!!.status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
        decoded.result.hop.stage.assert().isEqualTo(Stage.UNKNOWN)
        decoded.result.function.kind.assert().isEqualTo(FunctionKind.UNKNOWN)
        decoded.result.error.assert().isNull()

        val unknownRefusalJson = """{"format": 1, "refused": "future-refusal", "extra": 42}"""
        val refused = ClusterCodec.decodeReply(unknownRefusalJson.toByteArray())
        refused.result.assert().isNull()
        refused.refused.assert().isEqualTo("future-refusal")

        val encodedRefusal = WowJson.mapper.readTree(ClusterCodec.encode(ForwardReply.refused(Refusal.NOT_OWNER)))
        encodedRefusal.propertyNames().toSet().assert()
            .containsExactlyInAnyOrder("format", "result", "reached", "refused")
        encodedRefusal["format"].asInt().assert().isEqualTo(1)
        encodedRefusal["refused"].asString().assert().isEqualTo("not-owner")
    }

    @Test
    fun `ClusterMembers golden shape reads raw JSON, ignores unknown members, and refuses unknown format`() {
        val raw = """
            {
              "format": 1,
              "service": "bank-service",
              "members": [
                {"node": "bank-1", "address": "10.0.0.1:9090", "zone": "az-1"},
                {"node": "bank-2", "address": "[::1]:9090"}
              ],
              "generation": 4
            }
        """.trimIndent()
        val members = ClusterCodec.decodeMembers(raw.toByteArray())
        members.format.assert().isEqualTo(ClusterMembers.FORMAT)
        members.service.assert().isEqualTo("bank-service")
        members.members.assert().containsExactly(
            ClusterMembers.NodeEndpoint("bank-1", "10.0.0.1:9090"),
            ClusterMembers.NodeEndpoint("bank-2", "[::1]:9090"),
        )

        val encoded = WowJson.mapper.readTree(ClusterCodec.encode(members))
        encoded.propertyNames().toSet().assert().containsExactlyInAnyOrder("format", "service", "members")
        encoded["members"][0].propertyNames().toSet().assert().containsExactlyInAnyOrder("node", "address")

        assertThrows<UnknownFormatException> {
            ClusterCodec.decodeMembers("""{"format":2,"service":"bank-service","members":[]}""".toByteArray())
        }
    }

    @Test
    fun `WaitSignal golden shape reads single and batch raw JSON with unknown enums and members`() {
        val rawSingle = """
            {
              "format": 1,
              "waitId": "w-9",
              "extraSignal": true,
              "result": {
                "commandId": "c-9",
                "requestId": "r-9",
                "correlationId": "c-9",
                "ref": {"type": {"context": "bank", "name": "account"}, "tenantId": "t1", "id": "acc-1"},
                "hop": {"stage": "archived", "context": "bank"},
                "function": {"kind": "audit", "context": "bank", "processor": "auditor", "name": "log"},
                "status": "deferred",
                "signalTime": 500
              }
            }
        """.trimIndent()
        val single = ClusterCodec.decodeSignal(rawSingle.toByteArray())
        single.format.assert().isEqualTo(WaitSignal.FORMAT)
        single.waitId.assert().isEqualTo("w-9")
        single.result.format.assert().isEqualTo(CommandResult.FORMAT)
        single.result.status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
        single.result.hop.stage.assert().isEqualTo(Stage.UNKNOWN)
        single.result.function.kind.assert().isEqualTo(FunctionKind.UNKNOWN)

        ClusterCodec.decodeSignals("[$rawSingle]".toByteArray()).assert().containsExactly(single)

        val encoded = WowJson.mapper.readTree(ClusterCodec.encode(single))
        encoded.propertyNames().toSet().assert().containsExactlyInAnyOrder("format", "waitId", "result")
    }

    @Test
    fun `Wow-Call golden shape reads service call and caller request and ignores unknown fields`() {
        val ownCallJson = """
            {
              "format": 1,
              "commandId": "c-10",
              "tenantId": "t1",
              "ownerId": "u-1",
              "spaceId": "s-1",
              "causation": {"correlationId": "root-10", "causationId": "sales.order/t1/o-1@1"},
              "operator": {"id": "u-1", "tenantId": "t1", "actedElsewhere": false},
              "wait": {
                "waitId": "w-10",
                "origin": {"node": "sales-1", "service": "sales-service"},
                "remaining": [
                  {"stage": "future-stage", "context": "bank"},
                  {"stage": "committed", "context": "bank"}
                ],
                "deadline": 2000
              },
              "facts": {"app_id": "web"},
              "actingTenant": "t1",
              "futureCallField": "ignored"
            }
        """.trimIndent()
        val ownCall = CallHeaders.parse(CallHeader.encode(ownCallJson.toByteArray()))
        ownCall.commandId.assert().isEqualTo("c-10")
        ownCall.isOwn.assert().isTrue()
        ownCall.wait!!.remaining.map { it.stage }.assert().containsExactly(Stage.UNKNOWN, Stage.COMMITTED)

        val callerRequestJson = """
            {
              "commandId": "c-11",
              "tenantId": "t1",
              "operator": {"id": "u-1", "tenantId": "t1", "actedElsewhere": true},
              "request": {
                "crossScope": true,
                "target": {"tenantId": "t2", "ownerId": "u-2", "spaceId": null, "futureTarget": 1},
                "frameworkRequestId": true,
                "futureReq": "x"
              }
            }
        """.trimIndent()
        val callerCall = CallHeaders.parse(CallHeader.encode(callerRequestJson.toByteArray()))
        callerCall.isOwn.assert().isFalse()
        callerCall.request.assert().isEqualTo(
            CallRequest(crossScope = true, target = TargetScope.of("t2", Scope("u-2")), frameworkRequestId = true),
        )
    }

    @Test
    fun `Wow-Call golden shape writes pinned fields and refuses an unknown format`() {
        val written = CallWires.encode(
            CallWire(
                commandId = "c-12",
                tenantId = "t1",
                request = RequestWire(crossScope = false, target = TargetWire("t2", "u-2", null)),
                wait = WaitWire("w-12", WaitWire.Origin("n-1", "svc"), listOf(Hop.committed("bank")), 3000L),
            ),
        )
        val tree = WowJson.mapper.readTree(CallHeader.decode(written))
        tree.propertyNames().toSet().assert().containsExactlyInAnyOrder(
            "format", "commandId", "tenantId", "ownerId", "spaceId", "causation",
            "operator", "wait", "facts", "actingTenant", "request",
        )
        tree["request"].propertyNames().toSet().assert()
            .containsExactlyInAnyOrder("crossScope", "target", "frameworkRequestId")
        tree["wait"].propertyNames().toSet().assert()
            .containsExactlyInAnyOrder("waitId", "origin", "remaining", "deadline")

        val format2 = CallHeader.encode(
            """{"format":2,"commandId":"c-13","tenantId":"t1","request":{}}""".toByteArray()
        )
        assertThrows<IllegalArgumentException> { CallWires.decode(format2) }
    }

    @Test
    fun `TransportCodec golden shape reads raw JSON with unknown members and stage, and writes pinned fields`() {
        val raw = """
            {
              "wait": {
                "waitId": "w-20",
                "origin": {"node": "n-2", "service": "bank-service", "region": "eu"},
                "remaining": [{"stage": "replicated", "context": "bank"}],
                "deadline": 9000
              },
              "reservations": [{"namespace": "email", "key": "a@b.c", "extraKey": true}],
              "releases": [{"namespace": "email", "key": "old@b.c", "system": true}],
              "trace": {"traceparent": "00-abc-def-01"},
              "futureField": 99
            }
        """.trimIndent()
        val decoded = TransportCodec.decode(raw.toByteArray())
        decoded.wait!!.origin.assert().isEqualTo(Origin("bank-service", "n-2"))
        decoded.wait!!.remaining.single().stage.assert().isEqualTo(Stage.UNKNOWN)
        decoded.reservations.assert().containsExactly(ReservationKey("email", "a@b.c", system = false))
        decoded.releases.assert().containsExactly(ReservationKey("email", "old@b.c", system = true))
        decoded.trace.assert().isEqualTo(mapOf("traceparent" to "00-abc-def-01"))

        val written = WowJson.mapper.readTree(TransportCodec.encode(decoded))
        written.propertyNames().toSet().assert()
            .containsExactlyInAnyOrder("wait", "reservations", "releases", "trace")
        // Default `system = false` is omitted from serialized reservation keys.
        written["reservations"][0].has("system").assert().isFalse()
        written["releases"][0]["system"].asBoolean().assert().isTrue()
    }

    @Test
    fun `a wait hop of an unknown stage is dropped safely by WaitHops and never signals a wrong answer`(): Unit =
        runBlocking {
            val sent = CopyOnWriteArrayList<WaitSignal>()
            val sender = SignalSender { _, signal, _ -> sent += signal }
            val subscription = Subscription.saga("bank.projector", SubscriptionFilter("bank")) {
                HandledEntry.NOTHING
            }
            val hops = WaitHops(subscription, sender, Clock.systemUTC())
            val wait = TransportCodec.decode(
                """{"wait":{"waitId":"w-u","origin":{"node":"n-1","service":"bank-service"},
                    |"remaining":[{"stage":"indexed","context":"bank","subscription":"bank.projector"}],
                    |"deadline":9999999999999}}
                """.trimMargin().toByteArray(),
            )
            val stream = EventStreamRecord(
                ref = accountRef,
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "bank.account.Deposit",
                scope = Scope.NONE,
                commitTime = 1L,
                events = listOf(EventRecord("bank.account.Deposited", 1, """{"amount":1}""")),
            )
            val entry = SourcedEntry(LogPosition(0, 1), stream, wait)

            hops.waitsHere(entry).assert().isFalse()
            hops.signal(entry, Result.success(HandledEntry.NOTHING))
            sent.assert().isEmpty()
        }
}

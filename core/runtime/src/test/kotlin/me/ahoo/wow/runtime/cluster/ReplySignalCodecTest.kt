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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.exc.MismatchedInputException
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Verifies how [ClusterCodec] writes and reads a [ForwardReply] and a [WaitSignal] (single and batch): the exact JSON
 * an adjacent minor reads (#8637), exact numeric precision, tolerant enums, unknown fields, and strict rejection of
 * malformed wire payloads.
 */
class ReplySignalCodecTest {
    private val ref = AggregateType("bank", "account").ref("t1", "acc-1")
    private val unassignedRef = AggregateType("bank", "account").ref("t1", AggregateRef.UNASSIGNED)

    private val richSuccess = CommandResult(
        commandId = "c-1",
        requestId = "r-1",
        correlationId = "corr-1",
        ref = ref,
        hop = Hop.handled("payment.saga", "bank"),
        function = FunctionInfo(FunctionKind.SAGA, "bank", "payment", "saga"),
        status = CommandResult.Status.SUCCEEDED,
        version = 7,
        duplicate = true,
        results = mapOf(
            "text" to "ok",
            "int" to 42,
            "long" to Long.MAX_VALUE,
            "bigInt" to BigInteger("123456789012345678901234567890"),
            "price" to BigDecimal("2.50"),
            "flag" to true,
            "nestedList" to listOf("a", 1, false, null, BigDecimal("0.10")),
            "nestedMap" to mapOf("k" to "v", "n" to null),
        ),
        derived = listOf("d-1", "d-2"),
        signalTime = 1_760_950_800_123L,
        transformedFrom = TransformedFrom("bank.account.LegacyOpen", "acc-0"),
        chainEnded = true,
        pending = listOf(Hop.committed("ledger"), Hop.snapshot()),
    )

    private val richFailure = CommandResult(
        commandId = "c-2",
        requestId = "r-2",
        correlationId = "corr-2",
        ref = unassignedRef,
        hop = Hop.accepted("bank"),
        function = FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Open"),
        status = CommandResult.Status.FAILED,
        version = null,
        error = ErrorInfo(
            code = "bank.declined",
            message = "Insufficient funds.",
            violations = listOf(Violation("amount", "positive", "Must be positive.")),
            extensions = mapOf(
                "limit" to 100,
                "fee" to BigDecimal("1.25"),
                "retry" to false,
                "note" to null,
                "tags" to listOf("vip", "auto"),
            ),
        ),
        signalTime = 999L,
        transformedFrom = TransformedFrom("bank.account.OldCmd"),
    )

    /** [richSuccess] on the wire. */
    private val richSuccessJson =
        """{"format":1,"commandId":"c-1","requestId":"r-1","correlationId":"corr-1",""" +
            """"ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"acc-1"},""" +
            """"hop":{"stage":"handled","context":"bank","subscription":"payment.saga"},""" +
            """"function":{"kind":"saga","context":"bank","processor":"payment","name":"saga"},""" +
            """"status":"succeeded","version":7,"duplicate":true,"error":null,""" +
            """"results":{"text":"ok","int":42,"long":9223372036854775807,""" +
            """"bigInt":123456789012345678901234567890,"price":2.50,"flag":true,""" +
            """"nestedList":["a",1,false,null,0.10],"nestedMap":{"k":"v","n":null}},""" +
            """"derived":["d-1","d-2"],"signalTime":1760950800123,""" +
            """"transformedFrom":{"command":"bank.account.LegacyOpen","aggregateId":"acc-0"},""" +
            """"chainEnded":true,"pending":[{"stage":"committed","context":"ledger","subscription":null},""" +
            """{"stage":"handled","context":null,"subscription":"wow.snapshot"}]}"""

    /** [richFailure] on the wire. */
    private val richFailureJson =
        """{"format":1,"commandId":"c-2","requestId":"r-2","correlationId":"corr-2",""" +
            """"ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":null},""" +
            """"hop":{"stage":"accepted","context":"bank","subscription":null},""" +
            """"function":{"kind":"command","context":"bank","processor":"account","name":"Open"},""" +
            """"status":"failed","version":null,"duplicate":false,""" +
            """"error":{"code":"bank.declined","message":"Insufficient funds.",""" +
            """"violations":[{"path":"amount","code":"positive","message":"Must be positive."}],""" +
            """"extensions":{"limit":100,"fee":1.25,"retry":false,"note":null,"tags":["vip","auto"]}},""" +
            """"results":{},"derived":[],"signalTime":999,""" +
            """"transformedFrom":{"command":"bank.account.OldCmd","aggregateId":null},""" +
            """"chainEnded":false,"pending":[]}"""

    @Test
    fun `a reply, a refusal, a signal and a batch are written as their exact wire JSON, to the order of their members`() {
        ClusterCodec.encode(ForwardReply(result = richSuccess, reached = listOf(richFailure))).decodeToString().assert()
            .isEqualTo("""{"format":1,"result":$richSuccessJson,"reached":[$richFailureJson],"refused":null}""")
        ClusterCodec.encode(ForwardReply.refused(Refusal.NOT_OWNER)).decodeToString().assert()
            .isEqualTo("""{"format":1,"result":null,"reached":[],"refused":"not-owner"}""")

        val signal = WaitSignal(waitId = "w-1", result = richSuccess)
        val signalJson = """{"format":1,"waitId":"w-1","result":$richSuccessJson}"""
        ClusterCodec.encode(signal).decodeToString().assert().isEqualTo(signalJson)
        val batch = listOf(signal, WaitSignal(waitId = "w-2", result = richFailure))
        ClusterCodec.encodeSignals(batch).decodeToString().assert()
            .isEqualTo("""[$signalJson,{"format":1,"waitId":"w-2","result":$richFailureJson}]""")
        ClusterCodec.encodeSignals(emptyList()).decodeToString().assert().isEqualTo("[]")
    }

    @Test
    fun `decoder refuses null in place of a reply, a signal, a batch, or a signal of a batch`() {
        val nothing = "null".toByteArray()
        assertThrows<MismatchedInputException> { ClusterCodec.decodeReply(nothing) }
        assertThrows<MismatchedInputException> { ClusterCodec.decodeSignal(nothing) }
        assertThrows<MismatchedInputException> { ClusterCodec.decodeSignals(nothing) }
        assertThrows<MismatchedInputException> { ClusterCodec.decodeSignals("[null]".toByteArray()) }
    }

    @Test
    fun `replies and signals round-trip in the JSON Wow's mapper writes`() {
        val reply = ForwardReply(result = richSuccess, reached = listOf(richFailure))
        val replyBytes = ClusterCodec.encode(reply)
        ClusterCodec.mapper.readTree(replyBytes).assert()
            .isEqualTo(ClusterCodec.mapper.readTree(ClusterCodec.mapper.writeValueAsBytes(reply)))
        val decodedReply = ClusterCodec.decodeReply(replyBytes)
        decodedReply.assert().isEqualTo(reply)
        (decodedReply.result!!.results["price"] as BigDecimal).scale().assert().isEqualTo(2)

        val refused = ForwardReply.refused(Refusal.NOT_OWNER)
        val refusedBytes = ClusterCodec.encode(refused)
        ClusterCodec.mapper.readTree(refusedBytes).assert()
            .isEqualTo(ClusterCodec.mapper.readTree(ClusterCodec.mapper.writeValueAsBytes(refused)))
        ClusterCodec.decodeReply(refusedBytes).assert().isEqualTo(refused)

        val signal1 = WaitSignal(waitId = "w-1", result = richSuccess)
        val signal2 = WaitSignal(waitId = "w-2", result = richFailure)
        val singleBytes = ClusterCodec.encode(signal1)
        ClusterCodec.mapper.readTree(singleBytes).assert()
            .isEqualTo(ClusterCodec.mapper.readTree(ClusterCodec.mapper.writeValueAsBytes(signal1)))
        ClusterCodec.decodeSignal(singleBytes).assert().isEqualTo(signal1)
        ClusterCodec.decodeSignals(singleBytes).assert().containsExactly(signal1)

        val batch = listOf(signal1, signal2)
        val batchBytes = ClusterCodec.encodeSignals(batch)
        ClusterCodec.mapper.readTree(batchBytes).assert()
            .isEqualTo(ClusterCodec.mapper.readTree(ClusterCodec.mapper.writeValueAsBytes(batch)))
        ClusterCodec.decodeSignals(batchBytes).assert().containsExactly(signal1, signal2)
        ClusterCodec.decodeSignals(ClusterCodec.encodeSignals(emptyList())).assert().isEmpty()
    }

    @Test
    fun `decoder handles all enum variants and tolerant unknowns`() {
        val kinds = listOf(
            "command" to FunctionKind.COMMAND,
            "project" to FunctionKind.PROJECT,
            "react" to FunctionKind.REACT,
            "saga" to FunctionKind.SAGA,
            "system" to FunctionKind.SYSTEM,
            "future-kind" to FunctionKind.UNKNOWN,
        )
        for ((wireKind, expectedKind) in kinds) {
            val json = minimalReplyJson(functionKind = wireKind)
            ClusterCodec.decodeReply(json.toByteArray()).result!!.function.kind.assert().isEqualTo(expectedKind)
        }

        val statuses = listOf(
            "succeeded" to CommandResult.Status.SUCCEEDED,
            "rejected" to CommandResult.Status.REJECTED,
            "failed" to CommandResult.Status.FAILED,
            "future-status" to CommandResult.Status.UNKNOWN,
        )
        for ((wireStatus, expectedStatus) in statuses) {
            val errorPart = if (wireStatus == "rejected" || wireStatus == "failed") {
                ""","error":{"code":"e","message":"m","extraErr":1,"violations":[{"path":"p","code":"c","message":"m","extraV":true}],"extensions":{}}"""
            } else {
                ""
            }
            val json = minimalReplyJson(status = wireStatus, extraResultFields = errorPart)
            ClusterCodec.decodeReply(json.toByteArray()).result!!.status.assert().isEqualTo(expectedStatus)
        }

        val stages = listOf(
            "accepted" to Stage.ACCEPTED,
            "committed" to Stage.COMMITTED,
            "handled" to Stage.HANDLED,
            "future-stage" to Stage.UNKNOWN,
        )
        for ((wireStage, expectedStage) in stages) {
            val subPart = if (wireStage == "handled") ""","subscription":"s"""" else ""
            val hopJson = """{"stage":"$wireStage","context":"bank"$subPart,"extraHop":1}"""
            val json = minimalReplyJson(hopJson = hopJson)
            ClusterCodec.decodeReply(json.toByteArray()).result!!.hop.stage.assert().isEqualTo(expectedStage)
        }
    }

    @Test
    fun `decoder handles defaults and unknown fields at every level`() {
        val sparseWithExtras = """
            {
              "extraRoot": [1, 2],
              "waitId": "w-sparse",
              "result": {
                "commandId": "c-1",
                "requestId": "r-1",
                "correlationId": "corr-1",
                "ref": {"type": {"context": "bank", "name": "account", "extraType": 1}, "tenantId": "t1", "extraRef": true},
                "hop": {"stage": "committed", "extraHop": "x"},
                "function": {"kind": "command", "context": "bank", "processor": "account", "name": "Open", "extraFn": 2},
                "status": "succeeded",
                "version": null,
                "error": null,
                "transformedFrom": {"command": "bank.account.Old", "aggregateId": null, "extraTf": 3},
                "results": {},
                "derived": [],
                "pending": [],
                "signalTime": 100,
                "extraResult": {"a": "b"}
              }
            }
        """.trimIndent().toByteArray()
        val decoded = ClusterCodec.decodeSignal(sparseWithExtras)
        decoded.format.assert().isEqualTo(WaitSignal.FORMAT)
        decoded.result.ref.id.assert().isEqualTo(AggregateRef.UNASSIGNED)
        decoded.result.transformedFrom.assert().isEqualTo(TransformedFrom("bank.account.Old"))
        decoded.result.results.assert().isEmpty()
        decoded.result.derived.assert().isEmpty()
        decoded.result.pending.assert().isEmpty()
    }

    @Test
    fun `decoder rejects malformed replies and missing result fields`() {
        val validReply = minimalReplyJson()
        val invalidReplies = listOf(
            "[]",
            "123",
            "",
            "$validReply {}",
            """{"format":"bad","refused":"not-owner"}""",
            """{"format":1,"result":null,"refused":null}""",
            """{"format":1,"result":${minimalResultJson()},"refused":"not-owner"}""",
            """{"format":1,"result":123}""",
            """{"format":1,"reached":"bad","refused":"not-owner"}""",
            """{"format":1,"refused":123}""",
            minimalReplyJson(omitField = "commandId"),
            minimalReplyJson(omitField = "requestId"),
            minimalReplyJson(omitField = "correlationId"),
            minimalReplyJson(omitField = "ref"),
            minimalReplyJson(omitField = "hop"),
            minimalReplyJson(omitField = "function"),
            minimalReplyJson(omitField = "status"),
            minimalReplyJson(omitField = "signalTime"),
            minimalReplyJson(extraResultFields = ""","format":"bad""""),
            minimalReplyJson(extraResultFields = ""","version":"bad""""),
            minimalReplyJson(extraResultFields = ""","duplicate":"yes""""),
            minimalReplyJson(extraResultFields = ""","error":"bad""""),
            minimalReplyJson(extraResultFields = ""","results":[]"""),
            minimalReplyJson(extraResultFields = ""","results":{"k":null}"""),
            minimalReplyJson(extraResultFields = ""","derived":"bad""""),
            minimalReplyJson(extraResultFields = ""","derived":[1]"""),
            minimalReplyJson(extraResultFields = ""","transformedFrom":"bad""""),
            minimalReplyJson(extraResultFields = ""","transformedFrom":{}"""),
            minimalReplyJson(extraResultFields = ""","transformedFrom":{"command":" "}"""),
            minimalReplyJson(extraResultFields = ""","chainEnded":"true""""),
            minimalReplyJson(extraResultFields = ""","chainEnded":true"""),
            minimalReplyJson(extraResultFields = ""","pending":"bad""""),
            minimalReplyJson(extraResultFields = ""","pending":[1]"""),
            minimalReplyJson(status = "succeeded", extraResultFields = ""","error":{"code":"c","message":"m"}"""),
            minimalReplyJson(extraResultFields = ""","signalTime":"100""""),
        )
        for (payload in invalidReplies) {
            assertThrows<MismatchedInputException> {
                ClusterCodec.decodeReply(payload.toByteArray())
            }
        }
    }

    @Test
    fun `decoder rejects malformed nested objects, signals, and signal batches`() {
        val unassignedId = AggregateRef.UNASSIGNED
        val invalidNested = listOf(
            minimalReplyJson(refJson = """"bad""""),
            minimalReplyJson(refJson = """{"type":"bad","tenantId":"t1"}"""),
            minimalReplyJson(
                refJson = """{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"$unassignedId"}""",
            ),
            minimalReplyJson(refJson = """{"type":{"context":"bank","name":"account"},"tenantId":" ","id":"a"}"""),
            minimalReplyJson(hopJson = """"bad""""),
            minimalReplyJson(hopJson = """{"stage":"handled"}"""),
            minimalReplyJson(hopJson = """{"stage":123}"""),
            minimalReplyJson(functionJson = """"bad""""),
            minimalReplyJson(functionJson = """{"kind":"command","context":" ","processor":"p","name":"n"}"""),
            minimalReplyJson(
                status = "failed",
                extraResultFields = ""","error":{"code":" ","message":"m"}""",
            ),
            minimalReplyJson(
                status = "failed",
                extraResultFields = ""","error":{"code":"c","message":"m","violations":"bad"}""",
            ),
            minimalReplyJson(
                status = "failed",
                extraResultFields = ""","error":{"code":"c","message":"m","violations":[1]}""",
            ),
            minimalReplyJson(
                status = "failed",
                extraResultFields = ""","error":{"code":"c","message":"m","extensions":[]}""",
            ),
        )
        for (payload in invalidNested) {
            assertThrows<MismatchedInputException> {
                ClusterCodec.decodeReply(payload.toByteArray())
            }
        }

        val validSignal = """{"format":1,"waitId":"w-1","result":${minimalResultJson()}}"""
        val invalidSignals = listOf(
            "[]",
            "123",
            "",
            "$validSignal {}",
            """{"format":"bad","waitId":"w-1","result":${minimalResultJson()}}""",
            """{"format":1,"result":${minimalResultJson()}}""",
            """{"format":1,"waitId":"w-1"}""",
            """{"format":1,"waitId":" ","result":${minimalResultJson()}}""",
        )
        for (payload in invalidSignals) {
            assertThrows<MismatchedInputException> {
                ClusterCodec.decodeSignal(payload.toByteArray())
            }
        }

        val invalidSignalBatches = listOf("123", "", "[123]", "[$validSignal] {}", "$validSignal {}")
        for (payload in invalidSignalBatches) {
            assertThrows<MismatchedInputException> {
                ClusterCodec.decodeSignals(payload.toByteArray())
            }
        }
    }

    private fun minimalResultJson(
        functionKind: String = "command",
        status: String = "succeeded",
        hopJson: String = """{"stage":"committed","context":"bank","subscription":null}""",
        refJson: String = """{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"acc-1"}""",
        functionJson: String = """{"kind":"$functionKind","context":"bank","processor":"account","name":"Open"}""",
        extraResultFields: String = "",
        omitField: String? = null,
    ): String {
        val fields = linkedMapOf(
            "commandId" to """"c-1"""",
            "requestId" to """"r-1"""",
            "correlationId" to """"corr-1"""",
            "ref" to refJson,
            "hop" to hopJson,
            "function" to functionJson,
            "status" to """"$status"""",
            "signalTime" to "100",
        )
        if (omitField != null) {
            fields.remove(omitField)
        }
        val joined = fields.entries.joinToString(",") { (k, v) -> """"$k":$v""" }
        return "{$joined$extraResultFields}"
    }

    private fun minimalReplyJson(
        functionKind: String = "command",
        status: String = "succeeded",
        hopJson: String = """{"stage":"committed","context":"bank","subscription":null}""",
        refJson: String = """{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"acc-1"}""",
        functionJson: String = """{"kind":"$functionKind","context":"bank","processor":"account","name":"Open"}""",
        extraResultFields: String = "",
        omitField: String? = null,
    ): String = """{"format":1,"result":${
        minimalResultJson(functionKind, status, hopJson, refJson, functionJson, extraResultFields, omitField)
    }}"""
}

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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.json.WowEnums
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.module.kotlin.KotlinModule
import java.math.BigDecimal

/** Turns [ClusterCodecTest.Deposit] into its `toString`; registered for discovery by `ServiceLoader` in tests. */
class DiscoverableModule : SimpleModule("discoverable") {
    init {
        @Suppress("UNCHECKED_CAST")
        val serializer = ToStringSerializer.instance as ValueSerializer<ClusterCodecTest.Deposit>
        addSerializer(ClusterCodecTest.Deposit::class.java, serializer)
    }
}

/** The wire form of the cluster channel's forward (design 08 §3, §9; decisions D26, D48). */
class ClusterCodecTest {
    /** The command this wire holds, read as [model]'s. */
    private fun CommandWire.read(): Command<*> = (ClusterCodec.command(model, this) as WireCommand.Of).command

    data class Deposit(val amount: Int, val memo: String? = null)
    data class Deposited(val amount: Int)
    data class Pay(val amount: BigDecimal, val extra: Map<String, Any?> = emptyMap())
    class Account {
        var balance = 0
    }

    private val model = aggregate<Account>("bank", "account") {
        initial { Account() }
        decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
        decide<Pay>(Creation.ALLOWED) { _, _ -> Decision.events(Deposited(0)) }
        evolve<Deposited> { balance += it.amount }
    }
    private val ref = model.type.ref("t1", "acc-1")
    private val command = Command(
        id = "c-1",
        requestId = "r-1",
        ref = ref,
        body = Deposit(5, "salary"),
        expectedVersion = 3,
        scope = Scope("owner-1", "space-1"),
        headers = mapOf("app" to "web"),
        causation = Causation("root", "bank.account/t1/acc-0@2"),
        operator = Operator("alice", "t0", actedElsewhere = true),
    )
    private val wait = WaitContext(
        "w-1",
        Origin("bank-service", "node-1"),
        listOf(Hop.handled("bank.projector", "bank")),
        1_000L,
    )
    private val result = CommandResult(
        commandId = "c-1",
        requestId = "r-1",
        correlationId = "root",
        ref = ref,
        hop = Hop.committed("bank"),
        function = FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Deposit"),
        status = CommandResult.Status.SUCCEEDED,
        version = 4,
        results = mapOf("receipt" to "x-1"),
        signalTime = 99L,
    )

    @Test
    fun `a forwarded command round-trips its wire form`() {
        val request =
            ForwardCommand(command = ClusterCodec.wire(model, command), transport = Transport(wait), deadline = 500L)
        request.command.type.assert().isEqualTo("bank.account.Deposit")
        val read = ClusterCodec.decodeCommand(ClusterCodec.encode(request))
        read.assert().isEqualTo(request)
        read.transport!!.wait.assert().isEqualTo(wait)
        val decoded = read.command.read()
        decoded.assert().isEqualTo(command.copyWith())
    }

    @Test
    fun `a command's caller travels with it, its fields alone, and an older writer's command has none`() {
        val caller = Caller.of(
            "t1",
            Scope("owner-1"),
            "alice",
            crossScope = true,
            attributes = mapOf("departments" to listOf("sales", "hr")),
            roles = listOf("teller"),
        )
        val sent = command.copyWith(causation = null, caller = caller)
        val wire = ClusterCodec.wire(model, sent)
        val json = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        json["command"]["caller"].propertyNames().toList().assert()
            .containsExactlyInAnyOrder(
                "tenantId",
                "scope",
                "subject",
                "crossScope",
                "attributes",
                "service",
                "tenantLevel",
                "roles",
            )
        val read = ClusterCodec.decodeCommand(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        read.command.read().caller.assert().isEqualTo(caller)
        // So does its tenant level (#10304), known empty roles, and null roles for vouched callers.
        val clerk = Caller.of("t1", subject = "clerk", roles = emptyList(), tenantLevel = true)
        val clerks = ClusterCodec.wire(model, sent.copyWith(scope = Scope.NONE, caller = clerk))
        val clerkRead = ClusterCodec.decodeCommand(
            ClusterCodec.encode(ForwardCommand(command = clerks, deadline = 500L)),
        ).command.read().caller!!
        clerkRead.assert().isEqualTo(clerk)
        clerkRead.roles.assert().isEqualTo(emptyList<String>())
        val vouched = Caller.of("t1", Scope("alice"), subject = "alice", roles = null)
        val vouchedWire = ClusterCodec.wire(model, sent.copyWith(caller = vouched))
        val vouchedRead = ClusterCodec.decodeCommand(
            ClusterCodec.encode(ForwardCommand(command = vouchedWire, deadline = 500L)),
        ).command.read().caller!!
        vouchedRead.assert().isEqualTo(vouched)
        vouchedRead.roles.assert().isNull()
        // Guard against future Caller fields being omitted from CallerWire.
        val callerFields = Caller::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }
            .toSet()
        val wireFields = CallerWire::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }
            .toSet()
        wireFields.assert().isEqualTo(callerFields)
        // A writer of the version before sends no caller: the command arrives without one.
        wire.copyWith(caller = null).read().caller.assert().isNull()
        // Read and written as a value, its claims and role names left out of what is logged.
        read.command.caller.assert().isEqualTo(CallerWire.of(caller))
        read.command.caller.hashCode().assert().isEqualTo(CallerWire.of(caller).hashCode())
        read.command.caller.toString().assert().contains("alice", "roles=1")
            .doesNotContain("departments").doesNotContain("teller")
    }

    @Test
    fun `wire caller omitting roles decodes as unknown null roles and rejects roles inside attributes`() {
        val caller = Caller.of(
            "t1",
            Scope("owner-1"),
            "alice",
            attributes = mapOf("departments" to listOf("sales")),
            roles = listOf("teller"),
        )
        val wire = ClusterCodec.wire(model, command.copyWith(causation = null, caller = caller))
        val omittedRolesJson = ClusterCodec.mapper.readTree(
            ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)),
        ) as tools.jackson.databind.node.ObjectNode
        (omittedRolesJson["command"]["caller"] as tools.jackson.databind.node.ObjectNode).remove("roles")
        val omittedRolesRead = ClusterCodec.decodeCommand(ClusterCodec.mapper.writeValueAsBytes(omittedRolesJson))
            .command.read().caller!!
        omittedRolesRead.roles.assert().isNull()
        omittedRolesRead.hasRole("teller").assert().isNull()

        val illegalAttrsJson = ClusterCodec.mapper.readTree(
            ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)),
        ) as ObjectNode
        val wireCaller = illegalAttrsJson["command"]["caller"] as ObjectNode
        (wireCaller["attributes"] as ObjectNode).putArray("roles").add("teller")
        val illegalDecoded = ClusterCodec.decodeCommand(ClusterCodec.mapper.writeValueAsBytes(illegalAttrsJson))
        assertThrows<IllegalArgumentException> { illegalDecoded.command.caller!!.caller() }
            .message.assert().contains("roles")
        val malformed = ClusterCodec.command(model, illegalDecoded.command) as WireCommand.Malformed
        malformed.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        malformed.error.message.assert().contains("roles")
    }

    @Test
    fun `a command's wire text names its type, and nothing of its body, which holds its write-only values`() {
        val wire = ClusterCodec.wire("bank.account.Deposit", command)
            .copyWith(body = ClusterCodec.mapper.readTree("""{"amount":1,"pin":"1234"}"""))

        wire.toString().assert().contains("bank.account.Deposit").doesNotContain("1234")
    }

    @Test
    fun `a command's acting tenant travels with it, and an older writer's command has none`() {
        val wire = ClusterCodec.wire("bank.account.Deposit", command, actingTenant = "t1")
        val read = ClusterCodec.decodeCommand(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        read.command.actingTenant.assert().isEqualTo("t1")
        read.command.assert().isEqualTo(wire)
        // A writer of the version before sends none: the tenant its ref names counts as named.
        val older = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        (older["command"] as tools.jackson.databind.node.ObjectNode).remove("actingTenant")
        ClusterCodec.decodeCommand(ClusterCodec.mapper.writeValueAsBytes(older)).command.actingTenant.assert().isNull()
    }

    @Test
    fun `a relayed request's target travels as named, and an older writer's command has none (#7676)`() {
        val targets = listOf(
            TargetScope.of("t2", Scope("bob")),
            TargetScope.of("t2"),
            TargetScope.of(scope = Scope.NONE),
        )
        for (target in targets) {
            val wire = ClusterCodec.wire("bank.account.Deposit", command, target = target)
            val read = ClusterCodec.decodeCommand(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
            read.command.target.assert().isEqualTo(target)
            read.command.assert().isEqualTo(wire)
        }
        val wire = ClusterCodec.wire("bank.account.Deposit", command, target = TargetScope.of("t2"))
        val older = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        (older["command"] as tools.jackson.databind.node.ObjectNode).remove("target")
        ClusterCodec.decodeCommand(ClusterCodec.mapper.writeValueAsBytes(older)).command.target.assert().isNull()
    }

    /** #7676: [CommandWire.of] takes every member, the target and the relay's mark last, as the codec writes them. */
    @Test
    fun `a CommandWire of the given fields should take the target and the relay's mark`() {
        val wire = ClusterCodec.wire("bank.account.Deposit", command, target = TargetScope.of("t2"), relayed = true)
        CommandWire.of(
            wire.type,
            wire.id,
            wire.requestId,
            wire.ref,
            wire.body,
            wire.expectedVersion,
            wire.scope,
            wire.headers,
            wire.causation,
            wire.operator,
            wire.replyTo,
            wire.caller,
            wire.actingTenant,
            wire.target,
            wire.relayed,
        ).assert().isEqualTo(wire)
    }

    @Test
    fun `a command whose id admission chose travels marked, and an older writer's command reads unmarked (#8545)`() {
        val marked = command.copyWith(assigned = true)
        val wire = ClusterCodec.wire("bank.account.Deposit", marked)
        wire.assigned.assert().isTrue()
        val read = ClusterCodec.decodeCommand(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        read.command.assert().isEqualTo(wire)
        read.command.read().assigned.assert().isTrue()
        ClusterCodec.storedCommand(model, read.command)!!.assigned.assert().isTrue()
        ClusterCodec.wire("bank.account.Deposit", command).read().assigned.assert().isFalse()
        wire.copyWith(assigned = false).assert().isEqualTo(ClusterCodec.wire("bank.account.Deposit", command))
        val older = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        (older["command"] as tools.jackson.databind.node.ObjectNode).remove("assigned")
        ClusterCodec.decodeCommand(ClusterCodec.mapper.writeValueAsBytes(older)).command.assigned.assert().isFalse()
    }

    @Test
    fun `the codec registers the Kotlin module and Wow's value class, time, transport, state event, strict read and enum modules only, whatever else is on the class path`() {
        ClusterCodec.mapper.registeredModules().map { it.moduleName }
            .assert().containsExactly(
                KotlinModule.Builder().build().moduleName,
                "wow-value-classes",
                "wow-month-names",
                "wow-whole-decimals",
                "wow-kotlin-durations",
                "wow-transport",
                "wow-state-event",
                "wow-strict-reads",
                WowEnums.MODULE_NAME,
            )
        // DiscoverableModule is registered for discovery in this test class path, and would change the body.
        val discovering = JsonMapper.builder().findAndAddModules().build()
        discovering.registeredModules().map { it.javaClass.name }.assert().contains(DiscoverableModule::class.java.name)
        discovering.valueToTree<JsonNode>(command.body).isString.assert().isTrue()
        val body = ClusterCodec.wire(model, command).body
        body.isObject.assert().isTrue()
        body["amount"].asInt().assert().isEqualTo(5)
    }

    @Test
    fun `a forwarded command body keeps its numbers exact`() {
        val pay = Command("c-2", "r-2", ref, Pay(BigDecimal("2.50"), mapOf("fee" to BigDecimal("0.10"))))
        val request = ForwardCommand(command = ClusterCodec.wire(model, pay), deadline = 1L)
        val bytes = ClusterCodec.encode(request)
        bytes.decodeToString().assert().contains(""""amount":2.50""", """"fee":0.10""")
        val read = ClusterCodec.decodeCommand(bytes)
        read.command.body["amount"].decimalValue().assert().isEqualTo(BigDecimal("2.50"))
        // The untyped extra reads its decimal back as a BigDecimal of the same scale, never a Double.
        read.command.read().assert().isEqualTo(pay)
    }

    @Test
    fun `a command whose type the model does not know is not read`() {
        val wire = ClusterCodec.wire(model, command).copyWith(type = "bank.account.Withdraw")
        ClusterCodec.command(model, wire).assert().isEqualTo(WireCommand.UnknownType)
    }

    @Test
    fun `a reply round-trips its wire form`() {
        val reply = ForwardReply(result = result, reached = listOf(result.copyWith(hop = Hop.handled("p", "bank"))))
        ClusterCodec.decodeReply(ClusterCodec.encode(reply)).assert().isEqualTo(reply)
        val rejected = result.copyWith(status = CommandResult.Status.REJECTED, error = ErrorInfo("bank.no", "No."))
        ClusterCodec.decodeReply(
            ClusterCodec.encode(ForwardReply(result = rejected))
        ).result.assert().isEqualTo(rejected)
        ClusterCodec.decodeReply(ClusterCodec.encode(ForwardReply.refused(Refusal.NOT_OWNER)))
            .refused.assert().isEqualTo(Refusal.NOT_OWNER)
    }

    @Test
    fun `a node of the minor version before reads a newer node's unknown stage as UNKNOWN`() {
        val newer = ClusterCodec.encode(WaitSignal(waitId = "w-1", result = result))
            .decodeToString().replace("\"committed\"", "\"delivered\"").toByteArray()
        ClusterCodec.decodeSignal(newer).result.hop.stage.assert().isEqualTo(Stage.UNKNOWN)
    }

    @Test
    fun `a wait signal round-trips its wire form, its numbers exact (D122)`() {
        val signal = WaitSignal(
            waitId = "w-1",
            result = result.copyWith(results = mapOf("price" to BigDecimal("2.50"), "count" to Long.MAX_VALUE)),
        )
        val decoded = ClusterCodec.decodeSignal(ClusterCodec.encode(signal))
        decoded.assert().isEqualTo(signal)
        (decoded.result.results["price"] as BigDecimal).scale().assert().isEqualTo(2)
        val newer = String(ClusterCodec.encode(signal)).replaceFirst("{", """{"next":true,""")
        ClusterCodec.decodeSignal(newer.toByteArray()).assert().isEqualTo(signal)
    }

    @Test
    fun `a message of the next minor version is read, its unknown fields ignored`() {
        val json = """
            {
              "format": 1, "priority": "high",
              "command": {
                "type": "bank.account.Deposit", "id": "c-1", "requestId": "r-1", "trace": {"a": 1},
                "ref": {"type": {"context": "bank", "name": "account", "kind": "x"}, "tenantId": "t1", "id": "acc-1"},
                "body": {"amount": 5, "memo": "salary"}
              },
              "transport": {
                "wait": {
                  "waitId": "w-1", "origin": {"node": "node-1", "service": "bank-service",
                  "zone": "z"}, "remaining": [{"stage": "handled", "context": "bank", "subscription": "bank.projector",
                  "group": "g"}], "deadline": 1000, "hops": 3
                },
                "baggage": {"k": "v"}
              },
              "deadline": 500
            }
        """.trimIndent()
        val read = ClusterCodec.decodeCommand(json.encodeToByteArray())
        read.format.assert().isEqualTo(ForwardCommand.FORMAT)
        read.transport!!.wait.assert().isEqualTo(wait)
        read.command.read().assert().isEqualTo(Command("c-1", "r-1", ref, Deposit(5, "salary")))
        val reply = """
            {"format": 1, "extra": true, "result": {"format": 1, "commandId": "c-1", "requestId": "r-1",
             "correlationId": "root", "ref": {"type": {"context": "bank", "name": "account"}, "tenantId": "t1",
             "id": "acc-1"}, "hop": {"stage": "committed", "context": "bank"}, "function": {"kind": "command",
             "context": "bank", "processor": "account", "name": "Deposit", "module": "m"}, "status": "succeeded",
             "version": 4, "results": {"receipt": "x-1"}, "signalTime": 99, "latency": 3}}
        """.trimIndent()
        ClusterCodec.decodeReply(reply.encodeToByteArray()).result.assert().isEqualTo(result)
    }

    @Test
    fun `a command's body is the domain's, read as a port reads one, refused for a property its type lacks`() {
        // #7303: a node of the version before read a newer node's forward, or a command from the topic, without the
        // property and committed it, where a port refuses the body. The message's own fields stay lenient.
        val newer = ClusterCodec.wire(model, command).let {
            it.copyWith(body = ClusterCodec.mapper.readTree("""{"amount": 5, "memo": "salary", "currency": "EUR"}"""))
        }
        val malformed = ClusterCodec.command(model, newer) as WireCommand.Malformed
        malformed.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        malformed.error.message.assert().isEqualTo("The body is not a bank.account.Deposit.")
        malformed.error.violations.assert()
            .containsExactly(Violation.of("currency", "unknown-property", "Not a property of its type."))
        // A value of another kind is refused the same way, by the same reader.
        val wrong = newer.copyWith(body = ClusterCodec.mapper.readTree("""{"amount": "five"}"""))
        (ClusterCodec.command(model, wrong) as WireCommand.Malformed).error.violations.single().path
            .assert().isEqualTo("amount")
    }

    @Test
    fun `each message should carry its format, and a reader refuse one of another, its results' included`() {
        val request = ForwardCommand(command = ClusterCodec.wire(model, command), deadline = 1L)
        val written = ClusterCodec.mapper.readTree(ClusterCodec.encode(request)) as ObjectNode
        written["format"].asInt().assert().isEqualTo(ForwardCommand.FORMAT)
        written.has("v").assert().isFalse()
        refused { ClusterCodec.decodeCommand(written.put("format", 2).bytes()) }
            .assert().isEqualTo("A forward is of format 2; this node reads format 1.")

        val reply = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardReply(result = result))) as ObjectNode
        refused { ClusterCodec.decodeReply(reply.deepCopy().put("format", 2).bytes()) }
            .assert().isEqualTo("A forward's reply is of format 2; this node reads format 1.")
        val laterResult = reply.deepCopy().also { (it["result"] as ObjectNode).put("format", 2) }
        refused { ClusterCodec.decodeReply(laterResult.bytes()) }
            .assert().isEqualTo("A command result is of format 2; this node reads format 1.")
        val laterReached = reply.deepCopy().also { it.putArray("reached").add(laterResult["result"]) }
        refused { ClusterCodec.decodeReply(laterReached.bytes()) }
            .assert().isEqualTo("A command result is of format 2; this node reads format 1.")

        val signal = ClusterCodec.mapper.readTree(ClusterCodec.encode(WaitSignal(waitId = "w-1", result = result)))
            as ObjectNode
        val laterSignal = signal.deepCopy().put("format", 2)
        refused { ClusterCodec.decodeSignal(laterSignal.bytes()) }
            .assert().isEqualTo("A wait signal is of format 2; this node reads format 1.")
        refused { ClusterCodec.decodeSignals("[$signal,$laterSignal]".toByteArray()) }
            .assert().isEqualTo("A wait signal is of format 2; this node reads format 1.")
        val signalLaterResult = signal.deepCopy().also { (it["result"] as ObjectNode).put("format", 2) }
        refused { ClusterCodec.decodeSignals(signalLaterResult.bytes()) }
            .assert().isEqualTo("A command result is of format 2; this node reads format 1.")
    }

    private fun ObjectNode.bytes(): ByteArray = toString().toByteArray()

    /** The message of the [UnknownFormatException] [read] throws. */
    private fun refused(read: () -> Any): String? =
        assertThrows<UnknownFormatException> { read() }.message

    @Test
    fun `the loopback channel goes through the wire form`(): Unit = runBlocking {
        val channel = LoopbackClusterChannel()
        val seen = ArrayList<ForwardCommand>()
        channel.bind("node-2:7070") { request ->
            seen += request
            ForwardReply(result = result)
        }
        val request = ForwardCommand(command = ClusterCodec.wire(model, command), deadline = 1L)
        channel.forward("node-2:7070", request).result.assert().isEqualTo(result)
        seen.single().assert().isEqualTo(request)
        channel.unbind("node-2:7070")
        runCatching { channel.forward("node-2:7070", request) }.exceptionOrNull()
            .assert().isInstanceOf(ClusterChannelException::class.java)
    }

    @Test
    fun `a forwarded RefusedCommand round-trips with its type, violations and extensions, and rejects malformed wire`() {
        val refusal = ErrorInfo(
            code = FrameworkCodes.COMMAND_INVALID,
            message = "bank.account.Deposit is invalid.",
            violations = listOf(Violation.of("amount", "positive", "Must be positive.")),
            extensions = mapOf("min" to 1),
        )
        val refused = Command(
            id = "c-refused",
            requestId = "r-refused",
            ref = ref,
            body = RefusedCommand("bank.account.Deposit", refusal),
            causation = Causation("root", "bank.order/t1/o-1@1"),
            assigned = true,
        )
        val wire = ClusterCodec.wireForForward(model, refused)
        wire.type.assert().isEqualTo(RefusedCommand.WIRE_TYPE)
        val treeWire = ClusterCodec.wire(model, refused)
        treeWire.type.assert().isEqualTo(RefusedCommand.WIRE_TYPE)
        treeWire.read().assert().isEqualTo(refused)
        val decoded = ClusterCodec.decodeCommand(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 500L)))
        val restored = decoded.command.read()
        restored.assert().isEqualTo(refused)
        (restored.body as RefusedCommand).refusal.violations.assert().containsExactlyElementsOf(refusal.violations)

        // Malformed RefusedCommand wire body is refused without leaking body values.
        val badWire = wire.copyWith(body = ClusterCodec.mapper.readTree("""{"type":"secret-value"}"""))
        val malformed = ClusterCodec.command(model, badWire) as WireCommand.Malformed
        malformed.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        malformed.error.message.assert().doesNotContain("secret-value")
    }

    @Test
    fun `overflowing floats in forward bodies, results and error extensions fail as JacksonException (#11207)`() {
        val overflowingBodyForward = """
            {"format":1,"command":{"type":"bank.account.Deposit","id":"c-1","requestId":"r-1",
            "ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"a-1"},
            "body":1e2147483648,"scope":{},"headers":{}},"deadline":1000}
        """.trimIndent().toByteArray()
        assertThrows<JacksonException> {
            ClusterCodec.decodeCommand(overflowingBodyForward)
        }

        val fn = """"function":{"kind":"aggregate","context":"bank","processor":"account","name":"Deposit"}"""
        val overflowingSignal = """
            {"format":1,"waitId":"w-1","result":{"format":1,"commandId":"c-1","requestId":"r-1",
            "correlationId":"c-1","ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"a-1"},
            "hop":{"stage":"committed","context":"bank"},$fn,"status":"succeeded","version":1,"duplicate":false,
            "results":{"x":1e2147483648},"derived":[],"signalTime":1,"chainEnded":false,"pending":[]}}
        """.trimIndent().toByteArray()
        assertThrows<JacksonException> {
            ClusterCodec.decodeSignals(overflowingSignal)
        }

        val overflowingErrorSignal = """
            {"format":1,"waitId":"w-1","result":{"format":1,"commandId":"c-1","requestId":"r-1",
            "correlationId":"c-1","ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"a-1"},
            "hop":{"stage":"committed","context":"bank"},$fn,"status":"rejected","version":null,"duplicate":false,
            "error":{"code":"bank.limit","message":"over limit","violations":[],"extensions":{"x":1e2147483648}},
            "results":{},"derived":[],"signalTime":1,"chainEnded":true,"pending":[]}}
        """.trimIndent().toByteArray()
        assertThrows<JacksonException> {
            ClusterCodec.decodeSignals(overflowingErrorSignal)
        }

        val overflowingReply = """
            {"format":1,"result":{"format":1,"commandId":"c-1","requestId":"r-1",
            "correlationId":"c-1","ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"a-1"},
            "hop":{"stage":"committed","context":"bank"},$fn,"status":"succeeded","version":1,"duplicate":false,
            "results":{"x":1e2147483648},"derived":[],"signalTime":1,"chainEnded":false,"pending":[]},"reached":[]}
        """.trimIndent().toByteArray()
        assertThrows<JacksonException> {
            ClusterCodec.decodeReply(overflowingReply)
        }

        val overflowingErrorReply = """
            {"format":1,"result":{"format":1,"commandId":"c-1","requestId":"r-1",
            "correlationId":"c-1","ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"a-1"},
            "hop":{"stage":"committed","context":"bank"},$fn,"status":"rejected","version":null,"duplicate":false,
            "error":{"code":"bank.limit","message":"over limit","violations":[],"extensions":{"x":1e2147483648}},
            "results":{},"derived":[],"signalTime":1,"chainEnded":true,"pending":[]},"reached":[]}
        """.trimIndent().toByteArray()
        assertThrows<JacksonException> {
            ClusterCodec.decodeReply(overflowingErrorReply)
        }

        // Normal floats remain exact BigDecimals.
        val validSignal = """
            {"format":1,"waitId":"w-1","result":{"format":1,"commandId":"c-1","requestId":"r-1",
            "correlationId":"c-1","ref":{"type":{"context":"bank","name":"account"},"tenantId":"t1","id":"a-1"},
            "hop":{"stage":"committed","context":"bank"},$fn,"status":"succeeded","version":1,"duplicate":false,
            "results":{"amount":12.50},"derived":[],"signalTime":1,"chainEnded":false,"pending":[]}}
        """.trimIndent().toByteArray()
        ClusterCodec.decodeSignals(validSignal).single().result.results["amount"]
            .assert().isEqualTo(BigDecimal("12.50"))
    }
}

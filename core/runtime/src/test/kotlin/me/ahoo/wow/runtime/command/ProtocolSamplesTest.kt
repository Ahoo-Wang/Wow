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

package me.ahoo.wow.runtime.command

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WaitWire
import me.ahoo.wow.runtime.cluster.CallerWire
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ClusterMembers
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.KVisibility

/**
 * The wire forms the protocols reference page shows (`documentation/docs/{en,zh}/reference/protocols.md`, design 08):
 * each sample in `src/test/resources/protocols/` is what Wow writes for the values below, so the page's examples are
 * the protocol as it is. A change of a wire form fails here; rerun with `WOW_UPDATE_PROTOCOL_SAMPLES=true` to rewrite
 * the samples, and review the page with them.
 */
class ProtocolSamplesTest {
    private val account = AggregateType("bank", "account")
    private val ref = account.ref("t1", "alice")
    private val operator = Operator("u-42", "t1")
    private val wait = WaitContext(
        "w-7",
        Origin("bank-service", "bank-1"),
        listOf(Hop.snapshot("bank")),
        1760950810000,
    )

    @Test
    fun `a published state event`() {
        val record = StateEventRecord(
            ref = ref,
            version = 2,
            commandId = "c-2",
            requestId = "r-2",
            commandType = "bank.account.Deposit",
            commitTime = 1760950800000,
            events = listOf(StateEventPayload("bank.account.Deposited", 1, tree("""{"amount":100}"""))),
            state = PublishedState(2, FINGERPRINT, tree("""{"owner":"Alice","balance":100}""")),
            scope = Scope("u-42"),
            headers = mapOf(RequestFacts.APP_ID to "teller-app"),
            operator = operator,
            appendId = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07",
        )
        check("state-event", EnvelopeCodec.placed(record, 1).value)
    }

    @Test
    fun `a rejection's published state event`() {
        val rejection = Rejection("bank.account.insufficient-balance", "The balance is 20.", mapOf("balance" to 20))
        val record = StateEventRecord(
            ref = ref,
            version = 3,
            commandId = "c-3",
            requestId = "r-3",
            commandType = "bank.account.Withdraw",
            commitTime = 1760950801000,
            events = listOf(StateEventPayload("bank.account.WithdrawalRefused", 1, tree("""{"amount":150}"""))),
            state = PublishedState(3, FINGERPRINT, tree("""{"owner":"Alice","balance":20}""")),
            scope = Scope("u-42"),
            headers = mapOf(RequestFacts.APP_ID to "teller-app") + EventStreamRecord.rejectionHeaders(rejection),
            operator = operator,
            appendId = "019a00d8-d268-7c5e-9b3a-4f1d2e6a8c07",
        )
        check("rejection-state-event", EnvelopeCodec.placed(record, 1).value)
    }

    @Test
    fun `a command sent to another context`() {
        val execution = ExecutionId(
            "bank",
            "TransferSaga.onRequested",
            AggregateType("bank", "transfer").ref("t1", "tr-9"),
            1
        )
        val wire = ClusterCodec.wire(
            "bank.account.Withdraw",
            Command(
                "c-3",
                "wow:b3281c3c-75c1-38a4-8549-5990c7fa0812",
                ref,
                mapOf("amount" to 30),
                causation = Causation("c-1", "bank.transfer/t1/tr-9@1"),
                operator = operator,
            ),
            ReplyTo.of("bank", execution, partition = 3),
        )
        check("command", CommandMessages.command(wire, 8, wait).value)
    }

    @Test
    fun `a saga's schedule is sent with its command as an object, byte for byte`() {
        val transfer = AggregateType("bank", "transfer").ref("t1", "tr-9")
        val execution = ExecutionId("bank", "TransferSaga.onRequested", transfer, 1)
        val command = tree("""{"reason":"expired","fee":2.50}""") as ObjectNode
        val set = SetSchedule.of("expire", ScheduleRule.After(60_000), "bank.account.Close", command)
        val wire = ClusterCodec.wire(
            Schedules.SET_SCHEDULE,
            Command("c-4", "wow:9fd7e051-be7d-3cc1-a1df-16ac100c3306", ref, set, operator = operator),
            ReplyTo.of("bank", execution, partition = 3),
        )
        val sent = String(CommandMessages.command(wire, 8, wait).value)
        sent.assert().contains(
            """"body":{"key":"expire","rule":{"type":"after","millis":60000},"commandType":"bank.account.Close",""" +
                """"command":{"reason":"expired","fee":2.50}}""",
        )
    }

    @Test
    fun `a rejection receipt`() {
        val rejected = CommandReceipt.Rejected<Any>(
            "c-3",
            "bank.account.Withdraw",
            ref,
            ErrorInfo("bank.account.insufficient-balance", "The balance is 20."),
            Causation("c-1", "bank.transfer/t1/tr-9@1"),
            ExecutionId("bank", "TransferSaga.onRequested", AggregateType("bank", "transfer").ref("t1", "tr-9"), 1),
            operator,
            Scope("u-42"),
            version = 4,
        )
        check("command-receipt", CommandMessages.receipt(rejected, 3).value)
    }

    @Test
    fun `a wait signal`() {
        val result = CommandResult.succeeded(
            commandId = "c-2",
            requestId = "r-2",
            correlationId = "c-2",
            ref = ref,
            hop = Hop.snapshot("bank"),
            function = FunctionInfo(FunctionKind.SYSTEM, "bank", "wow", "snapshot"),
            version = 2,
            signalTime = 1760950800042,
        )
        check("wait-signal", ClusterCodec.encode(WaitSignal(waitId = "w-7", result = result)))
    }

    @Test
    fun `every wire class field should appear in its section of the protocols page in both languages`() {
        val root = File(requireNotNull(System.getProperty(ROOT)) { "System property $ROOT is not set." })
        val missing = mutableListOf<String>()
        for (language in LANGUAGES) {
            val page = "documentation/docs/$language/reference/protocols.md"
            val sections = sectionsOf(File(root, page).readText())
            for (spec in DOCUMENTED_STRUCTURES) {
                val tokens = spec.sections.flatMap { anchor ->
                    val text = sections[anchor]
                    if (text == null) {
                        missing += "$page: missing section #$anchor for ${spec.type.simpleName}"
                        emptySet()
                    } else {
                        codeTokensOf(text, root)
                    }
                }.toSet()
                if (spec.sections.any { it !in sections }) continue
                for (field in wireFieldsOf(spec.type)) {
                    if (field !in tokens) {
                        missing += "$page (#${spec.sections.joinToString("/")}): ${spec.type.simpleName}.$field"
                    }
                }
            }
        }
        missing.assert().describedAs(missing.joinToString("\n")).isEmpty()
    }

    @Test
    fun `every Kafka envelope header constant should appear in the Headers row in both languages`() {
        val root = File(requireNotNull(System.getProperty(ROOT)) { "System property $ROOT is not set." })
        val headers = EnvelopeHeaders::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
        headers.assert().isNotEmpty()
        val missing = mutableListOf<String>()
        for ((language, rowLabel) in HEADER_ROW_LABELS) {
            val page = "documentation/docs/$language/reference/protocols.md"
            val section = requireNotNull(sectionsOf(File(root, page).readText())["kafka-envelope"]) {
                "$page: missing #kafka-envelope"
            }
            val row = section.lineSequence().firstOrNull { it.startsWith("| $rowLabel |") }
            if (row == null) {
                missing += "$page (#kafka-envelope): missing row '| $rowLabel |'"
                continue
            }
            val spans = INLINE_CODE.findAll(row).map { it.groupValues[1] }.toSet()
            for (header in headers) {
                if (header !in spans) {
                    missing += "$page (#kafka-envelope, $rowLabel row): missing `$header`"
                }
            }
        }
        missing.assert().describedAs(missing.joinToString("\n")).isEmpty()
    }

    @Test
    fun `every EventStreamRecord system header constant should appear in the Event stream headers row in both languages`() {
        val root = File(requireNotNull(System.getProperty(ROOT)) { "System property $ROOT is not set." })
        val headers = EventStreamRecord::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
            .filter { it.startsWith("wow.") && !it.endsWith(".") } + "wow.migrate.owner"
        headers.assert().isNotEmpty()
        val missing = mutableListOf<String>()
        for (language in LANGUAGES) {
            val page = "documentation/docs/$language/reference/protocols.md"
            val section = requireNotNull(sectionsOf(File(root, page).readText())["event-stream"]) {
                "$page: missing #event-stream"
            }
            val row = section.lineSequence().firstOrNull { it.startsWith("| `headers` |") }
            if (row == null) {
                missing += "$page (#event-stream): missing row '| `headers` |'"
                continue
            }
            val spans = INLINE_CODE.findAll(row).map { it.groupValues[1] }.toSet()
            for (header in headers) {
                if (header !in spans) {
                    missing += "$page (#event-stream, headers row): missing `$header`"
                }
            }
        }
        missing.assert().describedAs(missing.joinToString("\n")).isEmpty()
    }

    @Test
    fun `every protocol envelope and stored log sample should appear in the protocols page in both languages`() {
        val root = File(requireNotNull(System.getProperty(ROOT)) { "System property $ROOT is not set." })
        val expected = (
            SAMPLES.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".json") }
                .map { "core/runtime/src/test/resources/protocols/${it.name}" } +
                requiredStoredLogSamples(root)
            ).sorted()
        expected.assert().isNotEmpty()
        val missing = mutableListOf<String>()
        for (language in LANGUAGES) {
            val page = "documentation/docs/$language/reference/protocols.md"
            val included = SAMPLE_COMMENT.findAll(File(root, page).readText()).map { it.groupValues[1] }.toSet()
            for (sample in expected) {
                if (sample !in included) {
                    missing += "$page: missing <!-- sample: $sample -->"
                }
            }
        }
        missing.assert().describedAs(missing.joinToString("\n")).isEmpty()
    }

    private fun check(name: String, bytes: ByteArray) {
        val actual = pretty(WowJson.mapper.readTree(bytes)) + "\n"
        val file = File(SAMPLES, "$name.json")
        if (System.getenv(UPDATE) == "true") {
            file.parentFile.mkdirs()
            file.writeText(actual)
        }
        actual.assert().describedAs("$file, rewritten with $UPDATE=true").isEqualTo(file.readText())
    }

    private fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

    private data class DocumentedStructure(val type: KClass<*>, val sections: List<String>) {
        constructor(type: KClass<*>, vararg sections: String) : this(type, sections.toList())
    }

    private companion object {
        const val ROOT = "wow-test.repository.root"
        const val UPDATE = "WOW_UPDATE_PROTOCOL_SAMPLES"
        val LANGUAGES = listOf("en", "zh")
        val HEADER_ROW_LABELS = mapOf("en" to "Headers", "zh" to "头")
        val SAMPLE_COMMENT = Regex("""^<!-- sample: (\S+) -->[ \t]*$""", RegexOption.MULTILINE)
        val SQL_SECTION = Regex("""^-- == ([\w.-]+) ==[ \t]*$""")
        const val PARTITIONER_GOLDEN = "core/spi/src/test/resources/protocols/partitioner-golden.json"
        const val PG_DDL = "backends/postgres/src/test/resources/frozen/postgres-ddl.sql"
        const val PG_ROWS = "backends/postgres/src/test/resources/frozen/postgres-rows.json"
        const val MONGO_DOCS = "backends/mongo/src/test/resources/frozen/mongo-documents.json"
        const val MONGO_INDEXES = "backends/mongo/src/test/resources/frozen/mongo-indexes.json"
        val EXCLUDED_LOG_SAMPLES = setOf(
            "$PG_DDL#event_log_registry_and_partitions",
            "$MONGO_DOCS#log_counter",
        )

        /** Discovers all stored-log frozen samples dynamically so new `log_*`/`event_log*` entries cannot be missed. */
        fun requiredStoredLogSamples(root: File): List<String> {
            val pgDdlSections = File(root, PG_DDL).readLines()
                .mapNotNull { SQL_SECTION.matchEntire(it)?.groupValues?.get(1) }
                .filter { it.startsWith("event_log") }
                .map { "$PG_DDL#$it" }
            val pgRowKeys = WowJson.mapper.readTree(File(root, PG_ROWS)).propertyNames()
                .filter { it.startsWith("log_") }
                .map { "$PG_ROWS#$it" }
            val mongoDocKeys = WowJson.mapper.readTree(File(root, MONGO_DOCS)).propertyNames()
                .filter { it.startsWith("log_") }
                .map { "$MONGO_DOCS#$it" }
            val mongoIndex = listOf("$MONGO_INDEXES#indexes.event_log")
                .filter { WowJson.mapper.readTree(File(root, MONGO_INDEXES)).path("indexes").has("event_log") }
            return (listOf(PARTITIONER_GOLDEN) + pgDdlSections + pgRowKeys + mongoDocKeys + mongoIndex)
                .filterNot { it in EXCLUDED_LOG_SAMPLES }
        }
        val HEADING_ANCHOR = Regex("""\{#([a-z0-9-]+)\}\s*$""")
        val INLINE_CODE = Regex("""`([^`]+)`""")
        val IDENTIFIER = Regex("""[A-Za-z][A-Za-z0-9_-]*""")
        val JSON_KEY = Regex(""""([A-Za-z][A-Za-z0-9_-]*)"\s*:""")

        /**
         * Every wire structure in design 08's first table and the nested structures whose fields the protocols page
         * spells out, mapped to the section anchor(s) that hold their fields (#10384).
         */
        val DOCUMENTED_STRUCTURES = listOf(
            // Common values
            DocumentedStructure(AggregateType::class, "common-values"),
            DocumentedStructure(AggregateRef::class, "common-values"),
            DocumentedStructure(Scope::class, "common-values"),
            DocumentedStructure(Causation::class, "common-values"),
            DocumentedStructure(Operator::class, "common-values"),
            DocumentedStructure(Hop::class, "common-values"),
            // Event stream & transport
            DocumentedStructure(EventStreamRecord::class, "event-stream"),
            DocumentedStructure(EventRecord::class, "event-stream"),
            DocumentedStructure(Transport::class, "event-stream"),
            // State event (inherits Event stream fields; transport is carried in the Kafka envelope)
            DocumentedStructure(StateEventRecord::class, "event-stream", "state-event", "kafka-envelope"),
            DocumentedStructure(StateEventPayload::class, "event-stream", "state-event"),
            DocumentedStructure(PublishedState::class, "state-event"),
            // Kafka envelope
            DocumentedStructure(Envelope::class, "kafka-envelope"),
            // Commands on a topic
            DocumentedStructure(CommandWire::class, "commands-on-a-topic"),
            DocumentedStructure(ReplyTo::class, "commands-on-a-topic"),
            DocumentedStructure(CallerWire::class, "commands-on-a-topic"),
            DocumentedStructure(TargetScope::class, "commands-on-a-topic"),
            DocumentedStructure(WaitContext::class, "commands-on-a-topic"),
            DocumentedStructure(Origin::class, "commands-on-a-topic"),
            // Receipts
            DocumentedStructure(CommandReceipt.Rejected::class, "receipts"),
            DocumentedStructure(CommandReceipt.Committed::class, "receipts"),
            DocumentedStructure(ExecutionId::class, "receipts"),
            // Command result
            DocumentedStructure(CommandResult::class, "command-result"),
            DocumentedStructure(FunctionInfo::class, "command-result"),
            DocumentedStructure(ErrorInfo::class, "command-result"),
            DocumentedStructure(Violation::class, "command-result"),
            DocumentedStructure(TransformedFrom::class, "command-result"),
            // Wait signal
            DocumentedStructure(WaitSignal::class, "wait-signal"),
            // Cluster channel
            DocumentedStructure(ForwardCommand::class, "cluster-channel"),
            DocumentedStructure(ForwardReply::class, "cluster-channel"),
            DocumentedStructure(ParkedNotification::class, "cluster-channel"),
            DocumentedStructure(ClusterMembers::class, "cluster-channel"),
            DocumentedStructure(ClusterMembers.NodeEndpoint::class, "cluster-channel"),
            // Service calls (Wow-Call)
            DocumentedStructure(CallWire::class, "wow-call"),
            DocumentedStructure(RequestWire::class, "wow-call"),
            DocumentedStructure(TargetWire::class, "wow-call"),
            DocumentedStructure(WaitWire::class, "wow-call"),
            DocumentedStructure(WaitWire.Origin::class, "wow-call"),
            // Snapshot
            DocumentedStructure(SnapshotRecord::class, "snapshot"),
        )

        /** Parameter names of the non-private constructor of [type], so null-omitted fields stay guarded. */
        fun wireFieldsOf(type: KClass<*>): List<String> {
            val constructors = type.constructors.filter { it.visibility != KVisibility.PRIVATE }
            val constructor = constructors.singleOrNull()
                ?: error("${type.qualifiedName} has ${constructors.size} non-private constructors; expected 1.")
            return constructor.parameters.map {
                requireNotNull(it.name) { "Unnamed constructor parameter in ${type.qualifiedName}." }
            }
        }

        /** Splits a Markdown page into `##` sections keyed by explicit `{#anchor}` or slugified heading. */
        fun sectionsOf(markdown: String): Map<String, String> {
            val sections = linkedMapOf<String, StringBuilder>()
            var current: StringBuilder? = null
            var inFence = false
            for (line in markdown.lineSequence()) {
                if (line.trimStart().startsWith("```")) {
                    inFence = !inFence
                } else if (!inFence && line.startsWith("## ")) {
                    val heading = line.removePrefix("## ").trim()
                    val anchor = HEADING_ANCHOR.find(heading)?.groupValues?.get(1)
                        ?: heading.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
                    current = sections.getOrPut(anchor) { StringBuilder() }
                    continue
                }
                current?.appendLine(line)
            }
            return sections.mapValues { it.value.toString() }
        }

        /**
         * Field names written as code in [section]: inline code spans, `{…}` forms, and JSON example keys
         * (expanding live empty fences from [root]).
         */
        fun codeTokensOf(section: String, root: File): Set<String> {
            val tokens = hashSetOf<String>()
            var inJson = false
            var inFence = false
            var pendingSample: String? = null
            for (line in section.lineSequence()) {
                val trimmed = line.trimStart()
                if (trimmed.startsWith("```")) {
                    inFence = !inFence
                    inJson = inFence && trimmed.removePrefix("```").trim().startsWith("json")
                    if (inJson) addSampleJsonKeys(pendingSample, root, tokens)
                    pendingSample = null
                    continue
                }
                if (inFence) {
                    if (inJson) addJsonKeys(line, tokens)
                    continue
                }
                val sampleMatch = SAMPLE_COMMENT.matchEntire(trimmed)
                if (sampleMatch != null) {
                    pendingSample = sampleMatch.groupValues[1]
                    continue
                }
                if (trimmed.isNotEmpty()) pendingSample = null
                addInlineTokens(line, tokens)
            }
            return tokens
        }

        private fun addSampleJsonKeys(sample: String?, root: File, tokens: MutableSet<String>) {
            val file = sample?.substringBefore('#')?.let { File(root, it) } ?: return
            if (file.isFile) addJsonKeys(file.readText(), tokens)
        }

        private fun addJsonKeys(text: String, tokens: MutableSet<String>) {
            JSON_KEY.findAll(text).forEach { tokens += it.groupValues[1] }
        }

        private fun addInlineTokens(line: String, tokens: MutableSet<String>) {
            for (match in INLINE_CODE.findAll(line)) {
                val code = match.groupValues[1].trim()
                if (code.startsWith("{") && code.endsWith("}")) {
                    IDENTIFIER.findAll(code).forEach { tokens += it.value }
                } else {
                    tokens += code
                }
            }
        }

        /** A state schema fingerprint as the kernel computes it: the first 16 hex characters of a SHA-256. */
        const val FINGERPRINT = "43bfa906ccc015f9"
        val SAMPLES = File("src/test/resources/protocols")

        /** [node] with two spaces of indentation and `"name": value`, as the page shows it. */
        fun pretty(node: JsonNode, indent: String = ""): String {
            val inner = "$indent  "
            return when {
                node.isObject && node.isEmpty -> "{}"
                node.isArray && node.isEmpty -> "[]"
                node.isObject -> node.properties().joinToString(",\n", "{\n", "\n$indent}") { (key, value) ->
                    "$inner${WowJson.mapper.writeValueAsString(key)}: ${pretty(value, inner)}"
                }

                node.isArray -> node.joinToString(",\n", "[\n", "\n$indent]") { "$inner${pretty(it, inner)}" }
                else -> WowJson.mapper.writeValueAsString(node)
            }
        }
    }
}

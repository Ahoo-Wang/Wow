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

import com.fasterxml.jackson.annotation.JsonIgnore
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.runtime.cluster.CallerWire
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.cluster.admittedSource
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.GOLDEN_DIR
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.UPDATE
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.UPDATE_PROP
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.WAIT
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.renderPayload
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleCommandMessage
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleCommandWire
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleCommittedReceipt
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleCommittedReceiptMessage
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleRejectedReceipt
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleRejectedReceiptMessage
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleScheduledCommandMessage
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleScheduledCommandWire
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleStateEventMessage
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleStateEventRecord
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleTopicNames
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleTransport
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.reflect.KClass
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaGetter

/**
 * Versioned wire-sample regression guard (#10425):
 * - Keeps one directory per minor release under `src/test/resources/frozen/<x.Y.0>/runtime-wire.json`.
 * - While `gradle.properties`'s `version` is a pre-release of `x.Y.0`, verifies the current output equals that
 *   directory's sample (and `-Dwow-test.snapshot.update=true` rewrites only this directory). Once `x.Y.0` ships, the
 *   directory stays frozen without rewriting or byte-comparing it.
 * - Reads every `frozen/<x.Y.0>/runtime-wire.json` directory through [EnvelopeCodec], [CommandMessages], and
 *   [TransportCodec], comparing every decoded value against that release's expected values so a field renamed on both
 *   sides fails immediately.
 */
class FrozenWireSamplesTest {
    @Test
    fun `the current minor release directory should hold the wire sample`() {
        val release = FrozenRelease.current(repositoryRoot())
        verifyCurrentSample(GOLDEN_DIR, release, renderPayload(), UPDATE)
    }

    @Test
    fun `every frozen release wire sample should decode to the values it was written from`() {
        val release = FrozenRelease.current(repositoryRoot())
        verifyAllReleaseSamples(GOLDEN_DIR, release.minorDir, ::expectedOf)
    }

    @Test
    fun `release version parsing maps pre-releases and patches to their minor directory`() {
        FrozenRelease.parse("10.0.0-rc.32").assert().isEqualTo(FrozenRelease("10.0.0-rc.32", "10.0.0", true))
        FrozenRelease.parse("10.0.0").assert().isEqualTo(FrozenRelease("10.0.0", "10.0.0", false))
        FrozenRelease.parse("10.0.1").assert().isEqualTo(FrozenRelease("10.0.1", "10.0.0", false))
        FrozenRelease.parse("10.0.1-rc.1").assert().isEqualTo(FrozenRelease("10.0.1-rc.1", "10.0.0", false))
        FrozenRelease.parse("10.1.0-alpha.1").assert().isEqualTo(FrozenRelease("10.1.0-alpha.1", "10.1.0", true))
        FrozenRelease.parse("10.1.0").assert().isEqualTo(FrozenRelease("10.1.0", "10.1.0", false))
    }

    @Test
    fun `writer compares during pre-release, skips equality after release, and updates only its own directory`(
        @TempDir root: Path,
    ) {
        val prev = root.resolve("10.0.0").apply { createDirectories() }.resolve(FILE_NAME)
        prev.writeText("frozen-10.0.0\n")

        // From 10.0.0 on (and patches like 10.0.1), presence is checked; output need not match and update leaves it alone.
        verifyCurrentSample(root, FrozenRelease.parse("10.0.0"), "extended-output\n", update = false)
        verifyCurrentSample(root, FrozenRelease.parse("10.0.1"), "extended-output\n", update = false)
        verifyCurrentSample(root, FrozenRelease.parse("10.0.0"), "extended-output\n", update = true)
        prev.readText().assert().isEqualTo("frozen-10.0.0\n")

        // Next minor pre-release requires its own directory and rewrites only that directory.
        val nextRelease = FrozenRelease.parse("10.1.0-alpha.1")
        assertThrows<AssertionError> {
            verifyCurrentSample(root, nextRelease, "next-output\n", update = false)
        }
        verifyCurrentSample(root, nextRelease, "next-output\n", update = true)
        prev.readText().assert().isEqualTo("frozen-10.0.0\n")
        root.resolve("10.1.0/$FILE_NAME").readText().assert().isEqualTo("next-output\n")
        assertThrows<AssertionError> {
            verifyCurrentSample(root, nextRelease, "drifted-output\n", update = false)
        }
    }

    @Test
    fun `reader tolerates optional header and topic additions in a newer minor while keeping earlier minor green`(
        @TempDir root: Path,
    ) {
        val sampleText = GOLDEN_DIR.resolve("10.0.0/$FILE_NAME").readText()
        // 10.0.0 omits an optional payload field (decidedAt) and newer optional header/topic that 10.1.0 adds.
        val oldTree = WowJson.mapper.readTree(sampleText) as ObjectNode
        (oldTree.get("command_message").get("value").get("payload") as ObjectNode).remove("decidedAt")
        root.resolve("10.0.0").apply { createDirectories() }.resolve(FILE_NAME)
            .writeText(WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(oldTree) + "\n")

        val nextTree = WowJson.mapper.readTree(sampleText) as ObjectNode
        (nextTree.get("topic_names") as ObjectNode).put("future_topic", "wow.bank.future")
        (nextTree.get("command_message").get("headers") as ObjectNode).put("wow-future", "1")
        root.resolve("10.1.0").apply { createDirectories() }.resolve(FILE_NAME)
            .writeText(WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(nextTree) + "\n")

        val base = expectedOf("10.0.0")
        val oldWire = CommandWire(
            type = base.commandWire.type,
            id = base.commandWire.id,
            requestId = base.commandWire.requestId,
            ref = base.commandWire.ref,
            body = base.commandWire.body,
            expectedVersion = base.commandWire.expectedVersion,
            scope = base.commandWire.scope,
            headers = base.commandWire.headers,
            causation = base.commandWire.causation,
            operator = base.commandWire.operator,
            replyTo = base.commandWire.replyTo,
            caller = base.commandWire.caller,
            actingTenant = base.commandWire.actingTenant,
            target = base.commandWire.target,
            relayed = base.commandWire.relayed,
            assigned = base.commandWire.assigned,
            decidedAt = null,
        )
        val oldExpected = base.copy(commandWire = oldWire)
        val nextExpected = base.copy(
            topicNames = base.topicNames + ("future_topic" to "wow.bank.future"),
            commandHeaders = base.commandHeaders + ("wow-future" to "1"),
        )
        verifyAllReleaseSamples(root, "10.1.0") { release ->
            if (release == "10.1.0") nextExpected else oldExpected
        }

        // An unknown top-level section nobody reads must fail loudly.
        val unknown = WowJson.mapper.readTree(sampleText) as ObjectNode
        unknown.put("unverified_section", "value")
        assertThrows<AssertionError> {
            verifyStoredSample(unknown, base, "unknown-section")
        }
    }

    @Test
    fun `every wire class property is present and renaming any structural wire field fails the reader`() {
        // Completeness against today's rendered payload so future compatible optional fields don't break frozen 10.0.0.
        val currentTree = WowJson.mapper.readTree(renderPayload())
        val missing = WIRE_SECTIONS.flatMap { (path, type) ->
            val node = resolveObject(currentTree, path)
            serializedPropertiesOf(type).filter { prop ->
                "$path.$prop" !in FIXED_OR_NULL_FIELDS && !node.has(prop)
            }.map { "$path.$it (${type.simpleName})" }
        }
        missing.assert().describedAs("Wire properties absent from current rendered payload").isEmpty()

        // Mechanical every-member rename proof over every versioned frozen directory.
        val directories = versionedDirectories(GOLDEN_DIR)
        directories.assert().isNotEmpty()
        directories.forEach { directory ->
            val release = directory.name
            val sampleText = directory.resolve(FILE_NAME).readText()
            val tree = WowJson.mapper.readTree(sampleText)
            val expected = expectedOf(release)
            val targets = collectStructuralKeys(tree)
            targets.size.assert()
                .describedAs("$release control count of structural wire keys tested")
                .isGreaterThan(MIN_STRUCTURAL_KEYS)
            val survived = targets.filter { target ->
                val mutated = WowJson.mapper.readTree(sampleText)
                renameAt(mutated, target)
                try {
                    verifyStoredSample(mutated, expected, "mutated:$release:${target.label}")
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            survived.map { it.label }.assert()
                .describedAs("$release structural wire keys whose rename did not fail the reader")
                .isEmpty()
        }
    }

    private fun verifyAllReleaseSamples(
        root: Path,
        currentMinorDir: String,
        expectations: (String) -> ExpectedWireSample,
    ) {
        val directories = versionedDirectories(root)
        directories.map { it.name }.assert().contains(currentMinorDir)
        directories.forEach { directory ->
            val file = directory.resolve(FILE_NAME)
            file.exists().assert().describedAs("Missing $file").isTrue()
            verifyStoredSample(WowJson.mapper.readTree(file.readText()), expectations(directory.name), directory.name)
        }
    }

    private fun verifyCurrentSample(root: Path, release: FrozenRelease, actual: String, update: Boolean) {
        val file = root.resolve(release.minorDir).resolve(FILE_NAME)
        if (update) {
            if (!release.isPreReleaseOfMinor && file.exists()) {
                return
            }
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError(
                "Missing versioned wire sample $file for version ${release.version}: " +
                    "run with -D$UPDATE_PROP=true to write it.",
            )
        }
        if (release.isPreReleaseOfMinor) {
            actual.assert()
                .describedAs("Frozen wire sample $file for ${release.version} (rewrite with -D$UPDATE_PROP=true)")
                .isEqualTo(file.readText())
        }
    }

    private fun verifyStoredSample(root: JsonNode, expected: ExpectedWireSample, release: String) {
        val sections = root.propertyNames()
        sections.assert().describedAs("$release sections").isEqualTo(KNOWN_SECTIONS)
        verifyTopicNames(root.get("topic_names"), expected, release)
        verifyCommandMessage(root.get("command_message"), expected, release)
        verifyScheduledCommandMessage(root.get("scheduled_command_message"), expected, release)
        verifyCommittedReceiptMessage(root.get("committed_receipt_message"), expected, release)
        verifyRejectedReceiptMessage(root.get("rejected_receipt_message"), expected, release)
        verifyStateEventMessage(root.get("state_event_with_access_message"), expected, release)
        verifyTransport(root.get("transport"), expected, release)
    }

    private fun verifyTopicNames(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val actual = node.properties().associate { (key, value) -> key to value.stringValue() }
        expected.requiredTopicNames.forEach { key ->
            actual.containsKey(key).assert().describedAs("$release topic_names.$key").isTrue()
        }
        actual.forEach { (key, value) ->
            value.assert().describedAs("$release topic_names.$key").isEqualTo(expected.topicNames[key])
        }
    }

    private fun verifyCommandMessage(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val envelope = decodeMessage(
            node = node,
            expectedKey = expected.commandMessage.key,
            expectedPartition = expected.commandMessage.partition,
            expectedHeaders = expected.commandHeaders,
            requiredHeaders = REQUIRED_ENVELOPE_HEADERS,
            kind = EnvelopeKind.COMMAND,
            release = release,
        )
        envelope.id.assert().describedAs("$release command id").isEqualTo("c-3")
        envelope.type.assert().describedAs("$release command type").isEqualTo("bank.account.Withdraw")
        envelope.transport.assert().describedAs("$release command transport")
            .isEqualTo(Transport(wait = WAIT, trace = mapOf("traceparent" to "00-cmd-01")))
        CommandMessages.commandOf(envelope).assert().describedAs("$release command wire")
            .isEqualTo(expected.commandWire)
    }

    private fun verifyScheduledCommandMessage(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val envelope = decodeMessage(
            node = node,
            expectedKey = expected.scheduledCommandMessage.key,
            expectedPartition = expected.scheduledCommandMessage.partition,
            expectedHeaders = expected.scheduledCommandMessage.headers,
            requiredHeaders = REQUIRED_ENVELOPE_HEADERS,
            kind = EnvelopeKind.COMMAND,
            release = release,
        )
        envelope.id.assert().describedAs("$release scheduled command id").isEqualTo(expected.scheduledCommandWire.id)
        envelope.type.assert().describedAs("$release scheduled command type").isEqualTo("bank.account.Close")
        envelope.transport.assert().describedAs("$release scheduled command transport").isNull()
        val wire = CommandMessages.commandOf(envelope)
        wire.assert().describedAs("$release scheduled command wire").isEqualTo(expected.scheduledCommandWire)
        // Read as a timer's, whose source its target compares: what a release wrote is never taken for another's.
        wire.admittedSource().assert().describedAs("$release scheduled command source").isNotNull()
            .isEqualTo(expected.scheduledCommandWire.sourceAppendId)
    }

    private fun verifyCommittedReceiptMessage(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val envelope = decodeMessage(
            node = node,
            expectedKey = expected.committedReceiptMessage.key,
            expectedPartition = expected.committedReceiptMessage.partition,
            expectedHeaders = expected.committedReceiptHeaders,
            requiredHeaders = REQUIRED_ENVELOPE_HEADERS,
            kind = EnvelopeKind.COMMAND_RECEIPT,
            release = release,
        )
        envelope.id.assert().describedAs("$release committed receipt id").isEqualTo("c-3")
        envelope.type.assert().describedAs("$release committed receipt type").isEqualTo("bank.account.Withdraw")
        envelope.transport.assert().describedAs("$release committed receipt transport")
            .isEqualTo(Transport(wait = WAIT, trace = mapOf("traceparent" to "00-rcpt-01")))
        val viaDispatch = CommandMessages.receiptOf(envelope)
        viaDispatch.assert().describedAs("$release receiptOf(committed)")
            .isInstanceOf(CommandReceipt.Committed::class.java)
        viaDispatch.assert().describedAs("$release committed receipt").isEqualTo(expected.committedReceipt)
        CommandMessages.committedOf(envelope).assert().describedAs("$release committedOf")
            .isEqualTo(expected.committedReceipt)
    }

    private fun verifyRejectedReceiptMessage(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val envelope = decodeMessage(
            node = node,
            expectedKey = expected.rejectedReceiptMessage.key,
            expectedPartition = expected.rejectedReceiptMessage.partition,
            expectedHeaders = expected.rejectedReceiptHeaders,
            requiredHeaders = REQUIRED_ENVELOPE_HEADERS,
            kind = EnvelopeKind.COMMAND_RECEIPT,
            release = release,
        )
        envelope.id.assert().describedAs("$release rejected receipt id").isEqualTo("c-4")
        envelope.type.assert().describedAs("$release rejected receipt type").isEqualTo("bank.account.Withdraw")
        envelope.transport.assert().describedAs("$release rejected receipt transport").isNull()
        val viaDispatch = CommandMessages.receiptOf(envelope)
        viaDispatch.assert().describedAs("$release receiptOf(rejected)")
            .isInstanceOf(CommandReceipt.Rejected::class.java)
        viaDispatch.assert().describedAs("$release rejected receipt").isEqualTo(expected.rejectedReceipt)
        CommandMessages.rejectedOf(envelope).assert().describedAs("$release rejectedOf")
            .isEqualTo(expected.rejectedReceipt)
    }

    private fun verifyStateEventMessage(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val envelope = decodeMessage(
            node = node,
            expectedKey = expected.stateEventMessage.key,
            expectedPartition = expected.stateEventMessage.partition,
            expectedHeaders = expected.stateEventHeaders,
            requiredHeaders = REQUIRED_STATE_EVENT_HEADERS,
            kind = EnvelopeKind.STATE_EVENT,
            release = release,
        )
        envelope.id.assert().describedAs("$release state-event id").isEqualTo("bank.account/t1/alice@4")
        envelope.type.assert().describedAs("$release state-event type").isEqualTo("bank.account")
        envelope.transport.assert().describedAs("$release state-event transport")
            .isEqualTo(Transport(wait = WAIT, trace = mapOf("traceparent" to "00-se-01")))
        EnvelopeCodec.stateEventOf(envelope).assert().describedAs("$release state-event record")
            .isEqualTo(expected.stateEventRecord)
    }

    private fun verifyTransport(node: JsonNode, expected: ExpectedWireSample, release: String) {
        val bytes = WowJson.mapper.writeValueAsBytes(node)
        TransportCodec.decode(bytes).assert().describedAs("$release transport").isEqualTo(expected.transport)
    }

    private fun decodeMessage(
        node: JsonNode,
        expectedKey: String,
        expectedPartition: Int?,
        expectedHeaders: Map<String, String>,
        requiredHeaders: Set<String>,
        kind: EnvelopeKind,
        release: String,
    ): Envelope {
        node.get("key").stringValue().assert().describedAs("$release $kind key").isEqualTo(expectedKey)
        val partition = node.get("partition").takeIf { !it.isNull }?.intValue()
        partition.assert().describedAs("$release $kind partition").isEqualTo(expectedPartition)
        val headers = node.get("headers").properties().associate { (key, value) -> key to value.stringValue() }
        EnvelopeCodec.hasEnvelopeHeader(headers).assert().describedAs("$release $kind envelope headers").isTrue()
        EnvelopeCodec.checkHeaders(headers, kind)
        requiredHeaders.forEach { header ->
            headers.containsKey(header).assert().describedAs("$release $kind header $header").isTrue()
        }
        headers.forEach { (header, value) ->
            value.assert().describedAs("$release $kind header $header").isEqualTo(expectedHeaders[header])
        }
        val valueBytes = WowJson.mapper.writeValueAsBytes(node.get("value"))
        EnvelopeCodec.isEnvelope(valueBytes).assert().describedAs("$release $kind isEnvelope").isTrue()
        val envelope = EnvelopeCodec.decode(valueBytes)
        envelope.format.assert().describedAs("$release $kind format").isEqualTo(Envelope.FORMAT)
        envelope.kind.assert().describedAs("$release $kind kind").isEqualTo(kind)
        return envelope
    }

    private fun expectedOf(release: String): ExpectedWireSample {
        // Older frozen releases keep their exact baseline (and override any field added in a later minor here).
        require(MINOR_DIR.matches(release)) { "Unexpected release directory: $release" }
        val commandMessage = sampleCommandMessage()
        val committedReceiptMessage = sampleCommittedReceiptMessage()
        val rejectedReceiptMessage = sampleRejectedReceiptMessage()
        val stateEventMessage = sampleStateEventMessage()
        val topics = sampleTopicNames()
        val requiredTopics = when (release) {
            "10.0.0" -> TOPICS_10_0_0
            else -> topics.keys
        }
        return ExpectedWireSample(
            topicNames = topics,
            requiredTopicNames = requiredTopics,
            commandMessage = commandMessage,
            commandHeaders = commandMessage.headers,
            commandWire = sampleCommandWire(),
            scheduledCommandMessage = sampleScheduledCommandMessage(),
            scheduledCommandWire = sampleScheduledCommandWire(),
            committedReceiptMessage = committedReceiptMessage,
            committedReceiptHeaders = committedReceiptMessage.headers,
            committedReceipt = sampleCommittedReceipt(),
            rejectedReceiptMessage = rejectedReceiptMessage,
            rejectedReceiptHeaders = rejectedReceiptMessage.headers,
            rejectedReceipt = sampleRejectedReceipt(),
            stateEventMessage = stateEventMessage,
            stateEventHeaders = stateEventMessage.headers,
            stateEventRecord = sampleStateEventRecord(),
            transport = sampleTransport(),
        )
    }

    private fun resolveObject(root: JsonNode, path: String): JsonNode =
        path.split('.').fold(root) { current, segment ->
            if (segment.endsWith("[0]")) {
                current.get(segment.removeSuffix("[0]")).get(0)
            } else {
                current.get(segment)
            }
        }

    private fun serializedPropertiesOf(type: KClass<*>): List<String> =
        type.declaredMemberProperties
            .filter { it.visibility == KVisibility.PUBLIC }
            .filter { prop ->
                prop.annotations.none { it is JsonIgnore } &&
                    prop.javaGetter?.isAnnotationPresent(JsonIgnore::class.java) != true
            }
            .map { it.name }

    private fun collectStructuralKeys(
        node: JsonNode,
        path: List<Any> = emptyList(),
        label: String = "",
    ): List<KeyTarget> {
        val targets = mutableListOf<KeyTarget>()
        when (node) {
            is ObjectNode -> {
                if (label in FREE_FORM_MAPS) return emptyList()
                node.properties().forEach { (key, child) ->
                    val childLabel = if (label.isEmpty()) key else "$label.$key"
                    if (label.isNotEmpty() && childLabel !in FIXED_OR_NULL_FIELDS) {
                        targets += KeyTarget(path, key, childLabel)
                    }
                    targets += collectStructuralKeys(child, path + key, childLabel)
                }
            }

            is ArrayNode -> {
                for (i in 0 until node.size()) {
                    targets += collectStructuralKeys(node.get(i), path + i, "$label[$i]")
                }
            }

            else -> Unit
        }
        return targets
    }

    private fun renameAt(root: JsonNode, target: KeyTarget) {
        val parent = target.parentPath.fold(root) { current, step ->
            when (step) {
                is String -> current.get(step)
                is Int -> current.get(step)
                else -> error("Unexpected step $step")
            }
        } as ObjectNode
        val value = parent.remove(target.key)
        parent.set("${target.key}_renamed", value)
    }

    private fun versionedDirectories(root: Path): List<Path> = Files.list(root).use { stream ->
        stream.filter { it.isDirectory() && MINOR_DIR.matches(it.name) }
            .sorted(Comparator.comparing { it.name })
            .toList()
    }

    private fun repositoryRoot(): Path =
        Path.of(requireNotNull(System.getProperty(REPO_ROOT)) { "System property $REPO_ROOT is not set." })

    private data class KeyTarget(val parentPath: List<Any>, val key: String, val label: String)

    private data class ExpectedWireSample(
        val topicNames: Map<String, String>,
        val requiredTopicNames: Set<String>,
        val commandMessage: TopicMessage,
        val commandHeaders: Map<String, String>,
        val commandWire: CommandWire,
        val scheduledCommandMessage: TopicMessage,
        val scheduledCommandWire: CommandWire,
        val committedReceiptMessage: TopicMessage,
        val committedReceiptHeaders: Map<String, String>,
        val committedReceipt: CommandReceipt.Committed<Any>,
        val rejectedReceiptMessage: TopicMessage,
        val rejectedReceiptHeaders: Map<String, String>,
        val rejectedReceipt: CommandReceipt.Rejected<Any>,
        val stateEventMessage: TopicMessage,
        val stateEventHeaders: Map<String, String>,
        val stateEventRecord: StateEventRecord,
        val transport: Transport,
    )

    private data class FrozenRelease(
        val version: String,
        val minorDir: String,
        val isPreReleaseOfMinor: Boolean,
    ) {
        companion object {
            private val GRADLE_VERSION = Regex("""^version=(.+)$""", RegexOption.MULTILINE)
            private val SEMVER = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$""")

            fun current(repositoryRoot: Path): FrozenRelease {
                val props = repositoryRoot.resolve("gradle.properties").readText()
                val match = requireNotNull(GRADLE_VERSION.find(props)) {
                    "gradle.properties has no version property."
                }
                return parse(match.groupValues[1].trim())
            }

            fun parse(version: String): FrozenRelease {
                val match = requireNotNull(SEMVER.matchEntire(version)) { "Not a semantic version: $version" }
                val major = match.groupValues[1].toInt()
                val minor = match.groupValues[2].toInt()
                val patch = match.groupValues[3].toInt()
                val prerelease = match.groupValues[4].takeIf { it.isNotEmpty() }
                return FrozenRelease(
                    version = version,
                    minorDir = "$major.$minor.0",
                    isPreReleaseOfMinor = patch == 0 && prerelease != null,
                )
            }
        }
    }

    private companion object {
        const val REPO_ROOT = "wow-test.repository.root"
        const val FILE_NAME = "runtime-wire.json"
        const val MIN_STRUCTURAL_KEYS = 80
        val MINOR_DIR = Regex("""^\d+\.\d+\.0$""")
        val KNOWN_SECTIONS = setOf(
            "topic_names",
            "command_message",
            "scheduled_command_message",
            "committed_receipt_message",
            "rejected_receipt_message",
            "state_event_with_access_message",
            "transport",
        )
        val REQUIRED_ENVELOPE_HEADERS = setOf(EnvelopeHeaders.FORMAT, EnvelopeHeaders.KIND, EnvelopeHeaders.TYPE)
        val REQUIRED_STATE_EVENT_HEADERS = REQUIRED_ENVELOPE_HEADERS + EnvelopeHeaders.PARTITIONS
        val TOPICS_10_0_0 = setOf(
            "commands",
            "receipts",
            "published",
            "prefixed_commands",
            "prefixed_receipts",
            "prefixed_published",
            "intake_subscription",
            "intake_ledger",
            "receipts_subscription",
        )

        /** Free-form map/domain objects whose keys are user data rather than fixed protocol field names. */
        val FREE_FORM_MAPS = setOf(
            "topic_names",
            "command_message.headers",
            "command_message.value.payload.body",
            "command_message.value.payload.headers",
            "command_message.value.payload.caller.attributes",
            "command_message.value.transport.trace",
            "scheduled_command_message.headers",
            "scheduled_command_message.value.payload.body",
            "scheduled_command_message.value.payload.headers",
            "committed_receipt_message.headers",
            "committed_receipt_message.value.payload.headers",
            "committed_receipt_message.value.payload.result.results",
            "committed_receipt_message.value.transport.trace",
            "rejected_receipt_message.headers",
            "rejected_receipt_message.value.payload.headers",
            "rejected_receipt_message.value.payload.error.extensions",
            "state_event_with_access_message.headers",
            "state_event_with_access_message.value.payload.headers",
            "state_event_with_access_message.value.payload.events[0].body",
            "state_event_with_access_message.value.payload.state.state",
            "state_event_with_access_message.value.payload.access",
            "state_event_with_access_message.value.transport.trace",
            "transport.trace",
        )

        /**
         * Truly fixed defaults or mutually exclusive nulls that Jackson silently populates to the exact same value
         * when absent: `format` defaults to `1` on `CommandResult` / `Envelope`, `error` is always `null` on a
         * `SUCCEEDED` `CommandResult` (`ErrorInfo` is covered under `rejected_receipt_message`), and `transport` is
         * `null` on `rejected_receipt_message` (covered on the other three messages and `transport`). A caller's command
         * has no `sourceAppendId`, which `scheduled_command_message` covers, and a timer's none of what only a caller's
         * or a saga's has, which `command_message` covers.
         */
        val FIXED_OR_NULL_FIELDS = setOf(
            "command_message.value.payload.caller.scope.ownerId",
            "command_message.value.payload.sourceAppendId",
            "scheduled_command_message.value.transport",
            "scheduled_command_message.value.payload.expectedVersion",
            "scheduled_command_message.value.payload.replyTo",
            "scheduled_command_message.value.payload.caller",
            "scheduled_command_message.value.payload.target",
            "scheduled_command_message.value.payload.relayed",
            "scheduled_command_message.value.payload.assigned",
            // Defaults to true for older writers and must be true when roles are present; false round-trip is pinned in ClusterCodecTest.
            "command_message.value.payload.caller.rolesKnown",
            "committed_receipt_message.value.payload.result.format",
            "committed_receipt_message.value.payload.result.error",
            "committed_receipt_message.value.payload.result.hop.subscription",
            "rejected_receipt_message.value.transport",
            // Computed / in-memory-only properties not serialized on the wire.
            "command_message.value.payload.ref.isAssigned",
            "command_message.value.transport.wait.nextHandled",
            "state_event_with_access_message.value.payload.id",
            "state_event_with_access_message.value.payload.transport",
            "state_event_with_access_message.value.payload.writtenAt",
            "state_event_with_access_message.value.payload.events[0].bodyText",
            "state_event_with_access_message.value.payload.state.stateText",
        )

        val WIRE_SECTIONS: List<Pair<String, KClass<*>>> = listOf(
            "command_message.value" to Envelope::class,
            "command_message.value.payload" to CommandWire::class,
            "command_message.value.payload.ref" to AggregateRef::class,
            "command_message.value.payload.ref.type" to AggregateType::class,
            "command_message.value.payload.scope" to Scope::class,
            "command_message.value.payload.causation" to Causation::class,
            "command_message.value.payload.operator" to Operator::class,
            "command_message.value.payload.replyTo" to ReplyTo::class,
            "command_message.value.payload.caller" to CallerWire::class,
            "command_message.value.payload.target" to TargetScope::class,
            "command_message.value.transport" to Transport::class,
            "command_message.value.transport.wait" to WaitContext::class,
            "command_message.value.transport.wait.origin" to Origin::class,
            "command_message.value.transport.wait.remaining[0]" to Hop::class,
            "committed_receipt_message.value.payload" to CommandReceipt.Committed::class,
            "committed_receipt_message.value.payload.result" to CommandResult::class,
            "committed_receipt_message.value.payload.result.function" to FunctionInfo::class,
            "committed_receipt_message.value.payload.result.transformedFrom" to TransformedFrom::class,
            "committed_receipt_message.value.payload.executionId" to ExecutionId::class,
            "rejected_receipt_message.value.payload" to CommandReceipt.Rejected::class,
            "rejected_receipt_message.value.payload.error" to ErrorInfo::class,
            "rejected_receipt_message.value.payload.error.violations[0]" to Violation::class,
            "state_event_with_access_message.value.payload" to StateEventRecord::class,
            "state_event_with_access_message.value.payload.events[0]" to StateEventPayload::class,
            "state_event_with_access_message.value.payload.state" to PublishedState::class,
        )
    }
}

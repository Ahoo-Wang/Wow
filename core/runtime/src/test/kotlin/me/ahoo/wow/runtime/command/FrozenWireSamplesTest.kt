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
import me.ahoo.wow.api.subscribe.CommandReceipt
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
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleStateEventMessage
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleStateEventRecord
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleTopicNames
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleTransport
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Versioned wire-sample regression guard (#10425):
 * - Keeps one directory per minor release under `src/test/resources/frozen/<x.Y.0>/runtime-wire.json`.
 * - While `gradle.properties`'s `version` is a pre-release of `x.Y.0`, verifies the current output equals that
 *   directory's sample (and `-Dwow-test.snapshot.update=true` rewrites only this directory). Once `x.Y.0` ships, the
 *   directory stays frozen without rewriting or byte-comparing it.
 * - Reads every `frozen/<x.Y.0>/runtime-wire.json` directory through [EnvelopeCodec], [CommandMessages], and
 *   [TransportCodec], comparing every decoded value against the values it was written from so a field renamed on both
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
        val directories = versionedDirectories(GOLDEN_DIR)
        directories.map { it.name }.assert().contains(release.minorDir)
        directories.forEach { directory ->
            val file = directory.resolve(FILE_NAME)
            file.exists().assert().describedAs("Missing $file").isTrue()
            verifyStoredSample(WowJson.mapper.readTree(file.readText()), directory.name)
        }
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

        // From 10.0.0 on (and patches like 10.0.1), presence is checked but output need not match byte-for-byte.
        verifyCurrentSample(root, FrozenRelease.parse("10.0.0"), "extended-output\n", update = false)
        verifyCurrentSample(root, FrozenRelease.parse("10.0.1"), "extended-output\n", update = false)
        assertThrows<AssertionError> {
            verifyCurrentSample(root, FrozenRelease.parse("10.0.0"), "extended-output\n", update = true)
        }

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
    fun `reader fails when a stored wire field is renamed or dropped`() {
        val sampleText = GOLDEN_DIR.resolve("10.0.0/$FILE_NAME").readText()
        // Renaming a nullable field reads as null without a decode error; the equality check must fail.
        listOf(
            "command_message" to "causation",
            "committed_receipt_message" to "operator",
            "rejected_receipt_message" to "operator",
            "state_event_with_access_message" to "causation",
        ).forEach { (section, field) ->
            val mutated = WowJson.mapper.readTree(sampleText) as ObjectNode
            val payload = mutated.get(section).get("value").get("payload") as ObjectNode
            val value = payload.remove(field)
            payload.set("${field}_renamed", value)
            assertThrows<AssertionError> {
                verifyStoredSample(mutated, "mutated:$section.$field")
            }
        }
        // Renaming waitId inside transport fails TransportCodec.decode.
        val mutatedTransport = WowJson.mapper.readTree(sampleText) as ObjectNode
        val waitNode = mutatedTransport.get("transport").get("wait") as ObjectNode
        val waitId = waitNode.remove("waitId")
        waitNode.set("wait_id_renamed", waitId)
        assertThrows<Exception> {
            verifyStoredSample(mutatedTransport, "mutated:transport")
        }
    }

    private fun verifyCurrentSample(root: Path, release: FrozenRelease, actual: String, update: Boolean) {
        val file = root.resolve(release.minorDir).resolve(FILE_NAME)
        if (update) {
            if (!release.isPreReleaseOfMinor && file.exists()) {
                throw AssertionError(
                    "Refusing to rewrite frozen sample $file after release ${release.minorDir} " +
                        "(current version ${release.version}).",
                )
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

    private fun verifyStoredSample(root: JsonNode, release: String) {
        verifyTopicNames(root.get("topic_names"), release)
        verifyCommandMessage(root.get("command_message"), release)
        verifyCommittedReceiptMessage(root.get("committed_receipt_message"), release)
        verifyRejectedReceiptMessage(root.get("rejected_receipt_message"), release)
        verifyStateEventMessage(root.get("state_event_with_access_message"), release)
        verifyTransport(root.get("transport"), release)
    }

    private fun verifyTopicNames(node: JsonNode, release: String) {
        val actual = node.properties().associate { (key, value) -> key to value.stringValue() }
        actual.assert().describedAs("$release topic_names").isEqualTo(sampleTopicNames())
    }

    private fun verifyCommandMessage(node: JsonNode, release: String) {
        val expected = sampleCommandMessage()
        val envelope = decodeMessage(node, expected, EnvelopeKind.COMMAND, release)
        envelope.id.assert().describedAs("$release command id").isEqualTo("c-3")
        envelope.type.assert().describedAs("$release command type").isEqualTo("bank.account.Withdraw")
        envelope.transport.assert().describedAs("$release command transport")
            .isEqualTo(Transport(wait = WAIT, trace = mapOf("traceparent" to "00-cmd-01")))
        CommandMessages.commandOf(envelope).assert().describedAs("$release command wire").isEqualTo(sampleCommandWire())
    }

    private fun verifyCommittedReceiptMessage(node: JsonNode, release: String) {
        val expected = sampleCommittedReceiptMessage()
        val envelope = decodeMessage(node, expected, EnvelopeKind.COMMAND_RECEIPT, release)
        envelope.id.assert().describedAs("$release committed receipt id").isEqualTo("c-3")
        envelope.type.assert().describedAs("$release committed receipt type").isEqualTo("bank.account.Withdraw")
        envelope.transport.assert().describedAs("$release committed receipt transport")
            .isEqualTo(Transport(wait = WAIT, trace = mapOf("traceparent" to "00-rcpt-01")))
        val viaDispatch = CommandMessages.receiptOf(envelope)
        viaDispatch.assert().describedAs("$release receiptOf(committed)")
            .isInstanceOf(CommandReceipt.Committed::class.java)
        viaDispatch.assert().describedAs("$release committed receipt").isEqualTo(sampleCommittedReceipt())
        CommandMessages.committedOf(envelope).assert().describedAs("$release committedOf")
            .isEqualTo(sampleCommittedReceipt())
    }

    private fun verifyRejectedReceiptMessage(node: JsonNode, release: String) {
        val expected = sampleRejectedReceiptMessage()
        val envelope = decodeMessage(node, expected, EnvelopeKind.COMMAND_RECEIPT, release)
        envelope.id.assert().describedAs("$release rejected receipt id").isEqualTo("c-4")
        envelope.type.assert().describedAs("$release rejected receipt type").isEqualTo("bank.account.Withdraw")
        envelope.transport.assert().describedAs("$release rejected receipt transport").isNull()
        val viaDispatch = CommandMessages.receiptOf(envelope)
        viaDispatch.assert().describedAs("$release receiptOf(rejected)")
            .isInstanceOf(CommandReceipt.Rejected::class.java)
        viaDispatch.assert().describedAs("$release rejected receipt").isEqualTo(sampleRejectedReceipt())
        CommandMessages.rejectedOf(envelope).assert().describedAs("$release rejectedOf")
            .isEqualTo(sampleRejectedReceipt())
    }

    private fun verifyStateEventMessage(node: JsonNode, release: String) {
        val expected = sampleStateEventMessage()
        val envelope = decodeMessage(node, expected, EnvelopeKind.STATE_EVENT, release)
        envelope.id.assert().describedAs("$release state-event id").isEqualTo("bank.account/t1/alice@4")
        envelope.type.assert().describedAs("$release state-event type").isEqualTo("bank.account")
        envelope.transport.assert().describedAs("$release state-event transport")
            .isEqualTo(Transport(wait = WAIT, trace = mapOf("traceparent" to "00-se-01")))
        EnvelopeCodec.stateEventOf(envelope).assert().describedAs("$release state-event record")
            .isEqualTo(sampleStateEventRecord())
    }

    private fun verifyTransport(node: JsonNode, release: String) {
        val bytes = WowJson.mapper.writeValueAsBytes(node)
        TransportCodec.decode(bytes).assert().describedAs("$release transport").isEqualTo(sampleTransport())
    }

    private fun decodeMessage(
        node: JsonNode,
        expected: TopicMessage,
        kind: EnvelopeKind,
        release: String,
    ): Envelope {
        node.get("key").stringValue().assert().describedAs("$release $kind key").isEqualTo(expected.key)
        val partition = node.get("partition").takeIf { !it.isNull }?.intValue()
        partition.assert().describedAs("$release $kind partition").isEqualTo(expected.partition)
        val headers = node.get("headers").properties().associate { (key, value) -> key to value.stringValue() }
        EnvelopeCodec.hasEnvelopeHeader(headers).assert().describedAs("$release $kind envelope headers").isTrue()
        EnvelopeCodec.checkHeaders(headers, kind)
        headers.assert().describedAs("$release $kind headers").isEqualTo(expected.headers)
        val valueBytes = WowJson.mapper.writeValueAsBytes(node.get("value"))
        EnvelopeCodec.isEnvelope(valueBytes).assert().describedAs("$release $kind isEnvelope").isTrue()
        val envelope = EnvelopeCodec.decode(valueBytes)
        envelope.format.assert().describedAs("$release $kind format").isEqualTo(Envelope.FORMAT)
        envelope.kind.assert().describedAs("$release $kind kind").isEqualTo(kind)
        return envelope
    }

    private fun versionedDirectories(root: Path): List<Path> = Files.list(root).use { stream ->
        stream.filter { it.isDirectory() && MINOR_DIR.matches(it.name) }
            .sorted(Comparator.comparing { it.name })
            .toList()
    }

    private fun repositoryRoot(): Path =
        Path.of(requireNotNull(System.getProperty(REPO_ROOT)) { "System property $REPO_ROOT is not set." })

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
        val MINOR_DIR = Regex("""^\d+\.\d+\.0$""")
    }
}

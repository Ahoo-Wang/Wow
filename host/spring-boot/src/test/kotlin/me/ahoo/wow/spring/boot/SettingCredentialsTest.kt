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

package me.ahoo.wow.spring.boot

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

/**
 * A start refused for a `wow.*` setting that can hold a credential (#7640): the log names the key, and never the
 * credential, whichever check refuses it: Spring Boot's binding, the setting's owner, or a provider's.
 */
@ExtendWith(OutputCaptureExtension::class)
class SettingCredentialsTest {
    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("refusals")
    fun `a refused start should name the setting and not its credential`(
        key: String,
        value: String,
        analysis: List<String>,
        output: CapturedOutput,
    ) {
        // Spring Boot logs the analysis' cause at DEBUG: that line holds no credential either.
        // A peer the public URL's row needs a URL of; each row's own setting comes after, and wins.
        assertThrows<Exception> { startHost(PEER to "http://127.0.0.1:1", key to value, DEBUG to "debug") }
        // The whole capture, standard error included: what prints the exception, if anything does, prints there.
        if (FAILED in analysis) {
            // The DEBUG line of the analysis' cause was printed, and holds no credential either.
            output.all.assert().contains("Application failed to start due to an exception")
        }
        output.all.assert().contains(*analysis.toTypedArray())
            .doesNotContain(SECRET)
    }

    @Test
    fun `a refused internal host beside a configured node address should not print its credential`(
        output: CapturedOutput,
    ) {
        assertThrows<Exception> {
            startHost(
                "wow.node.address" to "127.0.0.1:9191",
                "wow.internal.host" to "admin:$SECRET@node",
                DEBUG to "debug",
            )
        }
        output.all.assert()
            .contains(FAILED, "Property: wow.internal.host", "wow.internal.host $HIDDEN")
            .doesNotContain(SECRET)
    }

    @Test
    fun `a failed conversion of a duration key should hide its raw text at ERROR and DEBUG`(
        output: CapturedOutput,
    ) {
        assertThrows<Exception> {
            startHost("wow.peer.connect-timeout" to UNPARSED, DEBUG to "debug")
        }
        output.all.assert().contains(
            FAILED,
            "Application failed to start due to an exception",
            "Failed to bind properties under 'wow.peer.connect-timeout' to java.time.Duration",
            "Property: wow.peer.connect-timeout",
            "Origin: ",
            "failed to convert java.lang.String to java.time.Duration (caused by java.lang.IllegalArgumentException)",
            "the value is not shown",
        ).doesNotContain("Value:", SECRET)
    }

    /**
     * A provider option value that fails to parse during startup hides its raw text at ERROR and DEBUG (#8723).
     */
    @Test
    fun `a failed parse of a provider option should hide its raw text at ERROR and DEBUG`(
        output: CapturedOutput,
    ) {
        assertThrows<Exception> {
            startHost(
                "wow.transport" to "none",
                "wow.kafka.command-intake.enabled" to "mongodb://admin:$SECRET@db:27017",
                DEBUG to "debug",
            )
        }
        output.all.assert().contains(
            FAILED,
            "Application failed to start due to an exception",
            "Property: wow.kafka.command-intake.enabled",
            "Boolean",
            "the value is not shown",
        ).doesNotContain("Value:", SECRET)
    }

    companion object {
        private const val SECRET = "s3cret"
        private const val PEER = "wow.peers.ordering.url"
        private const val DEBUG = "logging.level.org.springframework.boot.diagnostics"
        private const val HIDDEN = "(not shown, as it may hold a credential)"
        private const val FAILED = "APPLICATION FAILED TO START"
        private const val UNPARSED = "http://admin:$SECRET@[bad/"

        private fun bound(key: String): Arguments = Arguments.of(
            key,
            UNPARSED,
            listOf(
                FAILED,
                "Failed to bind properties under '$key' to java.net.URI",
                "Property: $key",
                "Origin: ",
                "failed to convert java.lang.String to java.net.URI (caused by java.lang.IllegalArgumentException)",
                "the value is not shown",
            ),
        )

        @JvmStatic
        fun refusals(): List<Arguments> = listOf(
            bound("wow.peers.ordering.url"),
            bound("wow.peers.ordering.public-url"),
            bound("wow.ops.webhook.url"),
            Arguments.of(
                "wow.ops.webhook.url",
                "ftp://admin:$SECRET@hooks.example.com",
                // WebhookNotifier knows no key: the host names the group whose settings opened it.
                listOf(FAILED, "Property: wow.ops.webhook\n", "A webhook is an http or https URL; it is not shown"),
            ),
            Arguments.of(
                "wow.peers.ordering.url",
                "ftp://admin:$SECRET@ordering:9090",
                listOf("The internal URL of context ordering (wow.peers.ordering.url) is not an http or https URL"),
            ),
            Arguments.of(
                "wow.peers.ordering.public-url",
                "ftp://admin:$SECRET@ordering:9090",
                listOf("The public URL of context ordering (wow.peers.ordering.public-url) is not an http or https"),
            ),
            Arguments.of(
                "wow.node.address",
                "node:9191/?token=$SECRET",
                listOf(FAILED, "Property: wow.node.address", "wow.node.address $HIDDEN"),
            ),
            Arguments.of(
                "wow.internal.host",
                "admin:$SECRET@node",
                listOf(FAILED, "Property: wow.internal.host", "wow.internal.host $HIDDEN"),
            ),
            Arguments.of(
                "wow.node.address",
                "admin:$SECRET@node:9191",
                listOf(FAILED, "Property: wow.node.address", "wow.node.address $HIDDEN"),
            ),
            Arguments.of(
                "wow.node.address",
                "admin:p@$SECRET@node:9191",
                listOf(FAILED, "Property: wow.node.address", "wow.node.address $HIDDEN"),
            ),
            Arguments.of(
                "wow.peer.forwarded-headers[2]",
                SECRET,
                listOf(FAILED, "Property: wow.peer.forwarded-headers[2]", "were left unbound"),
            ),
        )
    }
}

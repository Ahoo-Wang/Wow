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
        assertThrows<Exception> { startHost(key to value) }
        output.out.assert().contains(*analysis.toTypedArray())
            .doesNotContain(SECRET)
    }

    /** Another prefix is Spring Boot's to report, its value included, as before. */
    @Test
    fun `a setting under another prefix should be reported by Spring Boot's analysis, with its value`(
        output: CapturedOutput,
    ) {
        assertThrows<Exception> { startHost(WEB_TYPE to UNPARSED) }
        output.out.assert().contains("Property: $WEB_TYPE", "Value: \"$UNPARSED\"")
    }

    @Test
    fun `a wow setting of a type that holds no credential should show its value and the reason`(
        output: CapturedOutput,
    ) {
        assertThrows<Exception> { startHost("wow.peer.connect-timeout" to "soon") }
        output.out.assert().contains(
            "Property: wow.peer.connect-timeout",
            "Value: \"soon\"",
            "'soon' is not a valid duration",
        ).doesNotContain("the value is not shown")
    }

    companion object {
        private const val SECRET = "s3cret"
        private const val FAILED = "APPLICATION FAILED TO START"
        private const val WEB_TYPE = "spring.main.web-application-type"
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
                listOf(FAILED, "Property: wow.ops.webhook", "A webhook is an http or https URL; it is not shown"),
            ),
            Arguments.of(
                "wow.peers.ordering.url",
                "ftp://admin:$SECRET@ordering:9090",
                listOf("The URL of context ordering is http or https; it is not shown"),
            ),
            Arguments.of(
                "wow.node.address",
                "admin:$SECRET@node:9191",
                listOf(FAILED, "Property: wow.node.address", "wow.node.address (not shown, as it holds user info)"),
            ),
            Arguments.of(
                "wow.peer.forwarded-headers[2]",
                SECRET,
                listOf(FAILED, "Property: wow.peer.forwarded-headers[2]", "were left unbound"),
            ),
        )
    }
}

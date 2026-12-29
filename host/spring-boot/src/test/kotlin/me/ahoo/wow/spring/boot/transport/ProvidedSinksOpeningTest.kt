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

package me.ahoo.wow.spring.boot.transport

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.mock.env.MockEnvironment

/** The Sinks the providers open at startup: one failing to open closes those opened before it, as the stores do. */
class ProvidedSinksOpeningTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("openings")
    fun `a Sink failing to open should close the Sinks opened before it, in reverse`(
        case: String,
        failing: String?,
        closeFailing: String?,
        closed: List<String>,
    ) {
        val record = mutableListOf<String>()
        val providers = listOf("a", "b", "c").associateWith { type ->
            RecordingProvider(type, type == failing, type == closeFailing, record)
        }
        val opening = runCatching { open(PortProviders(emptyMap(), providers)) }
        if (failing == null) {
            opening.getOrThrow().sinks.size.assert().isEqualTo(providers.size)
        } else {
            // The provider's own failure, as it was thrown, a failure to close suppressed by it.
            val failure = opening.exceptionOrNull()!!
            failure.assert().isInstanceOf(IllegalStateException::class.java)
            failure.message.assert().isEqualTo("$failing cannot open")
            val closeFailures = listOfNotNull(closeFailing?.let { "$it cannot close" })
            failure.suppressed.map { it.message }.assert().isEqualTo(closeFailures)
        }
        // Each closed exactly once.
        record.filter { it.startsWith("close:") }.assert().describedAs(case).isEqualTo(closed.map { "close:$it" })
    }

    /**
     * At shutdown [ProvidedSinks.close] closes the opened Sinks in reverse order of opening, tries every one even when
     * another fails, throws the first failure and suppresses the later ones on it (#8039).
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("closings")
    fun `closing opened Sinks should close them in reverse order and throw the first failure`(
        case: String,
        closeFailing: Set<String>,
        expectedFailure: String?,
        expectedSuppressed: List<String>,
    ) {
        val record = mutableListOf<String>()
        val providers = listOf("a", "b", "c").associateWith { type ->
            RecordingProvider(type, fails = false, closeFails = type in closeFailing, record)
        }
        val opened = open(PortProviders(emptyMap(), providers))
        record.assert().isEqualTo(listOf("open:a", "open:b", "open:c"))
        val closing = runCatching { opened.close() }
        if (expectedFailure == null) {
            closing.getOrThrow()
        } else {
            val failure = closing.exceptionOrNull()!!
            failure.assert().isInstanceOf(IllegalStateException::class.java)
            failure.message.assert().isEqualTo(expectedFailure)
            failure.suppressed.map { it.message }.assert().describedAs(case).isEqualTo(expectedSuppressed)
        }
        record.filter { it.startsWith("close:") }.assert().describedAs(case)
            .isEqualTo(listOf("close:c", "close:b", "close:a"))
    }

    @Test
    fun `closing with no opened Sinks should succeed`() {
        open(PortProviders(emptyMap(), emptyMap())).close()
    }

    private fun open(providers: PortProviders): ProvidedSinks {
        val beanFactory = DefaultListableBeanFactory()
        return SinkAutoConfiguration().wowProvidedSinks(
            providers,
            MockEnvironment(),
            beanFactory,
            Manifest(),
            beanFactory.getBeanProvider(WowProperties::class.java),
            beanFactory.getBeanProvider(HostBackends::class.java),
            beanFactory.getBeanProvider(Observer::class.java),
            beanFactory.getBeanProvider(StartChecks::class.java),
        )
    }

    /**
     * A Sink provider of [type], always configured, that records its opening and its close; [fails] to open, and its
     * Sinks [closeFails] to close, once recorded.
     */
    private class RecordingProvider(
        override val type: String,
        private val fails: Boolean,
        private val closeFails: Boolean,
        private val record: MutableList<String>,
    ) : SinkProvider {
        override fun available(config: SinkConfig): Boolean = true

        override fun open(config: SinkConfig): StreamSinks {
            check(!fails) { "$type cannot open" }
            record += "open:$type"
            return object : StreamSinks {
                override val processor: String = "$type-sink"

                override fun sinkOf(context: String, aggregate: String): Sink = throw UnsupportedOperationException()

                override fun close() {
                    record += "close:$type"
                    check(!closeFails) { "$type cannot close" }
                }
            }
        }
    }

    companion object {
        @JvmStatic
        fun closings(): List<Arguments> = listOf(
            Arguments.of("all close cleanly: reversed order", emptySet<String>(), null, emptyList<String>()),
            Arguments.of(
                "middle fails: all closed in reverse, failure thrown",
                setOf("b"),
                "b cannot close",
                emptyList<String>(),
            ),
            Arguments.of(
                "last-opened and first-opened fail: all closed in reverse, first thrown and second suppressed",
                setOf("c", "a"),
                "c cannot close",
                listOf("a cannot close"),
            ),
        )

        @JvmStatic
        fun openings(): List<Arguments> = listOf(
            Arguments.of("all open: none closed", null, null, emptyList<String>()),
            Arguments.of("the second fails: the first closed", "b", null, listOf("a")),
            Arguments.of("the second fails, the first cannot close: the open's failure thrown", "b", "a", listOf("a")),
            Arguments.of("the third fails: the two before closed, the last opened first", "c", null, listOf("b", "a")),
            Arguments.of("the third fails, the second cannot close: the first closed", "c", "b", listOf("b", "a")),
            Arguments.of("the first fails: nothing opened, nothing closed", "a", null, emptyList<String>()),
        )
    }
}

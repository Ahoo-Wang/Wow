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

package me.ahoo.wow.spi.observation

import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class CompositeObserverTransitiveFatalTest {
    private val event = ObservedEvent.SignalDropped("node-1", ObservedEvent.SignalDropped.Reason.FAILED)

    @Test
    fun `nested and suppressed fatal errors escape CompositeObserver while CancellationException with fatal cause does not`() {
        val wrapped = CompositeObserver(
            listOf(
                object : Observer {
                    override fun observed(event: ObservedEvent) {
                        throw IllegalStateException("wrapped", OutOfMemoryError("nested-oom"))
                    }
                },
            ),
        )
        assertThrows<OutOfMemoryError> { wrapped.observed(event) }
            .message.assert().isEqualTo("nested-oom")

        val suppressed = CompositeObserver(
            listOf(
                object : Observer {
                    override fun observed(event: ObservedEvent) {
                        throw IllegalStateException("outer").apply {
                            addSuppressed(OutOfMemoryError("suppressed-oom"))
                        }
                    }
                },
            ),
        )
        assertThrows<OutOfMemoryError> { suppressed.observed(event) }
            .message.assert().isEqualTo("suppressed-oom")

        val cancelledWithFatalCause = CompositeObserver(
            listOf(
                object : Observer {
                    override fun observed(event: ObservedEvent) {
                        throw CancellationException("parent-cancelled").apply {
                            initCause(OutOfMemoryError("parent-oom"))
                        }
                    }
                },
            ),
        )
        // CancellationException's non-cancellation cause is not escalated as fatal.
        cancelledWithFatalCause.observed(event)
    }

    @Test
    fun `a fatal error in what an observer throws as a stage starts, goes on or ends escapes`() {
        val fatal = OutOfMemoryError("nested-oom")
        val throwing = CompositeObserver(listOf(Staged { throw IllegalStateException("wrapped", fatal) }))
        assertThrows<OutOfMemoryError> { throwing.resuming(emptyMap()) }.assert().isSameAs(fatal)
        assertThrows<OutOfMemoryError> { throwing.admitting("shop", "cart", "Open", emptyMap()) }
            .assert().isSameAs(fatal)

        var failure: Throwable? = null
        val observation = CompositeObserver(listOf(Staged { failure?.let { throw it } }))
            .admitting("shop", "cart", "Open", emptyMap())
        failure = IllegalStateException("outer").apply { addSuppressed(fatal) }
        assertThrows<OutOfMemoryError> { observation.failed(IllegalStateException("The work's.")) }
            .assert().isSameAs(fatal)
        assertThrows<OutOfMemoryError> { observation.end() }.assert().isSameAs(fatal)
    }

    @Test
    fun `an error short of fatal in what an observer throws fails nothing, and the others are told`() {
        listOf(
            StackOverflowError("direct"),
            IllegalStateException("wrapped", StackOverflowError("nested")),
            IllegalStateException("outer").apply { addSuppressed(NotImplementedError("suppressed")) },
        ).forEach { failure ->
            val told = mutableListOf<ObservedEvent>()
            val others = object : Observer {
                override fun observed(event: ObservedEvent) {
                    told += event
                }
            }
            CompositeObserver(listOf(Staged { throw failure }, others)).observed(event)
            told.assert().describedAs("$failure").containsExactly(event)
        }
    }

    /** An observer that runs [told] whatever it is told, its observations' stages included. */
    private class Staged(private val told: () -> Unit) : Observer {
        override fun observed(event: ObservedEvent) = told()

        override fun resuming(trace: Map<String, String>): CoroutineContext {
            told()
            return EmptyCoroutineContext
        }

        override fun admitting(
            context: String,
            aggregate: String,
            command: String,
            trace: Map<String, String>,
        ): Observation {
            told()
            return object : Observation {
                override fun failed(error: Throwable) = told()

                override fun end() = told()
            }
        }
    }
}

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

package me.ahoo.wow.observability

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean

class TracingTopicProducerTest {
    private val telemetry = Telemetry()
    private val message = TopicMessage.of("o-1", "{}".toByteArray(), 0)

    @Test
    fun `send records a producer span with ok outcome when delegate succeeds`(): Unit = runBlocking {
        val delegate = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) = Unit
        }
        val producer = TracingTopicProducer(delegate, telemetry.sdk, "kafka")
        producer.send("orders", listOf(message, message))

        val span = telemetry.single("send orders")
        span.kind.assert().isEqualTo(SpanKind.PRODUCER)
        span.status.statusCode.assert().isEqualTo(StatusCode.UNSET)
        span.attr(WowAttributes.MESSAGING_SYSTEM).assert().isEqualTo("kafka")
        span.attr(WowAttributes.MESSAGING_DESTINATION).assert().isEqualTo("orders")
        span.attr(WowAttributes.MESSAGING_OPERATION_NAME).assert().isEqualTo("send")
        span.attr(WowAttributes.MESSAGING_OPERATION).assert().isEqualTo("send")
        span.attributes.get(AttributeKey.longKey(WowAttributes.MESSAGING_BATCH_COUNT)).assert().isEqualTo(2L)
        span.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.OK.value)
        span.attr(WowAttributes.ERROR_TYPE).assert().isNull()
    }

    @Test
    fun `send marks span as error when delegate throws an Error (#9317)`(): Unit = runBlocking {
        val broken = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>): Unit =
                throw AssertionError("fatal broker error")
        }
        val producer = TracingTopicProducer(broken, telemetry.sdk, "kafka")
        val thrown = assertThrows<AssertionError> {
            producer.send("orders", listOf(message))
        }
        thrown.message.assert().isEqualTo("fatal broker error")

        val span = telemetry.single("send orders")
        span.status.statusCode.assert().isEqualTo(StatusCode.ERROR)
        span.status.description.assert().isEqualTo(AssertionError::class.java.name)
        span.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.ERROR.value)
        span.attr(WowAttributes.ERROR_TYPE).assert().isEqualTo(AssertionError::class.java.name)
    }

    @Test
    fun `send marks span as error when delegate throws an Exception`(): Unit = runBlocking {
        val broken = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>): Unit =
                throw IllegalStateException("broker unavailable")
        }
        val producer = TracingTopicProducer(broken, telemetry.sdk, "kafka")
        assertThrows<IllegalStateException> {
            producer.send("orders", listOf(message))
        }

        val span = telemetry.single("send orders")
        span.status.statusCode.assert().isEqualTo(StatusCode.ERROR)
        span.status.description.assert().isEqualTo(IllegalStateException::class.java.name)
        span.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.ERROR.value)
        span.attr(WowAttributes.ERROR_TYPE).assert().isEqualTo(IllegalStateException::class.java.name)
    }

    @Test
    fun `send marks span as cancelled without error status when delegate throws CancellationException`(): Unit =
        runBlocking {
            val cancelling = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>): Unit =
                    throw CancellationException("caller left")
            }
            val producer = TracingTopicProducer(cancelling, telemetry.sdk, "kafka")
            assertThrows<CancellationException> {
                producer.send("orders", listOf(message))
            }

            val span = telemetry.single("send orders")
            span.status.statusCode.assert().isEqualTo(StatusCode.UNSET)
            span.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.CANCELLED.value)
            span.attr(WowAttributes.ERROR_TYPE).assert().isNull()
        }

    @Test
    fun `close closes an AutoCloseable delegate and ignores a plain TopicProducer`() {
        val closed = AtomicBoolean(false)
        val closeable = object : TopicProducer, AutoCloseable {
            override suspend fun send(topic: String, messages: List<TopicMessage>) = Unit

            override fun close() {
                closed.set(true)
            }
        }
        TracingTopicProducer(closeable, telemetry.sdk).close()
        closed.get().assert().isTrue()

        val plain = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) = Unit
        }
        TracingTopicProducer(plain, telemetry.sdk).close()
    }
}

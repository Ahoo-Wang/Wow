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

package me.ahoo.wow.http.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

/**
 * The internal port's clients dial nothing but a host and a port (#7788, #7856): a signal whose origin does not
 * resolve or resolves to anything other than `host:port` is dropped unsent, counted, and logged at WARN on the first
 * drop and every [HttpSignalSender.WARN_EVERY]th with the wait, node and service, never repeating an invalid address.
 */
class UnaddressedOriginTest {
    private val received = CopyOnWriteArrayList<WaitSignal>()
    private val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
    private val server = InternalServer(internalRoutes(refusing, { received += it }))
    private val observed = CopyOnWriteArrayList<ObservedEvent>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }
    private val logger = LoggerFactory.getLogger(HttpSignalSender::class.java) as Logger
    private val level: Level? = logger.level.also { logger.level = Level.DEBUG }
    private val loggedEvents = CopyOnWriteArrayList<ILoggingEvent>()
    private val logged = object : AppenderBase<ILoggingEvent>() {
        override fun append(eventObject: ILoggingEvent) {
            loggedEvents += eventObject
        }
    }.apply { start() }.also { logger.addAppender(it) }

    @AfterEach
    fun close() {
        logger.detachAppender(logged)
        logged.stop()
        logger.level = level
        server.close()
    }

    @Test
    fun `signals whose resolved origin address has a path after the port should be dropped unsent, with one WARN`(): Unit =
        runBlocking {
            val sender = HttpSignalSender(
                observer = observer,
                origins = OriginResolver { "user:secret@${server.address}/x?" },
            )
            try {
                val origin = Origin("basket-service", "basket-1")
                val signals = (1..3).map { WaitSignal(waitId = "w-1", result = committed("c-$it")) }

                sender.sendAll(origin, signals, deadline())
                eventually { sender.dropped == 3L && loggedEvents.any { it.level == Level.WARN } }
                delay(100.milliseconds)

                server.versions.assert().isEmpty()
                received.assert().isEmpty()
                observed.filterIsInstance<ObservedEvent.SignalDropped>().map { it.origin to it.reason }.assert()
                    .containsOnly("basket-1" to ObservedEvent.SignalDropped.Reason.FAILED).hasSize(3)
                val warnings = loggedEvents.filter { it.level == Level.WARN }.map { it.formattedMessage }
                warnings.assert().hasSize(1)
                warnings.single().assert().contains("wait w-1", "node basket-1", "service basket-service")
                    .doesNotContain("secret", server.address)

                // As every drop is logged: at WARN for the sender's first and every WARN_EVERY-th, at DEBUG between.
                sender.sendAll(origin, signals, deadline())
                eventually { sender.dropped == 6L }
                loggedEvents.count { it.level == Level.WARN }.assert().isEqualTo(1)
                repeat(32) { sender.sendAll(origin, signals, deadline()) }
                eventually { sender.dropped == 102L && loggedEvents.count { it.level == Level.WARN } >= 2 }
                loggedEvents.count { it.level == Level.WARN }.assert().isEqualTo(2)
            } finally {
                sender.close()
            }
        }

    @Test
    fun `signals whose origin cannot be resolved should be dropped cleanly without stalling`(): Unit = runBlocking {
        val sender = HttpSignalSender(observer = observer, origins = OriginResolver.NONE)
        try {
            val origin = Origin("basket-service", "gone-node")
            sender.send(origin, WaitSignal(waitId = "w-gone", result = committed("c-1")), deadline())
            eventually { sender.dropped == 1L }
            observed.filterIsInstance<ObservedEvent.SignalDropped>().map { it.origin to it.reason }.assert()
                .containsExactly("gone-node" to ObservedEvent.SignalDropped.Reason.FAILED)
        } finally {
            sender.close()
        }

        val throwing = HttpSignalSender(
            observer = observer,
            origins = OriginResolver { error("discovery blew up") },
        )
        try {
            val badOrigin = Origin("basket-service", "bad-node")
            throwing.send(badOrigin, WaitSignal(waitId = "w-err", result = committed("c-2")), deadline())
            eventually { throwing.dropped == 1L }
        } finally {
            throwing.close()
        }
    }

    @Test
    fun `an internal port's URI should be refused for anything but a host and a port`() {
        InternalHttp.uri("10.0.0.7:9191", InternalHttp.SIGNALS_PATH).toString().assert()
            .isEqualTo("http://10.0.0.7:9191/wow/internal/signals")
        listOf("10.0.0.9:6379/x?", "user@10.0.0.7:9191", "my_host:9191", "10.0.0.7").forEach { address ->
            assertThrownBy<IllegalArgumentException> { InternalHttp.uri(address, InternalHttp.FORWARD_PATH) }
        }
    }

    @Test
    fun `the cluster channel should not dial a member whose address is no host and port`(): Unit = runBlocking {
        HttpClusterChannel.pooled(service = "basket-service").use { channel ->
            assertThrownBy<IllegalArgumentException> { runBlocking { channel.connect("${server.address}/x?") } }
            server.versions.assert().isEmpty()
        }
    }
}

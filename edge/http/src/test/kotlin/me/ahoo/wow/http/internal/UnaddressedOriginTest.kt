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
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

/**
 * The internal port's clients dial nothing but a host and a port (#7788): the last line, should a reader of a wait have
 * missed an origin whose address is anything else. A signal to such an origin is dropped unsent, counted, and logged
 * once at WARN with the wait, the node and the service, never the address.
 */
class UnaddressedOriginTest {
    private val received = CopyOnWriteArrayList<WaitSignal>()
    private val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
    private val server = InternalServer(internalRoutes(refusing, { received += it }))
    private val observed = CopyOnWriteArrayList<ObservedEvent>()
    private val sender = HttpSignalSender(
        observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        },
    )
    private val logger = LoggerFactory.getLogger(HttpSignalSender::class.java) as Logger
    private val level: Level? = logger.level.also { logger.level = Level.DEBUG }
    private val logged = ListAppender<ILoggingEvent>().apply { start() }.also { logger.addAppender(it) }

    @AfterEach
    fun close() {
        logger.detachAppender(logged)
        logger.level = level
        sender.close()
        server.close()
    }

    @Test
    fun `signals to an origin whose address has a path after the port should be dropped unsent, with one WARN`(): Unit =
        runBlocking {
            // The issue's shape, on a server that would take the request: a client that joined it would post there.
            val origin = Origin("basket-service", "basket-1", "user:secret@${server.address}/x?")
            val signals = (1..3).map { WaitSignal(waitId = "w-1", result = committed("c-$it")) }

            sender.sendAll(origin, signals, deadline())
            delay(200.milliseconds)

            server.versions.assert().isEmpty()
            received.assert().isEmpty()
            sender.dropped.assert().isEqualTo(3)
            observed.filterIsInstance<ObservedEvent.SignalDropped>().map { it.origin to it.reason }.assert()
                .containsOnly("basket-1" to ObservedEvent.SignalDropped.Reason.FAILED).hasSize(3)
            val warnings = logged.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.assert().hasSize(1)
            warnings.single().assert().contains("wait w-1", "node basket-1", "service basket-service")
                .doesNotContain("secret", server.address)

            // As every drop is logged: at WARN for the sender's first and every WARN_EVERY-th, at DEBUG between.
            sender.sendAll(origin, signals, deadline())
            sender.dropped.assert().isEqualTo(6)
            logged.list.count { it.level == Level.WARN }.assert().isEqualTo(1)
            logged.list.count { it.level == Level.DEBUG && "basket-1" in it.formattedMessage }.assert().isEqualTo(1)
            // The burst that takes the count past WARN_EVERY is logged at WARN again: 32 more bursts reach 102.
            repeat(32) { sender.sendAll(origin, signals, deadline()) }
            sender.dropped.assert().isEqualTo(102)
            logged.list.count { it.level == Level.WARN }.assert().isEqualTo(2)
            logged.list.count { it.level == Level.DEBUG && "basket-1" in it.formattedMessage }.assert().isEqualTo(32)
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
        val channel = HttpClusterChannel(service = "basket-service")
        assertThrownBy<IllegalArgumentException> { runBlocking { channel.connect("${server.address}/x?") } }
        server.versions.assert().isEmpty()
    }
}

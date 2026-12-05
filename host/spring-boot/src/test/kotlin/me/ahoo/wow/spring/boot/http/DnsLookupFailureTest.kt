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

package me.ahoo.wow.spring.boot.http

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.naming.NamingException
import kotlin.io.path.writeText
import kotlin.time.TestTimeSource

/**
 * The rule of a peer's SRV lookup's outcome ([DnsPeerTargets], [JndiSrvLookup]): a lookup that fails is told apart from
 * one that finds no records (#8020). The JDK's provider answers no records only when the resolver says the name has
 * none or does not exist; a resolver that refuses, fails or is not there is a failure. A failure keeps the targets
 * found last and warns once of its own, leaving the no-record warning, which names the keys to set, unused.
 */
class DnsLookupFailureTest {
    /** What one lookup meets. */
    sealed interface Answer {
        /** A custom lookup that finds [records]. */
        data class Found(val records: List<SrvRecord>) : Answer

        /** A custom lookup that fails. */
        data object Fails : Answer

        /** The JDK's provider against a resolver that answers [rcode] with no record. */
        data class Resolver(val rcode: Int) : Answer

        /** The JDK's provider against a port where no resolver listens. */
        data object NoResolver : Answer
    }

    /** One of a peer's warnings, by what its message says. */
    enum class Warning(val says: String) {
        FAILED("failed ("),
        NO_RECORD("No SRV record"),
    }

    /**
     * A row: the peer's lookups meet [answers] in order, its records growing stale between them; the last request
     * answers [targets], and the peer has logged [warnings], in order.
     */
    class Row(
        private val name: String,
        val answers: List<Answer>,
        val targets: List<URI>,
        val warnings: List<Warning>,
    ) {
        override fun toString(): String = name
    }

    private val resolver = FakeResolver()

    @AfterEach
    fun close() = resolver.close()

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a lookup that fails should keep the targets found last and warn of its own, not as no record`(row: Row) {
        val lookups = AtomicInteger()
        val lookup = SrvLookup { name ->
            when (val answer = row.answers[lookups.getAndIncrement()]) {
                is Answer.Found -> answer.records
                Answer.Fails -> throw NamingException("DNS is down")
                is Answer.Resolver -> {
                    resolver.rcode = answer.rcode
                    jdk(resolver.url).srv(name)
                }
                Answer.NoResolver -> jdk(NO_RESOLVER).srv(name)
            }
        }
        val clock = TestTimeSource()
        val targets = DnsPeerTargets(
            DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
            lookup,
            namespace = "default",
            clock = clock,
        )
        val logged = warningsOf {
            var answered: List<URI> = emptyList()
            repeat(row.answers.size) {
                answered = runBlocking { targets.targetsOf(SERVICE, SERVICE) }
                clock += DnsPeerTargets.REFRESH
            }
            answered.assert().containsExactlyElementsOf(row.targets)
        }
        lookups.get().assert().describedAs("the lookups").isEqualTo(row.answers.size)
        logged.map { message -> Warning.entries.single { message.contains(it.says) } }.assert()
            .describedAs("the warnings: %s", logged).containsExactlyElementsOf(row.warnings)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("candidates")
    fun `a candidate name that fails should not stop the others, and fail the lookup that finds no record`(
        row: CandidateRow,
        @TempDir dir: Path,
    ) {
        val resolvConf = dir.resolve("resolv.conf").apply { writeText("search a.example b.example\n") }
        val asked = mutableListOf<String>()
        val lookup = JndiSrvLookup(resolvConf) { name ->
            asked += name
            row.answers.getValue(name) ?: throw NamingException("$name failed")
        }
        if (row.records == null) {
            val failure = assertThrows<NamingException> { lookup.srv("x") }
            failure.message.assert().isEqualTo("${row.failedFirst} failed")
        } else {
            lookup.srv("x").assert().isEqualTo(row.records)
        }
        asked.assert().isEqualTo(lookup.candidates("x").take(row.asked))
    }

    /**
     * A row of [JndiSrvLookup.srv] over the candidates of `x` (`x.a.example`, `x.b.example`, `x`): each answers its
     * records, or fails where null; the lookup answers [records] after asking the first [asked], or fails, with the
     * failure of [failedFirst], where [records] is null.
     */
    class CandidateRow(
        private val name: String,
        val answers: Map<String, List<SrvRecord>?>,
        val records: List<SrvRecord>?,
        val asked: Int,
        val failedFirst: String? = null,
    ) {
        override fun toString(): String = name
    }

    /** A DNS resolver on loopback that answers every query with [rcode] and no record. */
    class FakeResolver : AutoCloseable {
        private val socket = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))

        @Volatile
        var rcode: Int = 0

        val url: String = "dns://127.0.0.1:${socket.localPort}"

        private val thread = Thread {
            val buffer = ByteArray(512)
            while (!socket.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketException) {
                    break
                }
                // The query, its header turned into a response's: QR set, RD kept, RA set, the row's code, no answer.
                val answer = packet.data.copyOf(packet.length)
                answer[2] = (answer[2].toInt() or 0x80).toByte()
                answer[3] = (0x80 or rcode).toByte()
                socket.send(DatagramPacket(answer, answer.size, packet.socketAddress))
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun close() {
            socket.close()
            thread.join(1_000)
        }
    }

    companion object {
        private const val SERVICE = "eshop-ordering"

        /** A DNS server on a loopback port nothing listens on: the lookup fails at once, without the network. */
        private const val NO_RESOLVER = "dns://127.0.0.1:1"

        private val NODE = SrvRecord(0, 100, 9093, "192-168-0-1.eshop-ordering-cluster.default.svc.cluster.local.")
        private val NODE_URI = URI.create("http://192-168-0-1.eshop-ordering-cluster.default.svc.cluster.local:9093")

        private const val SERVFAIL = 2
        private const val NXDOMAIN = 3
        private const val REFUSED = 5

        /** The JDK's provider, asking [url], with no search domain. */
        private fun jdk(url: String): JndiSrvLookup = JndiSrvLookup(Path.of("absent-resolv.conf")) {
            JndiSrvLookup.records(
                it,
                mapOf(
                    "java.naming.provider.url" to url,
                    "com.sun.jndi.dns.timeout.initial" to "100",
                    "com.sun.jndi.dns.timeout.retries" to "1",
                ),
            )
        }

        /** The messages [DnsPeerTargets] warned of while [block] ran. */
        private fun warningsOf(block: () -> Unit): List<String> {
            val logger = LoggerFactory.getLogger(DnsPeerTargets::class.java) as Logger
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(lines)
            try {
                block()
            } finally {
                logger.detachAppender(lines)
            }
            return lines.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        }

        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row("#8020 a custom lookup that fails", listOf(Answer.Fails), emptyList(), listOf(Warning.FAILED)),
            Row(
                "#8020 a lookup that fails keeps the targets found last and leaves the no-record warning unused",
                listOf(Answer.Found(listOf(NODE)), Answer.Fails, Answer.Found(emptyList())),
                listOf(NODE_URI),
                listOf(Warning.FAILED, Warning.NO_RECORD),
            ),
            Row(
                "#8020 a peer's failures warn once",
                listOf(Answer.Fails, Answer.Fails),
                emptyList(),
                listOf(Warning.FAILED),
            ),
            Row(
                "#8020 the JDK's provider against a resolver that refuses",
                listOf(Answer.Resolver(REFUSED)),
                emptyList(),
                listOf(Warning.FAILED),
            ),
            Row(
                "#8020 the JDK's provider against a resolver that fails",
                listOf(Answer.Resolver(SERVFAIL)),
                emptyList(),
                listOf(Warning.FAILED),
            ),
            Row(
                "#8020 the JDK's provider where no resolver listens",
                listOf(Answer.NoResolver),
                emptyList(),
                listOf(Warning.FAILED),
            ),
            Row(
                "the JDK's provider: a name that does not exist has no record",
                listOf(Answer.Resolver(NXDOMAIN)),
                emptyList(),
                listOf(Warning.NO_RECORD),
            ),
            Row(
                "the JDK's provider: a name with no SRV record has none",
                listOf(Answer.Resolver(0)),
                emptyList(),
                listOf(Warning.NO_RECORD),
            ),
            Row(
                "a custom lookup that finds no record, then fails",
                listOf(Answer.Found(emptyList()), Answer.Fails),
                emptyList(),
                listOf(Warning.NO_RECORD, Warning.FAILED),
            ),
        )

        private const val A = "x.a.example"
        private const val B = "x.b.example"
        private const val X = "x"

        @JvmStatic
        fun candidates(): List<CandidateRow> = listOf(
            CandidateRow(
                "#8020 a candidate that fails does not stop the one that has the records",
                mapOf(A to null, B to listOf(NODE), X to emptyList()),
                listOf(NODE),
                2,
            ),
            CandidateRow(
                "#8020 a candidate that fails among none that has records fails the lookup",
                mapOf(A to emptyList(), B to null, X to emptyList()),
                null,
                3,
                B,
            ),
            CandidateRow(
                "candidates that fail fail the lookup with the first failure",
                mapOf(A to null, B to null, X to emptyList()),
                null,
                3,
                A,
            ),
            CandidateRow(
                "candidates that have none have no record",
                mapOf(A to emptyList(), B to emptyList(), X to emptyList()),
                emptyList(),
                3,
            ),
            CandidateRow(
                "the first candidate that has records answers",
                mapOf(A to listOf(NODE), B to null, X to emptyList()),
                listOf(NODE),
                1,
            ),
        )
    }
}

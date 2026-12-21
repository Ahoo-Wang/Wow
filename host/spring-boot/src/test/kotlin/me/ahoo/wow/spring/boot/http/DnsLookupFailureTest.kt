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
import ch.qos.logback.core.AppenderBase
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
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
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.naming.CommunicationException
import javax.naming.NamingException
import javax.naming.OperationNotSupportedException
import javax.naming.ServiceUnavailableException
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * The rule of a peer's SRV lookup's outcome ([DnsPeerTargets], [JndiSrvLookup]): a lookup that fails is told apart from
 * one that finds no records (#8020). The JDK's provider answers no records only when the resolver says the name has
 * none or does not exist; a resolver that refuses, fails or is not there is a failure. A failure keeps the targets
 * found last and warns of its own, once per outage, leaving the no-record warning, which names the keys to set, unused.
 * Every search candidate is asked, whatever an earlier one met, all within the lookup's one bound.
 */
class DnsLookupFailureTest {
    /** What one lookup meets. */
    sealed interface Answer {
        /** A custom lookup that finds [records]. */
        data class Found(val records: List<SrvRecord>) : Answer

        /** A custom lookup that fails. */
        data object Fails : Answer

        /** A custom lookup that fails without a message. */
        data object FailsSilently : Answer

        /** The JDK's provider against a resolver that answers [rcode] with no record. */
        data class Resolver(val rcode: Int) : Answer

        /** The JDK's provider against a port where no resolver listens. */
        data object NoResolver : Answer

        /** A resolver that does not answer: the lookup blocks until the test ends, or [HANG] at most. */
        data object Silent : Answer
    }

    /** One of a peer's warnings, by what its message says. */
    enum class Warning(val says: String) {
        FAILED("failed ("),
        NO_RECORD("No SRV record"),
        SLOW("did not answer within"),
    }

    /**
     * A row: the peer's lookups meet [answers] in order, its records growing stale between them, then [again] more
     * requests come before they are stale; the last request answers [targets], and the peer has logged [warnings], in
     * order, one of them saying [says] where given.
     */
    class Row(
        private val name: String,
        val answers: List<Answer>,
        val targets: List<URI>,
        val warnings: List<Warning>,
        val again: Int = 0,
        val says: String? = null,
    ) {
        override fun toString(): String = name
    }

    private val resolver = FakeResolver()

    @AfterEach
    fun close() = resolver.close()

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a lookup that fails should keep the targets found last and warn of its own, not as no record`(row: Row) {
        val release = CountDownLatch(1)
        val lookups = AtomicInteger()
        val lookup = SrvLookup { name ->
            when (val answer = row.answers[lookups.getAndIncrement()]) {
                is Answer.Found -> answer.records
                Answer.Fails -> throw NamingException("DNS is down")
                Answer.FailsSilently -> throw NamingException()
                is Answer.Resolver -> {
                    resolver.rcode = answer.rcode
                    jdk(resolver.url).srv(name)
                }
                Answer.NoResolver -> jdk(noResolver()).srv(name)
                Answer.Silent -> emptyList<SrvRecord>().also {
                    release.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                }
            }
        }
        val clock = TestTimeSource()
        val targets = DnsPeerTargets(
            DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
            lookup,
            namespace = "default",
            clock = clock,
            lookupTimeout = LOOKUP_BOUND,
        )
        val logged = try {
            warningsOf {
                var answered: List<URI> = emptyList()
                row.answers.indices.forEach { index ->
                    if (index > 0) clock += DnsPeerTargets.REFRESH
                    answered = runBlocking { targets.targetsOf(SERVICE, SERVICE) }
                }
                repeat(row.again) { answered = runBlocking { targets.targetsOf(SERVICE, SERVICE) } }
                answered.assert().containsExactlyElementsOf(row.targets)
            }
        } finally {
            targets.close()
            release.countDown()
        }
        lookups.get().assert().describedAs("the lookups").isEqualTo(row.answers.size)
        val kinds = logged.map { message -> Warning.entries.single { message.contains(it.says) } }
        kinds.assert().describedAs("the warnings: %s", logged).containsExactlyElementsOf(row.warnings)
        // A failure's warning names the failure, not keys to set.
        logged.filter { it.contains(Warning.FAILED.says) }.forEach { it.assert().doesNotContain("wow.peer") }
        row.says?.let { says -> logged.assert().anyMatch { it.contains(says) } }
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
            when (val answer = row.answers.getValue(name)) {
                is Candidate.Has -> answer.records
                is Candidate.Fails -> throw answer.failure(name)
            }
        }
        if (row.records == null) {
            val failure = assertThrows<NamingException> { lookup.srv("x") }
            val failedNames = asked.filter { row.answers.getValue(it) is Candidate.Fails }
            val why = row.why ?: "${row.failedFirst} failed"
            failure.message.assert().isEqualTo("$why, asking ${failedNames.joinToString()}")
            val first = row.answers.getValue(row.failedFirst!!) as Candidate.Fails
            failure.rootCause.message.assert().isEqualTo(first.failure(row.failedFirst).message)
        } else {
            lookup.srv("x").assert().isEqualTo(row.records)
        }
        asked.assert().isEqualTo(lookup.candidates("x").take(row.asked))
    }

    @Test
    fun `a lookup that goes on past a server failure should stay inside the peer's lookup bound`(@TempDir dir: Path) {
        val release = CountDownLatch(1)
        val asked = ConcurrentLinkedQueue<String>()
        // The peer's name, without a dot, is tried under the search domain, then as given.
        val resolvConf = dir.resolve("resolv.conf").apply { writeText("search a.example\n") }
        val lookup = JndiSrvLookup(resolvConf) { name ->
            asked += name
            if (asked.size == 1) throw ServiceUnavailableException("$name failed")
            // The next candidate's resolver does not answer.
            release.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            listOf(NODE)
        }
        val targets = DnsPeerTargets(
            "{service}",
            lookup,
            clock = TestTimeSource(),
            lookupTimeout = LOOKUP_BOUND,
        )
        try {
            val started = TimeSource.Monotonic.markNow()
            runBlocking { targets.targetsOf(SERVICE, SERVICE) }.assert().isEmpty()
            started.elapsedNow().assert().describedAs("the caller's wait").isLessThan(BOUND)
            asked.toList().assert().describedAs("the names asked").containsExactly("$SERVICE.a.example", SERVICE)
        } finally {
            targets.close()
            release.countDown()
        }
    }

    @Test
    fun `a lookup that does not answer should not end an outage`() {
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val lookups = AtomicInteger()
        val lookup = SrvLookup {
            if (lookups.incrementAndGet() == 2) {
                // Does not answer within the bound, then fails: still the outage.
                try {
                    release.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                } finally {
                    exited.countDown()
                }
            }
            throw NamingException("DNS is down")
        }
        val clock = TestTimeSource()
        val targets = DnsPeerTargets("{service}", lookup, clock = clock, lookupTimeout = LOOKUP_BOUND)
        val logged = try {
            warningsOf {
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }
                clock += DnsPeerTargets.REFRESH
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }
                release.countDown()
                exited.await(BOUND.inWholeMilliseconds, TimeUnit.MILLISECONDS).assert().isTrue()
                clock += DnsPeerTargets.REFRESH
                // The lookup left running is awaited, or a new one fails: a failure of the same outage either way.
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }
            }
        } finally {
            targets.close()
            release.countDown()
        }
        logged.map { message -> Warning.entries.single { message.contains(it.says) } }.assert()
            .describedAs("the warnings: %s", logged).containsExactly(Warning.FAILED, Warning.SLOW)
    }

    @Test
    fun `a timeout warns once per outage and warns again after the resolver answers`() {
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val lookups = AtomicInteger()
        val lookup = SrvLookup {
            when (lookups.incrementAndGet()) {
                1 -> {
                    releaseFirst.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    listOf(NODE)
                }
                else -> {
                    releaseSecond.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    emptyList()
                }
            }
        }
        val clock = TestTimeSource()
        val targets = DnsPeerTargets("{service}", lookup, clock = clock, lookupTimeout = LOOKUP_BOUND)
        val logged = try {
            warningsOf {
                // Outage #1: first timeout warns SLOW, second refresh on same hanging lookup does not spam.
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }.assert().isEmpty()
                clock += DnsPeerTargets.REFRESH
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }.assert().isEmpty()
                // Recovery: lookup #1 finishes and populates the cache, ending the outage.
                releaseFirst.countDown()
                val deadline = TimeSource.Monotonic.markNow() + BOUND
                while (deadline.hasNotPassedNow()) {
                    if (runBlocking { targets.targetsOf(SERVICE, SERVICE) }.toList() == listOf(NODE_URI)) break
                    Thread.sleep(10)
                }
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }.assert().containsExactly(NODE_URI)
                // Outage #2: after REFRESH, lookup #2 times out -> warns SLOW again, keeping NODE_URI.
                clock += DnsPeerTargets.REFRESH
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }.assert().containsExactly(NODE_URI)
                clock += DnsPeerTargets.REFRESH
                runBlocking { targets.targetsOf(SERVICE, SERVICE) }.assert().containsExactly(NODE_URI)
            }
        } finally {
            targets.close()
            releaseFirst.countDown()
            releaseSecond.countDown()
        }
        lookups.get().assert().isEqualTo(2)
        logged.map { message -> Warning.entries.single { message.contains(it.says) } }.assert()
            .describedAs("the warnings: %s", logged).containsExactly(Warning.SLOW, Warning.SLOW)
    }

    @Test
    fun `the JDK's provider should fail apart by kind, and answer no record only when the resolver says so`() {
        fun records(url: String) = JndiSrvLookup.records("_internal._tcp.x.example.", settingsOf(url))
        resolver.rcode = SERVFAIL
        assertThrows<ServiceUnavailableException> { records(resolver.url) }
        resolver.rcode = REFUSED
        assertThrows<OperationNotSupportedException> { records(resolver.url) }
        assertThrows<CommunicationException> { records(noResolver()) }
        resolver.rcode = NXDOMAIN
        records(resolver.url).assert().isEmpty()
        resolver.rcode = 0
        records(resolver.url).assert().isEmpty()
    }

    /** What one search candidate meets. */
    sealed interface Candidate {
        /** The resolver answers [records], none when empty. */
        data class Has(val records: List<SrvRecord>) : Candidate

        /** The resolver fails the candidate with [failure]. */
        data class Fails(val failure: (name: String) -> NamingException) : Candidate {
            override fun toString(): String = failure("x").javaClass.simpleName
        }
    }

    /**
     * A row of [JndiSrvLookup.srv] over the candidates of `x` (`x.a.example`, `x.b.example`, `x`), each meeting its
     * answer; the lookup answers [records] after asking the first [asked], or fails, with the failure of
     * [failedFirst], where [records] is null, saying [why] (by default that failure's message).
     */
    class CandidateRow(
        private val name: String,
        val answers: Map<String, Candidate>,
        val records: List<SrvRecord>?,
        val asked: Int,
        val failedFirst: String? = null,
        val why: String? = null,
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

        private val LOOKUP_BOUND = 500.milliseconds

        /** What a caller waits at most: the lookup's bound, with room for a slow machine. */
        private val BOUND = 5_000.milliseconds

        /** How long a lookup that does not answer blocks: past [BOUND], so a caller that waits for it shows. */
        private val HANG = 10_000.milliseconds

        /**
         * A DNS server on a loopback port the test held and let go, where nothing listens: the lookup fails at once on
         * the port's refusal, without the network or a timeout.
         */
        private fun noResolver(): String {
            val port = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { it.localPort }
            return "dns://127.0.0.1:$port"
        }

        private val NODE = SrvRecord(0, 100, 9093, "192-168-0-1.eshop-ordering-cluster.default.svc.cluster.local.")
        private val NODE_URI = URI.create("http://192-168-0-1.eshop-ordering-cluster.default.svc.cluster.local:9093")

        private const val SERVFAIL = 2
        private const val NXDOMAIN = 3
        private const val REFUSED = 5

        /** The JDK's provider, asking [url], with no search domain. */
        private fun jdk(url: String): JndiSrvLookup = JndiSrvLookup(Path.of("absent-resolv.conf")) {
            JndiSrvLookup.records(it, settingsOf(url))
        }

        private fun settingsOf(url: String) = mapOf(
            "java.naming.provider.url" to url,
            "com.sun.jndi.dns.timeout.initial" to "100",
            "com.sun.jndi.dns.timeout.retries" to "1",
        )

        /** The messages [DnsPeerTargets] warned of while [block] ran. */
        private fun warningsOf(block: () -> Unit): List<String> {
            val logger = LoggerFactory.getLogger(DnsPeerTargets::class.java) as Logger
            val events = CopyOnWriteArrayList<ILoggingEvent>()
            val appender = object : AppenderBase<ILoggingEvent>() {
                override fun append(eventObject: ILoggingEvent) {
                    events += eventObject
                }
            }.apply { start() }
            logger.addAppender(appender)
            try {
                block()
            } finally {
                logger.detachAppender(appender)
                appender.stop()
            }
            return events.filter { it.level == Level.WARN }.map { it.formattedMessage }
        }

        @JvmStatic
        fun rows(): List<Row> = outages() + jdkRows()

        /** The rows of a custom lookup's outcomes over a peer's life. */
        private fun outages(): List<Row> = listOf(
            Row(
                "#8020 a first lookup that fails answers no target, as on main, and warns of the failure",
                listOf(Answer.Fails),
                emptyList(),
                listOf(Warning.FAILED),
            ),
            Row(
                "#8020 a lookup that fails keeps the targets found last and leaves the no-record warning unused",
                listOf(Answer.Found(listOf(NODE)), Answer.Fails, Answer.Found(emptyList())),
                listOf(NODE_URI),
                listOf(Warning.FAILED, Warning.NO_RECORD),
            ),
            Row(
                "#8020 one outage warns once, however many refreshes it lasts",
                listOf(Answer.Fails, Answer.Fails, Answer.Fails),
                emptyList(),
                listOf(Warning.FAILED),
            ),
            Row(
                "#8020 a peer that recovers warns again at its next outage, keeping the targets found",
                listOf(Answer.Fails, Answer.Found(listOf(NODE)), Answer.Fails),
                listOf(NODE_URI),
                listOf(Warning.FAILED, Warning.FAILED),
            ),
            Row(
                "an answer with no record ends an outage too",
                listOf(Answer.Fails, Answer.Found(emptyList()), Answer.Fails),
                emptyList(),
                listOf(Warning.FAILED, Warning.NO_RECORD, Warning.FAILED),
            ),
            Row(
                "a failure is not looked up again before its records are stale",
                listOf(Answer.Fails),
                emptyList(),
                listOf(Warning.FAILED),
                again = 2,
            ),
            Row(
                "a failure and a lookup that does not answer warn apart",
                listOf(Answer.Fails, Answer.Silent),
                emptyList(),
                listOf(Warning.FAILED, Warning.SLOW),
            ),
            Row(
                "a failure without a message is named by its type",
                listOf(Answer.FailsSilently),
                emptyList(),
                listOf(Warning.FAILED),
                says = "failed (NamingException)",
            ),
            Row(
                "the no-record warning stays once for the peer's life",
                listOf(Answer.Found(emptyList()), Answer.Found(listOf(NODE)), Answer.Found(emptyList())),
                listOf(NODE_URI),
                listOf(Warning.NO_RECORD),
            ),
        )

        /** The rows of the JDK's provider, against a resolver on loopback or none. */
        private fun jdkRows(): List<Row> = listOf(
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

        private val SERVFAIL_ = Candidate.Fails { ServiceUnavailableException("$it failed") }
        private val NO_ANSWER = Candidate.Fails {
            CommunicationException("$it failed").apply { rootCause = SocketTimeoutException("timed out") }
        }
        private val REFUSAL = Candidate.Fails { OperationNotSupportedException("$it failed") }
        private val NONE = Candidate.Has(emptyList())
        private val RECORDS = Candidate.Has(listOf(NODE))

        @JvmStatic
        fun candidates(): List<CandidateRow> = serverFailures() + otherFailures()

        /** The rows of server failures. */
        private fun serverFailures(): List<CandidateRow> = listOf(
            CandidateRow(
                "#8020 a candidate the resolver fails does not stop the one that has the records",
                mapOf(A to SERVFAIL_, B to RECORDS, X to NONE),
                listOf(NODE),
                2,
            ),
            CandidateRow(
                "#8020 a server failure among candidates that have no record fails the lookup",
                mapOf(A to NONE, B to SERVFAIL_, X to NONE),
                null,
                3,
                B,
            ),
            CandidateRow(
                "server failures fail the lookup with the first",
                mapOf(A to SERVFAIL_, B to SERVFAIL_, X to NONE),
                null,
                3,
                A,
            ),
        )

        /** The rows of the other failures, which do not stop the search either, and of searches that do not fail. */
        private fun otherFailures(): List<CandidateRow> = listOf(
            CandidateRow(
                "a candidate the resolver does not answer does not stop the one that has the records",
                mapOf(A to NO_ANSWER, B to RECORDS, X to NONE),
                listOf(NODE),
                2,
            ),
            CandidateRow(
                "a candidate the resolver refuses does not stop the one that has the records",
                mapOf(A to NONE, B to REFUSAL, X to RECORDS),
                listOf(NODE),
                3,
            ),
            CandidateRow(
                "a candidate that does not answer among none that has records fails the lookup, saying why",
                mapOf(A to NO_ANSWER, B to NONE, X to NONE),
                null,
                3,
                A,
                "$A failed: java.net.SocketTimeoutException: timed out",
            ),
            CandidateRow(
                "a server failure and a refusal among none that has records fail the lookup, naming both",
                mapOf(A to SERVFAIL_, B to REFUSAL, X to NONE),
                null,
                3,
                A,
            ),
            CandidateRow(
                "a failure without a message is named by its type",
                mapOf(A to Candidate.Fails { ServiceUnavailableException() }, B to NONE, X to NONE),
                null,
                3,
                A,
                "ServiceUnavailableException",
            ),
            CandidateRow(
                "candidates that have none have no record",
                mapOf(A to NONE, B to NONE, X to NONE),
                emptyList(),
                3,
            ),
            CandidateRow(
                "the first candidate that has records answers",
                mapOf(A to RECORDS, B to SERVFAIL_, X to NONE),
                listOf(NODE),
                1,
            ),
        )
    }
}

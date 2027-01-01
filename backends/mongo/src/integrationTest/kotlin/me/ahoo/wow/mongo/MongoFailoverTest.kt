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

package me.ahoo.wow.mongo

import com.mongodb.MongoException
import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.WriteError
import com.mongodb.client.MongoClient
import com.mongodb.client.model.Filters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.log.faulty
import me.ahoo.wow.mongo.query.MongoEventQueryStorage
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.bson.BsonDocument
import org.bson.Document
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The log and the leases across a failover of a replica set of three, when `wow-test.mongo.url`
 * names one (`test/mongo-cluster/cluster.sh test rs`, whose members restart when stopped); skipped otherwise.
 *
 * What a failover may do to an append is make its outcome unknown, never lose a commit: every append acknowledged as
 * committed is in the log after it, every sequence the tail passes is final, and an unknown append is there or not,
 * once.
 */
class MongoFailoverTest {
    private val client = MongoLogFixture.client
    private val admin = client.getDatabase("admin")

    /** Whether the tests run on a replica set of three. */
    private val onThree: Boolean by lazy {
        !MongoLogFixture.sharded && hello().getList("hosts", String::class.java).orEmpty().size >= MEMBERS
    }

    @BeforeEach
    fun onReplicaSet() {
        assumeTrue(onThree, "Runs on a replica set of three: -Dwow-test.mongo.url of one.")
        awaitHealthy()
    }

    @AfterEach
    fun healthy() {
        if (onThree) awaitHealthy()
    }

    @Test
    fun `appends across a step-down are committed or unknown, and no commit is lost`(): Unit = runBlocking {
        appendAcross { stepDown() }
    }

    @Test
    fun `appends across the primary's crash and restart are committed or unknown, and no commit is lost`(): Unit =
        runBlocking {
            assumeTrue(
                System.getProperty(CONTAINER) != null,
                "Kills a member in the cluster's container: -D$CONTAINER."
            )
            appendAcross { crashPrimary() }
        }

    @Test
    fun `a lease held across a step-down is renewed by its owner and taken by no other`(): Unit = runBlocking {
        val leases = MongoLeaseStore(client, MongoLogFixture.DATABASE).also { it.createSchema() }
        val group = LeaseGroup.of("svc", "failover-${MongoLogFixture.newContext()}")
        val held = checkNotNull(leases.acquire(group, 0, "node-a", 1.minutes))
        stepDown()
        awaitPrimary()
        val renewed = retrying { leases.renew(group, listOf(0), "node-a", 1.minutes) }
        renewed.single().epoch.assert().isEqualTo(held.epoch)
        retrying { leases.acquire(group, 0, "node-b", 1.minutes) }.assert().isNull()
    }

    @Test
    fun `an events query never shows a stream a failover rolls back`(): Unit = runBlocking {
        assumeTrue(System.getProperty(CONTAINER) != null, "Pauses members in the cluster's container: -D$CONTAINER.")
        val context = MongoLogFixture.newContext()
        val type = AggregateType(context, "order")
        val storage = MongoEventQueryStorage(client, MongoLogFixture.DATABASE, context)
        // The collection the events queries read, and the same collection read on the primary as it is now.
        val events = storage.collectionOf(type)
        val raw = client.getDatabase(MongoLogFixture.DATABASE).getCollection(storage.collection(type.name))
        raw.withWriteConcern(WriteConcern.MAJORITY).insertOne(streamDocument(COMMITTED))
        val primary = checkNotNull(hello().getString("primary")).substringAfterLast(':')
        val secondaries = secondaryPorts()
        secondaries.forEach { signal(it, "STOP") }
        try {
            // Applied on the primary alone: no secondary can acknowledge it.
            raw.withWriteConcern(WriteConcern.W1).insertOne(streamDocument(UNCOMMITTED))
            raw.find(byId(UNCOMMITTED)).first().assert().isNotNull()
            events.find(byId(UNCOMMITTED)).first().assert().isNull()
            events.find(byId(COMMITTED)).first().assert().isNotNull()
            // Stepped down, then paused, so the secondaries elect one of themselves without the stream and cannot
            // copy it from the old primary first.
            stepDown()
            signal(primary, "STOP")
        } finally {
            // Killed while paused, not resumed: a paused member keeps the oplog its sync source already sent it, unread
            // in its socket, and would apply the stream on resuming. The cluster's supervisor starts them again on
            // their data, which never held it.
            secondaries.forEach { signal(it, "KILL") }
        }
        try {
            awaitPrimary()
        } finally {
            // Back, the old primary finds the new one's history without the stream, and rolls it back.
            signal(primary, "CONT")
        }
        awaitHealthy()
        // The old primary rejoined and rolled the stream back: it never was.
        retrying { raw.find(byId(UNCOMMITTED)).first() }.assert().isNull()
        retrying { events.find(byId(UNCOMMITTED)).first() }.assert().isNull()
        retrying { events.find(byId(COMMITTED)).first() }.assert().isNotNull()
    }

    @Test
    fun `a sequence whose stream a failover rolls back after its placeholder met it does not stall the tail`(): Unit =
        runBlocking {
            // #6745 on a real failover: the stream reaches the primary alone, so its append is unknown, and the
            // placeholder written at its sequence meets it there. While the placeholder waits for a majority, the
            // primary steps down: it then answers the placeholder with the duplicate key alone (its write concern
            // error, InterruptedDueToReplStateChange, is dropped by the driver for a single write). The secondaries
            // elect one of themselves without the stream, and the old primary rolls it back: the sequence holds
            // nothing, and the tail must fill it. A step-down outside the placeholder's wait leaves it unfilled at
            // once; the test then passes the way it would before the fix, never the other way.
            assumeTrue(
                System.getProperty(CONTAINER) != null,
                "Pauses members in the cluster's container: -D$CONTAINER."
            )
            val context = MongoLogFixture.newContext()
            val type = AggregateType(context, "order")
            val log = MongoEventLog(
                client,
                MongoLogFixture.DATABASE,
                context,
                1,
                options = MongoEventLogOptions(appendTimeout = APPEND_TIMEOUT),
            ).also {
                it.createSchema()
                it.createCollection(type.name)
            }
            log.append(stream(type, COMMITTED)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val primary = checkNotNull(hello().getString("primary")).substringAfterLast(':')
            val secondaries = secondaryPorts()
            secondaries.forEach { signal(it, "STOP") }
            try {
                // The insert waits the append timeout, then the placeholder as long again: step down within the latter.
                val stepping = launch(Dispatchers.IO) {
                    delay(APPEND_TIMEOUT * 3 / 2)
                    stepDown()
                }
                log.append(stream(type, UNCOMMITTED)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                stepping.join()
                signal(primary, "STOP")
            } finally {
                secondaries.forEach { signal(it, "KILL") }
            }
            try {
                awaitPrimary()
            } finally {
                signal(primary, "CONT")
            }
            awaitHealthy()
            retrying { log.append(stream(type, AFTER)) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)

            tailed(log).assert().containsExactly(COMMITTED, AFTER)
        }

    @Test
    fun `a void is not answered by a stream that only the primary holds`(): Unit = runBlocking {
        // A taker of an expired key gives it away when the stream it is answered does not hold the key. A stream only
        // the primary holds may be rolled back, and then another attempt of the request commits with the key.
        assumeTrue(System.getProperty(CONTAINER) != null, "Pauses members in the cluster's container: -D$CONTAINER.")
        val context = MongoLogFixture.newContext()
        val type = AggregateType(context, "order")

        fun log(client: MongoClient) = MongoEventLog(
            client,
            MongoLogFixture.DATABASE,
            context,
            1,
            options = MongoEventLogOptions(appendTimeout = APPEND_TIMEOUT),
        ).also {
            it.createSchema()
            it.createCollection(type.name)
        }

        // The void meets the stream's key at once: a step-down answers its insert with the duplicate key alone, before
        // a majority has what it met (the placeholder's test above).
        val taker = log(faulty(insert = { document, write -> if (document.containsKey("void")) refuse() else write() }))
        val log = log(client)
        log.append(stream(type, COMMITTED)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val held = stream(type, UNCOMMITTED)
        val secondaries = secondaryPorts()
        secondaries.forEach { signal(it, "STOP") }
        try {
            log.append(held).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            runCatching { taker.voidRequest(held.ref, held.requestId, null) }.let { answered ->
                answered.getOrNull().assert().isNull()
                answered.exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
            }
        } finally {
            secondaries.forEach { signal(it, "CONT") }
        }
        awaitHealthy()
        // The secondaries caught up, so the stream stands: it answers the void.
        val settled = retrying { taker.voidRequest(held.ref, held.requestId, null) } as EventStreamRecord
        settled.ref.assert().isEqualTo(held.ref)
    }

    @Test
    fun `each stream of a group append is unknown when no majority can acknowledge it`(): Unit = runBlocking {
        assumeTrue(System.getProperty(CONTAINER) != null, "Pauses members in the cluster's container: -D$CONTAINER.")
        val context = MongoLogFixture.newContext()
        val type = AggregateType(context, "order")
        val log = MongoEventLog(
            client,
            MongoLogFixture.DATABASE,
            context,
            1,
            options = MongoEventLogOptions(appendTimeout = APPEND_TIMEOUT),
        ).also {
            it.createSchema()
            it.createCollection(type.name)
        }
        log.append(stream(type, COMMITTED)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val first = stream(type, "group-1")
        val second = stream(type, "group-2")
        val secondaries = secondaryPorts()
        secondaries.forEach { signal(it, "STOP") }
        try {
            val outcomes = log.appendAll(listOf(Append.of(first), Append.of(second)))
            outcomes.size.assert().isEqualTo(2)
            outcomes[0].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            outcomes[1].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        } finally {
            secondaries.forEach { signal(it, "CONT") }
        }
        awaitHealthy()
        retrying { log.append(first) }.assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        retrying { log.append(second) }.assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
    }

    /** The server's refusal of an insert whose key is taken. */
    private fun refuse(): Nothing = throw MongoWriteException(
        WriteError(DUPLICATE_KEY, "E11000 duplicate key error index: request_key dup key: {}", BsonDocument()),
        ServerAddress(),
        emptySet(),
    )

    /** The ports of the members that are secondaries now. */
    private fun secondaryPorts(): List<String> {
        val primary = checkNotNull(hello().getString("primary"))
        return hello().getList("hosts", String::class.java).filter { it != primary }.map { it.substringAfterLast(':') }
    }

    /** Sends the signal [name] (`STOP`, `CONT`, `KILL`) to the member on [port] in the cluster's container. */
    private fun signal(port: String, name: String) {
        dockerExec("$name to $port", "sh", "-c", "kill -$name \$(cat /data/cluster/rs0-$port.pid)")
    }

    /**
     * Runs [command] in the cluster's container bounded as a whole (#9171): drains output from the start, waits within
     * [DOCKER_EXEC_TIMEOUT], and ends the process and its descendants at the bound.
     */
    private fun dockerExec(description: String, vararg command: String) {
        val deadline = System.nanoTime() + DOCKER_EXEC_TIMEOUT.inWholeNanoseconds
        val process = ProcessBuilder(listOf("docker", "exec", System.getProperty(CONTAINER)) + command)
            .redirectErrorStream(true)
            .start()
        val output = CompletableFuture<String>()
        val result: Pair<Int, String>? = try {
            thread(name = "docker-exec-${process.pid()}", isDaemon = true) {
                try {
                    output.complete(process.inputStream.readAllBytes().decodeToString())
                } catch (failure: IOException) {
                    output.completeExceptionally(failure)
                }
            }
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                null
            } else {
                val text = output.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                process.exitValue() to text
            }
        } catch (_: TimeoutException) {
            null
        } catch (failure: ExecutionException) {
            throw IllegalStateException("$description output read failed", failure.cause ?: failure)
        } finally {
            if (process.isAlive || !output.isDone) end(process)
        }
        check(result != null) { "$description timed out after $DOCKER_EXEC_TIMEOUT" }
        check(result.first == 0) { "$description failed: ${result.second}" }
    }

    /** Ends [process] and every process below it: asked to stop, then killed after [END_GRACE_MILLIS] (#9171). */
    private fun end(process: Process) {
        val tree = process.descendants().toList() + process.toHandle()
        tree.forEach { it.destroy() }
        val grace = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(END_GRACE_MILLIS)
        tree.forEach { handle ->
            try {
                handle.onExit().get((grace - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                handle.destroyForcibly()
                runCatching { handle.onExit().get(FORCE_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                handle.destroyForcibly()
            }
        }
    }

    private fun byId(id: String) = Filters.eq(MongoEventLog.AGGREGATE_ID, id)

    /** A stream document as the log keeps one, as far as a query by aggregate id reads it. */
    private fun streamDocument(id: String) = Document(MongoEventLog.AGGREGATE_ID, id)
        .append(MongoEventLog.TENANT_ID, "tenant")
        .append(MongoEventLog.VERSION, 1)
        .append(MongoEventLog.PARTITION, 0)

    /**
     * Appends from [WRITERS] writers, a new aggregate each time, while [fail] fails the primary over; then reads the
     * partition's tail to its end.
     */
    private suspend fun appendAcross(fail: suspend () -> Unit) {
        val context = MongoLogFixture.newContext()
        val type = AggregateType(context, "order")
        val log = MongoLogFixture.log(1, context, aggregates = listOf("order"))
        val committed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val unknown = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        // An append the store was unavailable for wrote nothing: the runtime answers it as retryable.
        val failed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val appended = AtomicInteger()
        kotlinx.coroutines.coroutineScope {
            val writers = (0 until WRITERS).map { writer ->
                async(Dispatchers.Default) {
                    repeat(APPENDS) { n ->
                        val id = "w$writer-$n"
                        val outcome = log.append(stream(type, id))
                        when {
                            outcome is AppendOutcome.Committed -> committed += id
                            outcome is AppendOutcome.Unknown -> unknown += id
                            unavailable(outcome) -> failed += id
                            else -> throw AssertionError("$id: neither committed nor unknown, $outcome")
                        }
                        appended.incrementAndGet()
                    }
                }
            }
            while (appended.get() < WRITERS * APPENDS / 4) delay(5)
            fail()
            writers.awaitAll()
        }
        awaitPrimary()
        // After the failover the log takes appends again.
        retrying { log.append(stream(type, AFTER)) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        committed += AFTER
        val tailed = tailed(log)
        tailed.toSet().size.assert().isEqualTo(tailed.size)
        tailed.toSet().assert().containsAll(committed)
        (tailed.toSet() - committed).assert().allMatch { it in unknown }
        tailed.filter { it in failed }.assert().isEmpty()
        println("failover: ${committed.size} committed, ${unknown.size} unknown, ${failed.size} unavailable")
        committed.forEach { id -> log.read(type.ref("tenant", id)).toList().size.assert().isEqualTo(1) }
    }

    /**
     * The streams of partition 0 up to [AFTER]'s, in sequence order: appended last by this log, its sequence is past
     * every other's, so the tail has passed all of them when it reaches it.
     */
    private suspend fun tailed(log: EventLog): List<String> = withTimeout(TAIL_TIMEOUT) {
        log.tail(0).map { it.stream.ref.id }.transformWhile { id ->
            emit(id)
            id != AFTER
        }.toList()
    }

    private fun stepDown() {
        try {
            admin.runCommand(Document("replSetStepDown", STEP_DOWN_SECONDS).append("force", true))
        } catch (_: MongoException) {
            // The primary closes its connections as it steps down.
        }
    }

    /**
     * Kills the primary's process, a crash (`kill -9` in the cluster's container, which [CONTAINER] names); the
     * cluster's supervisor starts it again on its data.
     */
    private fun crashPrimary() {
        val port = checkNotNull(hello().getString("primary")).substringAfterLast(':')
        dockerExec("The primary on $port was not killed", "sh", "-c", "kill -9 \$(cat /data/cluster/rs0-$port.pid)")
    }

    private fun hello(): Document = admin.runCommand(Document("hello", 1))

    private suspend fun awaitPrimary() = withTimeout(ELECTION_TIMEOUT) {
        while (runCatching { hello().getBoolean("isWritablePrimary") }.getOrNull() != true) delay(POLL_MS)
    }

    /** Waits until all three members are up, so the next test starts from a full set. */
    private fun awaitHealthy() = runBlocking {
        withTimeout(ELECTION_TIMEOUT * 2) {
            while (true) {
                val members = runCatching {
                    admin.runCommand(Document("replSetGetStatus", 1)).getList("members", Document::class.java)
                }.getOrNull()
                val up = members?.count { it.getString("stateStr") in setOf("PRIMARY", "SECONDARY") }
                if (up == MEMBERS && members.any { it.getString("stateStr") == "PRIMARY" }) break
                delay(POLL_MS)
            }
        }
    }

    /** Whether [answer] is an append's that wrote nothing, the store being out of reach. */
    private fun unavailable(answer: Any?): Boolean =
        answer is AppendOutcome.Unwritable && answer.cause is StorageUnavailableException

    /** [block] again while the set has no primary yet, as a caller retries an unavailable store. */
    private suspend fun <T> retrying(block: suspend () -> T): T = withTimeout(ELECTION_TIMEOUT) {
        while (true) {
            try {
                val answer = block()
                if (!unavailable(answer)) return@withTimeout answer
                delay(POLL_MS)
            } catch (_: MongoException) {
                delay(POLL_MS)
            } catch (_: StorageUnavailableException) {
                delay(POLL_MS)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun stream(type: AggregateType, id: String) = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = 1,
        commandId = "command-$id",
        requestId = "request-$id",
        commandType = "${type.context}.order.Create",
        commitTime = 1L,
        events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    private companion object {
        const val MEMBERS = 3
        const val DUPLICATE_KEY = 11_000

        /** The system property naming the cluster's container, which cluster.sh sets. */
        const val CONTAINER = "wow-test.mongo.container"
        const val AFTER = "after"
        const val WRITERS = 8
        const val APPENDS = 40
        const val STEP_DOWN_SECONDS = 10

        const val COMMITTED = "committed"
        const val UNCOMMITTED = "uncommitted"
        const val POLL_MS = 100L
        val ELECTION_TIMEOUT = 60.seconds

        /** The append timeout of the rolled-back placeholder's test: its insert's wait, then its placeholder's. */
        val APPEND_TIMEOUT = 3.seconds
        val TAIL_TIMEOUT = 60.seconds
        val DOCKER_EXEC_TIMEOUT = 30.seconds
        const val END_GRACE_MILLIS = 1_000L
        const val FORCE_WAIT_MILLIS = 1_000L
    }
}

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

package me.ahoo.wow.mongo.log

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.event.CommandFailedEvent
import com.mongodb.event.CommandListener
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the driver throws for a stream's insert it retried, against a real server, and how the append answers it
 * (#8079): the error it throws is the last attempt's, unless that one is labelled `NoWritesPerformed`, when the one
 * before it is thrown, so an error that carries the label is the first attempt's and no attempt wrote. These rows hold
 * that to the driver the build resolves, so a driver that throws another of its attempts' errors fails them.
 *
 * A single-node replica set of its own with the server's test commands on, so that `failCommand` fails the stream
 * writes of this class's client (`update` commands, upserts since #8171), named by its application name, as the
 * server would: before it executes them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoAppendRetryTest : MongoLogFixtures() {
    private val mongo = WowContainers.newMongo()
        .withCommand("--replSet", "docker-rs", "--setParameter", "enableTestCommands=1")
        .also { it.start() }
    private val url = mongo.replicaSetUrl

    /** The server as the test drives it: its fail points and the documents a log wrote. */
    private val admin = MongoClients.create(url)

    /** The inserts of the log's client the server failed, and what runs when one fails. */
    private val failed = CopyOnWriteArrayList<CommandFailedEvent>()

    @Volatile
    private var onFailed: () -> Unit = {}

    private val client: MongoClient = MongoClients.create(
        MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(url))
            .applicationName(APP)
            .addCommandListener(object : CommandListener {
                override fun commandFailed(event: CommandFailedEvent) {
                    if (event.commandName != "update") return
                    failed += event
                    onFailed()
                }
            })
            .build(),
    )
    private val contexts = AtomicInteger()

    @AfterAll
    fun close() {
        client.close()
        admin.close()
        mongo.stop()
    }

    /** Fails this class's client's next insert with [code] and [labels]. */
    private fun failNextInsert(code: Int, vararg labels: String) {
        admin.getDatabase("admin").runCommand(
            Document("configureFailPoint", "failCommand")
                .append("mode", Document("times", 1))
                .append(
                    "data",
                    Document("failCommands", listOf("update")).append("appName", APP).append("errorCode", code)
                        .append("errorLabels", labels.toList()),
                ),
        )
    }

    /** A log of one partition of a context of its own, its first stream appended so that the next inserts only it. */
    private fun log(): Pair<MongoEventLog, AggregateType> {
        admin.getDatabase("admin").runCommand(Document("configureFailPoint", "failCommand").append("mode", "off"))
        val context = "retry-${contexts.incrementAndGet()}"
        val order = AggregateType(context, "order")
        val log = MongoEventLog(client, DATABASE, context, 1).also { it.createSchema() }
        runBlocking { log.append(stream("first", 1, aggregate = order)) }
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        failed.clear()
        onFailed = {}
        return log to order
    }

    @Test
    fun `an attempt the server says wrote nothing is thrown with its label`() {
        val (log, order) = log()
        failNextInsert(MongoFailures.UNAUTHORIZED, MongoFailures.NO_WRITES_PERFORMED)
        val refused = stream("refused", 1, aggregate = order)

        val thrown = assertThrows<MongoException> { runBlocking { log.append(refused) } }

        thrown.hasErrorLabel(MongoFailures.NO_WRITES_PERFORMED).assert().isTrue()
        failed.size.assert().isEqualTo(1)
        runBlocking { log.read(refused.ref).toList() }.assert().isEmpty()
    }

    @Test
    fun `a retry that wrote nothing behind an attempt that may have leaves the append unknown`() {
        // The first attempt fails with an error the server labels retryable, and may have been applied; its retry is
        // refused with the label. The driver throws the first attempt's error, which says nothing of what it wrote.
        val (log, order) = log()
        failNextInsert(HOST_UNREACHABLE, RETRYABLE_WRITE_ERROR)
        onFailed = {
            onFailed = {}
            failNextInsert(MongoFailures.UNAUTHORIZED, MongoFailures.NO_WRITES_PERFORMED)
        }
        val retried = stream("retried", 1, aggregate = order)

        val outcome = runBlocking { log.append(retried) }

        failed.map { it.throwable.let { failure -> (failure as MongoException).code } }
            .assert().containsExactly(HOST_UNREACHABLE, MongoFailures.UNAUTHORIZED)
        // Main threw it as the storage's retryable error, and the kernel compensated the command.
        ((outcome as AppendOutcome.Unknown).cause as MongoException).code.assert().isEqualTo(HOST_UNREACHABLE)
        runBlocking { log.read(retried.ref).toList() }.assert().isEmpty()
    }

    @Test
    fun `a first attempt refused for want of a grant is unknown, though nothing was written`() {
        // Worse than main, which threw it: a retry's refusal of an applied first attempt answers the same, so a first
        // attempt's is unknown too, and the kernel, finding no stream at its version, answers the command unknown.
        val (log, order) = log()
        failNextInsert(MongoFailures.UNAUTHORIZED)
        val refused = stream("refused", 1, aggregate = order)

        runBlocking { log.append(refused) }.assert().isInstanceOf(AppendOutcome.Unknown::class.java)

        failed.size.assert().isEqualTo(1)
        runBlocking { log.read(refused.ref).toList() }.assert().isEmpty()
        val gap = admin.getDatabase(DATABASE).getCollection(collection(order.context, order.name))
            .find(Document(MongoEventLog.GAP, Document("\$exists", true))).toList()
            .map { it.getString(MongoEventLog.GAP) }
        gap.assert().contains(MongoEventLog.GAP_UNKNOWN)
    }

    @Test
    fun `a document its collection's validator refuses is thrown`() {
        val (log, order) = log()
        admin.getDatabase(DATABASE).runCommand(
            Document("collMod", collection(order.context, order.name))
                .append("validator", Document("never", Document("\$exists", true)))
                .append("validationAction", "error"),
        )
        val refused = stream("refused", 1, aggregate = order)

        val thrown = assertThrows<MongoException> { runBlocking { log.append(refused) } }

        thrown.code.assert().isEqualTo(MongoFailures.DOCUMENT_VALIDATION_FAILURE)
        runBlocking { log.read(refused.ref).toList() }.assert().isEmpty()
    }

    private companion object {
        const val DATABASE = "wow_v10_retry"

        /** The application name of the log's client, which the fail points match. */
        const val APP = "wow-append-retry"

        /**
         * The server's `HostUnreachable`, which the driver retries on the same server. A `ShutdownInProgress` would mark
         * the server unknown, and the retry fail as it selects one, before it is sent.
         */
        const val HOST_UNREACHABLE = 6

        const val RETRYABLE_WRITE_ERROR = "RetryableWriteError"
    }
}

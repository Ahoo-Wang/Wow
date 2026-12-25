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

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.MongoNodeIsRecoveringException
import com.mongodb.MongoNotPrimaryException
import com.mongodb.MongoSocketOpenException
import com.mongodb.MongoSocketReadException
import com.mongodb.MongoTimeoutException
import com.mongodb.MongoWriteConcernException
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.bulk.WriteConcernError
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import com.mongodb.internal.connection.MongoWriteConcernWithResponseException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.query.MongoSnapshotQueryBackend
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonMaximumSizeExceededException
import org.bson.BsonSerializationException
import org.bson.Document
import org.bson.codecs.configuration.CodecConfigurationException
import org.bson.conversions.Bson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** A transient failure of MongoDB is the SPI's retryable [StorageUnavailableException]; a defect stays the driver's. */
class MongoFailuresTest {
    private val cart = AggregateType("shop", "cart")

    /** A port no server listens on: bound without listening, so no other process takes it while the test runs. */
    private val reserved = Socket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
    private val address = ServerAddress("127.0.0.1", reserved.localPort)

    /** A client of a server nobody runs: every call fails to select a server within a short timeout. */
    private val unreachable: MongoClient = MongoClients.create(
        MongoClientSettings.builder()
            .applyToClusterSettings {
                it.hosts(listOf(address)).serverSelectionTimeout(SELECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            .applyToSocketSettings { it.connectTimeout(SELECTION_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .build(),
    )

    @AfterEach
    fun close() {
        unreachable.close()
        reserved.close()
    }

    @Test
    fun `a socket, a server selection or a primary that failed should be transient`() {
        listOf(
            MongoSocketOpenException("Exception opening socket", address, IOException("Connection refused")),
            MongoSocketReadException("Prematurely reached end of stream", address),
            MongoTimeoutException("Timed out while waiting for a server"),
            MongoNotPrimaryException(BsonDocument(), address),
            MongoNodeIsRecoveringException(BsonDocument(), address),
            MongoException(SHUTDOWN_IN_PROGRESS, "shutdown in progress").apply {
                addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)
            },
            MongoException(SHUTDOWN_IN_PROGRESS, "shutdown in progress").apply { addLabel("RetryableWriteError") },
        ).forEach { failure ->
            MongoFailures.isTransient(failure).assert().describedAs("$failure").isTrue()
            val translated = MongoFailures.translate(failure)
            translated.assert().isInstanceOf(StorageUnavailableException::class.java)
            translated.cause.assert().isSameAs(failure)
            translated.message.assert().isEqualTo("MongoDB is unavailable; retry later.")
        }
    }

    @Test
    fun `a defect should stay the driver's exception`() {
        val duplicate = MongoException(DUPLICATE_KEY, "E11000 duplicate key error")
        MongoFailures.isTransient(duplicate).assert().isFalse()
        MongoFailures.translate(duplicate).assert().isSameAs(duplicate)
    }

    @Test
    fun `a document beyond the size limit should be told from other defects`() {
        // Finding R2.2-2: the stream can never be stored, so it is refused rather than left unknown.
        MongoFailures.isTooLarge(MongoException(BSON_OBJECT_TOO_LARGE, "BSONObj size is invalid")).assert().isTrue()
        // #9191: an upsert whose resulting document exceeds 16 MiB fails with code 17420 instead of 10334.
        MongoFailures.isTooLarge(
            MongoException(UPSERT_TOO_LARGE, "Document to upsert is larger than 16777216"),
        ).assert().isTrue()
        // #10878: an update whose resulting document exceeds 16 MiB fails with code 17419.
        MongoFailures.isTooLarge(
            MongoException(UPDATE_TOO_LARGE, "Resulting document after update is larger than 16777216"),
        ).assert().isTrue()
        MongoFailures.isTooLarge(MongoException(DUPLICATE_KEY, "E11000 duplicate key error")).assert().isFalse()
    }

    @Test
    fun `a refused index hint should be recognized on single and bulk failures`() {
        val hintMessage = "error processing query: planner returned error :: caused by :: " +
            "hint provided does not correspond to an existing index"
        MongoFailures.isHintRefused(MongoException(MongoFailures.BAD_VALUE, hintMessage)).assert().isTrue()
        MongoFailures.isHintRefused(MongoException(MongoFailures.BAD_VALUE, "another bad value")).assert().isFalse()
        val noMessage = mockk<MongoException>()
        every { noMessage.code } returns MongoFailures.BAD_VALUE
        every { noMessage.message } returns null
        MongoFailures.isHintRefused(noMessage).assert().isFalse()
        MongoFailures.isHintRefused(MongoException(DUPLICATE_KEY, hintMessage)).assert().isFalse()

        val bulkHint = MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(MongoFailures.BAD_VALUE, hintMessage, BsonDocument(), 0)),
            null,
            address,
            emptySet(),
        )
        MongoFailures.isHintRefused(bulkHint).assert().isTrue()

        val bulkOther = MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(DUPLICATE_KEY, "E11000 duplicate key error", BsonDocument(), 0)),
            null,
            address,
            emptySet(),
        )
        MongoFailures.isHintRefused(bulkOther).assert().isFalse()
    }

    @Test
    fun `a document the store can never take should be refused as a value, anything else as it is`() {
        val tooLarge = MongoException(MongoFailures.BSON_OBJECT_TOO_LARGE, "too large")
        MongoFailures.refusalOf("the snapshot", tooLarge)!!.cause.assert().isSameAs(tooLarge)
        val upsertTooLarge = MongoException(
            MongoFailures.UPSERT_TOO_LARGE,
            "Document to upsert is larger than 16777216",
        )
        MongoFailures.refusalOf("the snapshot", upsertTooLarge)!!.cause.assert().isSameAs(upsertTooLarge)
        MongoFailures.wroteNothing(upsertTooLarge).assert().isTrue()
        val beyond = BsonMaximumSizeExceededException("beyond")
        MongoFailures.refusalOf("the snapshot", beyond)!!.cause.assert().isSameAs(beyond)
        val notBson = IllegalArgumentException("holds \\u0000")
        MongoFailures.refusalOf("the snapshot", notBson)!!.cause.assert().isSameAs(notBson)
        val refused = StorageRefusedException("refused")
        MongoFailures.refusalOf("the snapshot", refused).assert().isSameAs(refused)
        MongoFailures.refusalOf("the snapshot", MongoException(1, "another")).assert().isNull()
        MongoFailures.refusalOf("the snapshot", IllegalStateException("a defect")).assert().isNull()
        // A write that throws one is refused; one that throws another failure throws it as it is.
        fun failWith(failure: RuntimeException): Nothing = throw failure
        assertThrows<StorageRefusedException> { MongoFailures.refusing("the snapshot") { failWith(beyond) } }
        assertThrows<StorageRefusedException> { MongoFailures.refusing("the snapshot") { failWith(upsertTooLarge) } }
            .cause.assert().isSameAs(upsertTooLarge)
        val other = MongoException(1, "another")
        assertThrows<MongoException> { MongoFailures.refusing("the snapshot") { failWith(other) } }
            .assert().isSameAs(other)
        MongoFailures.refusing("the snapshot") { 1 }.assert().isEqualTo(1)
    }

    @Test
    fun `a bulk write one of whose documents the store can never take should be refused, though its own code is none`() {
        // #10878: the driver gives a bulk write's failure the code -3, the server's codes in its write errors.
        val duplicate = BulkWriteError(DUPLICATE_KEY, "E11000 duplicate key error", BsonDocument(), 0)
        listOf(BSON_OBJECT_TOO_LARGE, UPSERT_TOO_LARGE, UPDATE_TOO_LARGE).forEach { code ->
            val refused = bulkFailure(duplicate, BulkWriteError(code, "too large", BsonDocument(), 1))
            MongoFailures.refusalOf("the stamps", refused)!!.cause.assert().isSameAs(refused)
            // Its other documents may be written: never taken as a write that applied nothing.
            MongoFailures.wroteNothing(refused).assert().isFalse()
        }
        MongoFailures.refusalOf("the stamps", bulkFailure(duplicate)).assert().isNull()
    }

    private fun bulkFailure(vararg errors: BulkWriteError) =
        MongoBulkWriteException(BulkWriteResult.unacknowledged(), errors.toList(), null, address, emptySet())

    @Test
    fun `the request id lookup on an unreachable server should throw the retryable error (C1 F2)`() {
        val log = MongoEventLog(
            unreachable.answeringHello(),
            "wow",
            "shop",
            partitions = 1,
            dispatcher = Dispatchers.IO,
            options = MongoEventLogOptions(sharding = UNSHARDED),
        )
        assertThrows<StorageUnavailableException> {
            runBlocking { log.findByRequestId(cart, "tenant", "request-1") }
        }.causes().filterIsInstance<MongoTimeoutException>().assert().isNotEmpty()
    }

    @Test
    fun `a snapshot load on an unreachable server should throw the retryable error`() {
        val store = MongoSnapshotStore(unreachable, "wow", "shop", dispatcher = Dispatchers.IO, sharding = UNSHARDED)
        assertThrows<StorageUnavailableException> {
            runBlocking { store.load(cart.ref("tenant", "cart-1")) }
        }.causes().filterIsInstance<MongoTimeoutException>().assert().isNotEmpty()
    }

    @Test
    fun `a snapshot query whose server went away should throw the retryable error, a defect as it is`() {
        val reset = MongoSocketReadException("Prematurely reached end of stream", address)
        assertThrows<StorageUnavailableException> {
            MongoSnapshotQueryBackend.timed(null) { throw reset }
        }.cause.assert().isSameAs(reset)
        val duplicate = MongoException(DUPLICATE_KEY, "E11000 duplicate key error")
        assertThrows<MongoException> {
            MongoSnapshotQueryBackend.timed(null) { throw duplicate }
        }.assert().isSameAs(duplicate)
    }

    @Test
    fun `the leases, checkpoints, ledger and timers on an unreachable server should throw the retryable error`() {
        // Review A.5: they ran on withContext, so a server that could not be selected stayed the driver's exception.
        val calls: List<suspend () -> Any?> = listOf(
            { MongoLeaseStore(unreachable, "wow", dispatcher = Dispatchers.IO).owners(LeaseGroup.of("", "shop")) },
            { MongoCheckpointStore(unreachable, "wow", Dispatchers.IO).loadCheckpoint(SHOP, "projection", 0) },
            {
                MongoFailureLedger(unreachable, "wow", dispatcher = Dispatchers.IO)
                    .parked(SubscriptionId("shop", "projection"), cart.ref("t", "c"))
            },
            {
                MongoTimerStore(
                    unreachable,
                    "wow",
                    "shop",
                    4,
                    Dispatchers.IO,
                    sharding = UNSHARDED
                ).find(cart.ref("t", "c"), "remind")
            },
        )
        calls.forEach { call ->
            assertThrows<StorageUnavailableException> { runBlocking { call() } }
                .causes().filterIsInstance<MongoTimeoutException>().assert().isNotEmpty()
        }
    }

    @Test
    fun `a write may have landed after a timeout, a failed socket or an unconfirmed write concern, not after an answer`() {
        // Finding A2-6, decision D271: an insert whose result is unknown leaves the outcome unknown. A write concern
        // a stepping-down primary interrupted applied the write there (covered by the failover test).
        val interrupted = MongoNodeIsRecoveringException(
            BsonDocument("code", BsonInt32(INTERRUPTED_DUE_TO_REPL_STATE_CHANGE)),
            address,
        )
        listOf(
            MongoTimeoutException("Timed out while waiting for a server"),
            MongoSocketReadException("Prematurely reached end of stream", address),
            MongoExecutionTimeoutException(MAX_TIME_EXPIRED, "operation exceeded time limit"),
            MongoWriteConcernException(
                WriteConcernError(
                    INTERRUPTED_DUE_TO_REPL_STATE_CHANGE,
                    "",
                    "operation was interrupted",
                    BsonDocument()
                ),
                address,
            ),
            MongoWriteConcernWithResponseException(interrupted, BsonDocument()),
        ).forEach { MongoFailures.isWriteUnknown(it).assert().describedAs("$it").isTrue() }
        listOf(
            MongoException(DUPLICATE_KEY, "E11000 duplicate key error"),
            MongoException(WRITE_CONFLICT, "WriteConflict"),
        ).forEach { MongoFailures.isWriteUnknown(it).assert().describedAs("$it").isFalse() }
    }

    @Test
    fun `only a failure that surely applied nothing is answered as having written nothing`() {
        // #8079: a retry's answer hides the attempts before it, so the list is what surely wrote nothing.
        val labelled = MongoException(UNAUTHORIZED, "not authorized").apply {
            addLabel(MongoFailures.NO_WRITES_PERFORMED)
        }
        listOf(
            labelled,
            MongoException(BSON_OBJECT_TOO_LARGE, "BSONObj size is invalid"),
            MongoException(MongoFailures.DOCUMENT_VALIDATION_FAILURE, "Document failed validation"),
            BsonMaximumSizeExceededException("Payload document size is larger than maximum"),
            CodecConfigurationException("Can't find a codec for class java.lang.Object."),
            IllegalStateException("state should be: open"),
            IllegalStateException("state should be: server session pool is open"),
        ).forEach { MongoFailures.wroteNothing(it).assert().describedAs("$it").isTrue() }
        listOf(
            MongoException(UNAUTHORIZED, "not authorized"),
            MongoNotPrimaryException(BsonDocument("code", BsonInt32(NOT_WRITABLE_PRIMARY)), address),
            MongoNodeIsRecoveringException(BsonDocument("code", BsonInt32(SHUTDOWN_IN_PROGRESS)), address),
            MongoException(WRITE_CONFLICT, "WriteConflict").apply { addLabel("RetryableWriteError") },
            MongoSocketReadException("Prematurely reached end of stream", address),
            MongoTimeoutException("Timed out while waiting for a server"),
            // No MongoException, and nothing says it came before the send: one decoding the reply comes after the write.
            BsonSerializationException("Detected unknown BSON type"),
            IllegalStateException("a defect"),
            IllegalArgumentException("a defect"),
        ).forEach { MongoFailures.wroteNothing(it).assert().describedAs("$it").isFalse() }
    }

    @Test
    fun `an append to an unreachable server should answer the retryable error, never append`() {
        // Nothing reached the store: the command is answered as unavailable, not unknown (finding A2-6).
        val log = MongoEventLog(
            unreachable.answeringHello(),
            "wow",
            "shop",
            1,
            Dispatchers.IO,
            MongoEventLogOptions(sharding = UNSHARDED),
        )
        runBlocking { log.append(stream()) }.unavailable()
    }

    /** The failure of an append that surely wrote nothing: the retryable error, answered where a read throws it. */
    private fun AppendOutcome.unavailable(): StorageUnavailableException =
        (this as AppendOutcome.Unwritable).cause as StorageUnavailableException

    @Test
    fun `every store on a closed client should fail with the retryable error`() {
        // A node shutting down closes its client while calls still reach its stores (a rolling restart). The driver
        // refuses each before it selects a server, with an IllegalStateException, no MongoException (#6747): the call
        // wrote nothing, and is answered as unavailable, so its caller retries, on another node once this one stopped.
        val settings = MongoClientSettings.builder().applyToClusterSettings { it.hosts(listOf(address)) }.build()
        val closed = MongoClients.create(settings).also { it.close() }
        val log = MongoEventLog(
            closed.answeringHello(),
            "wow",
            "shop",
            1,
            Dispatchers.IO,
            MongoEventLogOptions(sharding = UNSHARDED),
        )
        val ref = cart.ref("t", "c-1")
        val emails = ReservationScope.of(cart, "t", "email")
        val calls: Map<String, suspend () -> Any?> = mapOf(
            "an append" to { throw log.append(stream()).unavailable() },
            "a group" to {
                throw log.appendAll(listOf(Append.of(stream()), Append.of(stream("c-2")))).map { it.unavailable() }.last()
            },
            "a read of the log" to { log.read(ref).toList() },
            "a head" to { log.head(0) },
            "a snapshot load" to {
                MongoSnapshotStore(closed, "wow", "shop", dispatcher = Dispatchers.IO, sharding = UNSHARDED).load(ref)
            },
            "the leases" to { MongoLeaseStore(closed, "wow", dispatcher = Dispatchers.IO).owners(LeaseGroup.of("", "shop")) },
            "the checkpoints" to { MongoCheckpointStore(closed, "wow", Dispatchers.IO).loadCheckpoint(SHOP, "projection", 0) },
            "the ledger" to {
                MongoFailureLedger(closed, "wow", dispatcher = Dispatchers.IO)
                    .parked(SubscriptionId("shop", "projection"), ref)
            },
            "the timers" to {
                MongoTimerStore(closed, "wow", "shop", 4, Dispatchers.IO, sharding = UNSHARDED).find(ref, "remind")
            },
            "the reservations" to {
                MongoReservationStore(closed, "wow", dispatcher = Dispatchers.IO, sharding = UNSHARDED)
                    .read(emails, emails.digestOf("a@b"))
            },
            "a query" to {
                MongoSnapshotQueryBackend.timed(null) { closed.getDatabase("wow").getCollection("snapshots").find().first() }
            },
        )
        calls.forEach { (call, run) ->
            val failure = assertThrows<StorageUnavailableException>(call) { runBlocking { run() } }
            failure.causes().filterIsInstance<IllegalStateException>().map { it.message }.assert()
                .describedAs(call).contains("state should be: open")
        }
        // Any other IllegalStateException stays as it is, the driver's other state checks too: a defect, not an outage.
        listOf("a defect", "state should be: in transaction", "state should be: unopened").forEach { message ->
            val defect = IllegalStateException(message)
            MongoFailures.translate(defect).assert().describedAs(message).isSameAs(defect)
        }
    }

    /** Answers the startup `hello` probe for [MongoEventLog] while routing every store operation to this client. */
    private fun MongoClient.answeringHello(): MongoClient {
        val admin: MongoDatabase = mockk {
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { runCommand(any<Bson>()) } returns Document("setName", "rs0")
        }
        return object : MongoClient by this {
            override fun getDatabase(databaseName: String): MongoDatabase =
                if (databaseName == "admin") admin else this@answeringHello.getDatabase(databaseName)
        }
    }

    private fun stream(id: String = "c-1") = EventStreamRecord.of(
        cart.ref("t", id),
        1,
        "command-1",
        "request-1",
        "shop.cart.Add",
        0L,
        listOf(EventRecord.of("shop.cart.Added", 1, "{}")),
        Scope.NONE,
    )

    private companion object {
        /** Not sharded: a store that may shard asks the server as it is built, which fails on this one. */
        val UNSHARDED = MongoSharding.NONE

        /** The checkpoint group the checkpoint store's calls name. */
        val SHOP = CheckpointGroup.of(LeaseGroup.of("svc", "shop"))

        const val MAX_TIME_EXPIRED = 50
        const val INTERRUPTED_DUE_TO_REPL_STATE_CHANGE = 11602
        const val WRITE_CONFLICT = 112
        const val SELECTION_TIMEOUT_MS = 200L
        const val SHUTDOWN_IN_PROGRESS = 91
        const val UNAUTHORIZED = 13
        const val NOT_WRITABLE_PRIMARY = 10107
        const val DUPLICATE_KEY = 11000
        const val BSON_OBJECT_TOO_LARGE = 10334
        const val UPSERT_TOO_LARGE = 17420
        const val UPDATE_TOO_LARGE = 17419
    }

    @Test
    fun `a read its caller did not give up on fails as the driver's failure translates`() {
        val failure = assertThrows<StorageUnavailableException> {
            runBlocking {
                Dispatchers.IO.mongoRead<Unit> {
                    throw MongoSocketReadException("The server closed the connection.", ServerAddress())
                }
            }
        }
        failure.causes().any { it is MongoSocketReadException }.assert().isTrue()
    }

    @Test
    fun `mongoRead turns a translated exception thrown while interrupted into cancellation (#10642)`() {
        val unavailable = StorageUnavailableException("translated while interrupted")
        assertThrows<CancellationException> {
            runBlocking {
                VirtualThreads.dispatcher.mongoRead {
                    Thread.currentThread().interrupt()
                    throw unavailable
                }
            }
        }
        assertThrows<StorageUnavailableException> {
            runBlocking { VirtualThreads.dispatcher.mongoRead { throw unavailable } }
        }.causes().assert().contains(unavailable)
    }
}

/** This throwable and its causes: a coroutine may rethrow a copy of what was thrown, with it as the cause. */
internal fun Throwable.causes(): List<Throwable> = generateSequence(this) { it.cause }.toList()

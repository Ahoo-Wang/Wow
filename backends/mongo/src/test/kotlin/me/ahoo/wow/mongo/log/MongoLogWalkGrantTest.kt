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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoCommandException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.MongoNotPrimaryException
import com.mongodb.MongoOperationTimeoutException
import com.mongodb.MongoSocketReadException
import com.mongodb.ServerAddress
import com.mongodb.client.MongoCollection
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import me.ahoo.test.asserts.assert
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #7332: the update that verifies a store's account may record the access walks, writing nothing: an `Unauthorized`
 * refusal is thrown naming the registry, the grant and the types; any other failure of the store as it is, a transient
 * one only after a few attempts (#11546). The authenticated container test (`MongoLogRegistryGrantTest`) holds the
 * refusal against a real server.
 */
class MongoLogWalkGrantTest {
    private val walks = mockk<MongoCollection<Document>>()
    private val orders = mockk<MongoCollection<Document>>()
    private val collections = mockk<MongoLogCollections> {
        every { unensuredLogOf("order") } returns orders
        every { logNameOf("order") } returns "wow_log__shop__order"
    }

    /** The waits before a probe was sent again, in order: recorded, never slept. */
    private val delays = mutableListOf<Duration>()
    private val access = accessOf { delays += it }

    private fun accessOf(attempts: Int = 4, sleep: (Duration) -> Unit) = MongoLogAccess(
        mockk(),
        standalone = true,
        Dispatchers.Unconfined,
        collections,
        mockk(),
        walks,
        1,
        grantProbeAttempts = attempts,
        sleep = sleep,
    )

    private fun failure(code: Int, message: String) = MongoCommandException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(code)).append("errmsg", BsonString(message)),
        ServerAddress(),
    )

    @Test
    fun `an Unauthorized update is refused naming the registry, the grant and the types`() {
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws failure(UNAUTHORIZED, "not authorized")
        assertThrows<IllegalStateException> { access.verifyWalkGrant("shop", listOf("order", "cart")) }.message!!
            .assert()
            .startsWith("This store's account may not update the registry wow_log_aggregate")
            .contains("where the access walks of [shop.order, shop.cart] record their claim")
            .endsWith("Grant the store's account update on wow_log_aggregate.")
    }

    @Test
    fun `any other failure of the update is thrown as it is, and a node that walks nothing verifies nothing`() {
        val timedOut = failure(MAX_TIME_EXPIRED, "operation exceeded time limit")
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws timedOut
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(timedOut)
        // No type to verify: no update, which the mock would refuse.
        access.verifyWalkGrant("shop", emptyList())
    }

    @Test
    fun `an Unauthorized update of a walked type's log collection is refused naming the collection (#7474)`() {
        every { walks.updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throws failure(UNAUTHORIZED, "not authorized")
        assertThrows<IllegalStateException> { access.verifyWalkGrant("shop", listOf("order")) }.message!!
            .assert()
            .startsWith("This store's account may not update the log collection wow_log__shop__order")
            .contains("where the access walk of shop.order and the subscription wow.access stamp its streams")
            .endsWith("update on wow_log__shop__order, as on every log collection of the context.")
        val timedOut = failure(MAX_TIME_EXPIRED, "operation exceeded time limit")
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throws timedOut
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(timedOut)
    }

    @Test
    fun `verifyWalkGrant retries transient network, election, and timeout failures and succeeds when recovered (#11546)`() {
        val transientFailures = listOf(
            MongoSocketReadException("Prematurely reached end of stream", ServerAddress()),
            MongoNotPrimaryException(BsonDocument("code", BsonInt32(NOT_WRITABLE_PRIMARY)), ServerAddress()),
            MongoOperationTimeoutException("operation timed out"),
            MongoExecutionTimeoutException(MAX_TIME_EXPIRED, "operation exceeded time limit"),
        ) + TRANSIENT_CODES.map { failure(it, "code $it") } +
            listOf("RetryableWriteError", "TransientTransactionError", "ResetPool", "RetryableError").map { label ->
                failure(BAD_VALUE, label).apply { addLabel(label) }
            }
        transientFailures.forEach { transient ->
            delays.clear()
            every { walks.updateOne(any<Bson>(), any<Bson>()) } throws transient andThenThrows transient andThen
                UpdateResult.acknowledged(0, 0, null)
            every { orders.updateOne(any<Bson>(), any<Bson>()) } throws transient andThen
                UpdateResult.acknowledged(0, 0, null)
            access.verifyWalkGrant("shop", listOf("order"))
            // Two waits for the registry's probe, then one for the log collection's, whose backoff starts anew.
            delays.assert().describedAs("$transient")
                .containsExactly(100.milliseconds, 200.milliseconds, 100.milliseconds)
        }
    }

    @Test
    fun `a probe that stays transient is given up after its attempts, with its last failure (#11546)`() {
        val failures = List(4) { failure(HOST_UNREACHABLE, "HostUnreachable $it") }
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throwsMany failures
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(failures.last())
        verify(exactly = 4) { walks.updateOne(any<Bson>(), any<Bson>()) }
        delays.assert().containsExactly(100.milliseconds, 200.milliseconds, 400.milliseconds)

        delays.clear()
        every { walks.updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throwsMany failures
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(failures.last())
        verify(exactly = 4) { orders.updateOne(any<Bson>(), any<Bson>()) }
        delays.assert().containsExactly(100.milliseconds, 200.milliseconds, 400.milliseconds)
    }

    @Test
    fun `the backoff doubles up to a second, and one attempt never waits (#11546)`() {
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws failure(HOST_UNREACHABLE, "HostUnreachable")
        assertThrows<MongoCommandException> {
            accessOf(attempts = 7) { delays += it }.verifyWalkGrant("shop", listOf("order"))
        }
        delays.assert().containsExactly(
            100.milliseconds,
            200.milliseconds,
            400.milliseconds,
            800.milliseconds,
            1.seconds,
            1.seconds,
        )

        delays.clear()
        assertThrows<MongoCommandException> {
            accessOf(attempts = 1) { delays += it }.verifyWalkGrant("shop", listOf("order"))
        }
        delays.assert().isEmpty()
        assertThrows<IllegalArgumentException> { accessOf(attempts = 0) { delays += it } }
    }

    @Test
    fun `verifyWalkGrant fails fast without retrying on Unauthorized (#11546)`() {
        // A label that says to retry changes nothing: the refusal is the probe's answer.
        val refused = failure(UNAUTHORIZED, "not authorized").apply { addLabel("RetryableWriteError") }
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws refused
        assertThrows<IllegalStateException> { access.verifyWalkGrant("shop", listOf("order")) }.cause.assert()
            .isSameAs(refused)
        verify(exactly = 1) { walks.updateOne(any<Bson>(), any<Bson>()) }

        every { walks.updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throws refused
        assertThrows<IllegalStateException> { access.verifyWalkGrant("shop", listOf("order")) }.cause.assert()
            .isSameAs(refused)
        verify(exactly = 1) { orders.updateOne(any<Bson>(), any<Bson>()) }
        delays.assert().isEmpty()
    }

    @Test
    fun `a failure that does not pass is thrown at once (#11546)`() {
        val badValue = failure(BAD_VALUE, "BadValue")
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws badValue
        assertThrows<MongoCommandException> { access.verifyWalkGrant("shop", listOf("order")) }.assert()
            .isSameAs(badValue)
        verify(exactly = 1) { walks.updateOne(any<Bson>(), any<Bson>()) }
        delays.assert().isEmpty()
    }

    @Test
    fun `an interrupted wait gives up with the probe's failure and keeps the thread interrupted (#11546)`() {
        val unreachable = failure(HOST_UNREACHABLE, "HostUnreachable")
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws unreachable
        val interrupted = accessOf { throw InterruptedException("stopping") }
        try {
            assertThrows<MongoCommandException> { interrupted.verifyWalkGrant("shop", listOf("order")) }.assert()
                .isSameAs(unreachable)
        } finally {
            // Read and cleared, so that the next test's thread is not interrupted.
            Thread.interrupted().assert().isTrue()
        }
        verify(exactly = 1) { walks.updateOne(any<Bson>(), any<Bson>()) }
    }

    @Test
    fun `each retry warns of its collection, attempt and wait, without the driver's message (#11546)`() {
        val unreachable = failure(HOST_UNREACHABLE, "lsid and maxTimeMS of the command")
        val answered = UpdateResult.acknowledged(0, 0, null)
        every { walks.updateOne(any<Bson>(), any<Bson>()) } throws unreachable andThen answered
        every { orders.updateOne(any<Bson>(), any<Bson>()) } throws unreachable andThen answered

        val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            access.verifyWalkGrant("shop", listOf("order"))
        } finally {
            logger.detachAppender(lines)
        }

        val warnings = lines.list.filter { it.level == Level.WARN }
        warnings.map { it.formattedMessage }.assert().hasSize(2)
            .allMatch { "code 6" in it && "attempt 1 of 4" in it && "100ms" in it }
            .noneMatch { "lsid" in it || "maxTimeMS" in it }
        warnings.first().formattedMessage.assert().contains("wow_log_aggregate")
        warnings.last().formattedMessage.assert().contains("wow_log__shop__order")
        warnings.forEach { it.throwableProxy.assert().isNull() }
    }

    private companion object {
        const val BAD_VALUE = 2
        const val UNAUTHORIZED = 13
        const val MAX_TIME_EXPIRED = 50
        const val HOST_UNREACHABLE = 6
        const val NOT_WRITABLE_PRIMARY = 10107

        /** The codes a plain command's failure is sent again for, each as the server gives it. */
        val TRANSIENT_CODES = listOf(6, 7, 50, 89, 91, 189, 262, 9001, 10107, 11600, 11602, 13435, 13436)
    }
}

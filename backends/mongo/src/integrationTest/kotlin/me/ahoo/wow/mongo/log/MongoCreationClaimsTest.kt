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

import com.mongodb.MongoInterruptedException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.CreationClaim
import org.bson.Document
import org.bson.codecs.configuration.CodecRegistry
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A claim stores the time it was first made, `claimed_at` (#8550). */
class MongoCreationClaimsTest {
    @Test
    fun `a claim should store the node's time of its first claim as a date, which a later claim keeps`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("claims")
            val log = MongoLogFixture.log(1, context, aggregates = listOf("order"))
            val type = AggregateType(context, "order")
            val claims = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(MongoNames.of("wow_claim", context, "order"))
            val before = Date()
            log.claimCreation(type, "tenant", "request", CreationClaim.of("a", Scope.NONE))
            val after = Date()
            val first = claimedAt(claims.find(Filters.eq("request_id", "request")).single())
            first.assert().isBetween(before, after)

            delay(5.milliseconds)
            log.claimCreation(type, "tenant", "request", CreationClaim.of("b", Scope.NONE)).aggregateId.assert()
                .isEqualTo("a")
            claimedAt(claims.find(Filters.eq("request_id", "request")).single()).assert().isEqualTo(first)
        }

    @Test
    fun `hasCreationClaims reads majority existence without creating collections and rejects wrong context or format`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("has_claims")
            val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            val order = AggregateType(context, "order")
            val cart = AggregateType(context, "cart")
            val log = MongoLogFixture.log(2, context)

            // Neither log nor claim collection exists yet; checking under any DDL returns false and creates nothing.
            Ddl.entries.forEach { ddl ->
                val reader = MongoEventLog(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    context,
                    2,
                    options = MongoEventLogOptions(ddl = ddl),
                )
                reader.hasCreationClaims(order).assert().describedAs("$ddl before claim").isFalse()
            }
            val names = database.listCollectionNames().toList()
            names.assert().doesNotContain(MongoNames.of("wow_log", context, "order"))
            names.assert().doesNotContain(MongoNames.of("wow_claim", context, "order"))

            // Another context is refused.
            val elsewhere = AggregateType("${context}_other", "order")
            assertThrownBy<IllegalArgumentException> { runBlocking { log.hasCreationClaims(elsewhere) } }
                .hasMessage("$elsewhere is not in context $context.")

            // After claiming one creation for order, every reader sees true for order and false for cart.
            log.claimCreation(order, "tenant", "r-1", CreationClaim.of("o-1", Scope("alice")))
            Ddl.entries.forEach { ddl ->
                val reader = MongoEventLog(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    context,
                    2,
                    options = MongoEventLogOptions(ddl = ddl),
                )
                reader.hasCreationClaims(order).assert().describedAs("$ddl after claim").isTrue()
                reader.hasCreationClaims(cart).assert().describedAs("$ddl unclaimed cart").isFalse()
            }

            // A claims collection recorded in another format version is refused under every DDL.
            val claimsName = MongoNames.of("wow_claim", context, "order")
            database.getCollection(MongoFormat.COLLECTION)
                .updateOne(Filters.eq("_id", claimsName), Updates.inc("version", 1))
            Ddl.entries.forEach { ddl ->
                val reader = MongoEventLog(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    context,
                    2,
                    options = MongoEventLogOptions(ddl = ddl),
                )
                assertThrownBy<IllegalStateException> { runBlocking { reader.hasCreationClaims(order) } }
                    .hasMessageContaining("$claimsName is stored in format 2")
            }
        }

    @Test
    fun `hasCreationClaims refuses colliding aggregate names registered under the same collection`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("claims_collision")
            val log = MongoLogFixture.log(1, context)
            val dashed = AggregateType(context, "order-item")
            val underscored = AggregateType(context, "order_item")

            log.claimCreation(dashed, "tenant", "r-1", CreationClaim.of("o-1", Scope.NONE))
            log.hasCreationClaims(dashed).assert().isTrue()

            val reader = MongoEventLog(
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
                context,
                1,
                options = MongoEventLogOptions(ddl = Ddl.NONE),
            )
            assertThrownBy<IllegalStateException> { runBlocking { reader.hasCreationClaims(underscored) } }
                .hasMessageContaining("order-item")
        }

    @Test
    fun `hasCreationClaims interrupts a blocked driver read when the caller times out`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("claims_interrupt")
        val order = AggregateType(context, "order")
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val release = CountDownLatch(1)
        val client = blockingClaimsClient(MongoLogFixture.client, entered, interrupted, release)
        val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1)
        try {
            val elapsedStart = System.nanoTime()
            val result = withTimeoutOrNull(200.milliseconds) { log.hasCreationClaims(order) }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - elapsedStart)
            result.assert().isNull()
            entered.await(2, TimeUnit.SECONDS).assert().isTrue()
            interrupted.get().assert().isTrue()
            elapsedMs.assert().isLessThan(5.seconds.inWholeMilliseconds)
        } finally {
            release.countDown()
        }
    }

    private fun blockingClaimsClient(
        real: MongoClient,
        entered: CountDownLatch,
        interrupted: AtomicBoolean,
        release: CountDownLatch,
    ): MongoClient = object : MongoClient by real {
        override fun getDatabase(databaseName: String): MongoDatabase =
            blockingClaimsDatabase(real.getDatabase(databaseName), entered, interrupted, release)
    }

    private fun blockingClaimsDatabase(
        real: MongoDatabase,
        entered: CountDownLatch,
        interrupted: AtomicBoolean,
        release: CountDownLatch,
    ): MongoDatabase = object : MongoDatabase by real {
        override fun withCodecRegistry(codecRegistry: CodecRegistry): MongoDatabase =
            blockingClaimsDatabase(real.withCodecRegistry(codecRegistry), entered, interrupted, release)

        override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoDatabase =
            blockingClaimsDatabase(real.withTimeout(timeout, timeUnit), entered, interrupted, release)

        override fun withWriteConcern(writeConcern: WriteConcern): MongoDatabase =
            blockingClaimsDatabase(real.withWriteConcern(writeConcern), entered, interrupted, release)

        override fun withReadPreference(readPreference: ReadPreference): MongoDatabase =
            blockingClaimsDatabase(real.withReadPreference(readPreference), entered, interrupted, release)

        override fun withReadConcern(readConcern: ReadConcern): MongoDatabase =
            blockingClaimsDatabase(real.withReadConcern(readConcern), entered, interrupted, release)

        override fun getCollection(collectionName: String): MongoCollection<Document> {
            val collection = real.getCollection(collectionName)
            return if (collectionName.startsWith("wow_claim__")) {
                blockingClaimsCollection(collection, entered, interrupted, release)
            } else {
                collection
            }
        }
    }

    private fun blockingClaimsCollection(
        real: MongoCollection<Document>,
        entered: CountDownLatch,
        interrupted: AtomicBoolean,
        release: CountDownLatch,
    ): MongoCollection<Document> = object : MongoCollection<Document> by real {
        override fun withReadConcern(readConcern: ReadConcern): MongoCollection<Document> =
            blockingClaimsCollection(real.withReadConcern(readConcern), entered, interrupted, release)

        override fun find(): FindIterable<Document> =
            blockingFirstIterable(real.find(), entered, interrupted, release)
    }

    @Suppress("UNCHECKED_CAST")
    private fun blockingFirstIterable(
        real: FindIterable<Document>,
        entered: CountDownLatch,
        interrupted: AtomicBoolean,
        release: CountDownLatch,
    ): FindIterable<Document> {
        lateinit var wrapped: FindIterable<Document>
        wrapped = Proxy.newProxyInstance(
            FindIterable::class.java.classLoader,
            arrayOf(FindIterable::class.java),
        ) { _, method, args ->
            if (method.name == "first" && args.isNullOrEmpty()) {
                entered.countDown()
                try {
                    release.await()
                } catch (ex: InterruptedException) {
                    interrupted.set(true)
                    Thread.currentThread().interrupt()
                    throw MongoInterruptedException("interrupted", ex)
                }
                null
            } else {
                try {
                    val result = method.invoke(real, *(args ?: emptyArray()))
                    if (result === real) wrapped else result
                } catch (target: InvocationTargetException) {
                    throw target.targetException
                }
            }
        } as FindIterable<Document>
        return wrapped
    }

    /** The claim's `claimed_at`, which must be a BSON date. */
    private fun claimedAt(claim: Document): Date {
        claim["claimed_at"].assert().isInstanceOf(Date::class.java)
        return claim.getDate("claimed_at")
    }
}

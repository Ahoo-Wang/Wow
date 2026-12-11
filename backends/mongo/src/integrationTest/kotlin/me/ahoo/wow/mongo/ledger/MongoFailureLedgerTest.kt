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

package me.ahoo.wow.mongo.ledger

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.tck.ledger.FailureLedgerSpec
import org.bson.Document
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

class MongoFailureLedgerTest : FailureLedgerSpec() {
    override fun createLedger(): FailureLedger = ledger()

    private fun ledger(collection: String = "wow_failure_ledger", service: String = "") =
        MongoFailureLedger(MongoLogFixture.client, MongoLogFixture.DATABASE, collection, service = service)
            .also { it.createSchema() }

    @Test
    fun `creating the schema twice is harmless`() {
        ledger("ledger_twice")
        ledger("ledger_twice")
    }

    @Test
    fun `a ledger collection without a format record is refused`() {
        // Finding A2-13: the old layout was accepted silently.
        MongoLogFixture.createUnrecorded("ledger_unrecorded")
        assertThrownBy<IllegalStateException> { ledger("ledger_unrecorded") }
        // Under validate too, as a collection Wow did not record, not as one that does not exist.
        MongoLogFixture.createUnrecorded("ledger_unrecorded_validated")
        assertThrownBy<IllegalStateException> {
            MongoFailureLedger(
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
                "ledger_unrecorded_validated",
                ddl = Ddl.VALIDATE,
            ).createSchema()
        }.message().contains("exists without a format record")
        ledger("ledger_bumped")
        MongoLogFixture.bumpFormat("ledger_bumped")
        assertThrownBy<IllegalStateException> { ledger("ledger_bumped") }
    }

    @Test
    fun `services sharing a database see and resolve their own entries only`(): Unit = runBlocking {
        // Finding A2-13: the key had no service, so one service resolved another's parked entry.
        val orders = ledger("ledger_shared", service = "orders")
        val billing = ledger("ledger_shared", service = "billing")
        val subscription = SubscriptionId("shared", "projection-" + System.nanoTime())
        val ref = AggregateType("shared", "order").ref("t", "a")
        orders.park(ParkedAggregate(subscription, ref, 0, 3, "boom", 7)).assert().isTrue()
        billing.parked(subscription, ref).assert().isNull()
        billing.list(subscription).assert().isEmpty()
        billing.resolveAnywhere(subscription, ref).assert().isNull()
        billing.park(ParkedAggregate(subscription, ref, 0, 5, "other", 8)).assert().isTrue()
        orders.parked(subscription, ref)!!.fromVersion.assert().isEqualTo(3)
        orders.list(subscription, after = AggregateType("shared", "a").ref("t", "a")).size.assert().isEqualTo(1)
        orders.resolveAnywhere(subscription, ref)!!.reason.assert().isEqualTo("boom")
        billing.parked(subscription, ref)!!.reason.assert().isEqualTo("other")
    }

    @Test
    fun `a ledger collection recorded in another format is refused`() {
        ledger("ledger_other_format")
        MongoLogFixture.bumpFormat("ledger_other_format")
        assertThrownBy<IllegalStateException> { ledger("ledger_other_format") }
            .message().contains("format 2", "format 1")
    }

    @Test
    fun `the start of the last retry is stored as last_retry_at`(): Unit = runBlocking {
        val ledger = ledger("ledger_last_retry_at")
        val subscription = SubscriptionId("ledger", "last-retry-" + System.nanoTime())
        val ref = AggregateType("ledger", "order").ref("tenant", "a")
        ledger.park(ParkedAggregate(subscription, ref, 0, 1, "failed", 7)).assert().isTrue()
        ledger.amend(subscription, ref, ParkedAmendment.ClaimRetry(0, 42))!!.lastRetryAt.assert().isEqualTo(42L)
        val stored = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection("ledger_last_retry_at")
            .find(Document("subscription", subscription.name))
            .first()!!
        stored.getLong("last_retry_at").assert().isEqualTo(42L)
        stored.containsKey("retry_at").assert().isFalse()
    }

    @Test
    fun `a later version's mark and request should survive a generic amendment, warned of once each`(): Unit =
        runBlocking {
            val collection = "ledger_later_values"
            val ledger = ledger(collection)
            val subscription = SubscriptionId("ledger", "later-" + System.nanoTime())
            val ref = AggregateType("ledger", "order").ref("t", "later")
            ledger.park(ParkedAggregate(subscription, ref, 0, 3, "boom", 7)).assert().isTrue()
            val stored = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection)
            stored.updateMany(
                Filters.eq("subscription", subscription.name),
                Updates.combine(Updates.set("recoverable", "later-mark"), Updates.set("request", "later-request")),
            ).modifiedCount.assert().isEqualTo(1)

            val read = ledger.parked(subscription, ref)!!
            read.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            read.request.assert().isNull()
            read.unknownRequest.assert().isEqualTo("later-request")
            ledger.list(subscription).single().let {
                it.request.assert().isNull()
                it.unknownRequest.assert().isEqualTo("later-request")
            }
            MongoFailureLedger.unknown.seen.assert().contains("recoverable=later-mark", "request=later-request")
            // Each warned of once: a later read finds it warned already.
            MongoFailureLedger.unknown.warn("request", "later-request").assert().isFalse()

            // The generic path writes the entry back whole, under the revision read: both values are kept.
            ledger.amend(subscription, ref, ParkedAmendment.ApplyRetrySpec(null)).assert().isNotNull()
            val document = stored.find(Filters.eq("subscription", subscription.name)).single()
            document.getString("recoverable").assert().isEqualTo("later-mark")
            document.getString("request").assert().isEqualTo("later-request")
        }

    @Test
    fun `extra fields inside retry_spec survive a generic amendment and clearing sets retry_spec null`(): Unit =
        runBlocking {
            val collection = "ledger_later_retry_spec"
            val ledger = ledger(collection)
            val subscription = SubscriptionId("ledger", "later-spec-" + System.nanoTime())
            val ref = AggregateType("ledger", "order").ref("t", "spec")
            ledger.park(
                ParkedAggregate(
                    subscription,
                    ref,
                    0,
                    3,
                    "boom",
                    7,
                    retrySpec = ParkedRetrySpec(3, 1.seconds, 5.seconds),
                ),
            ).assert().isTrue()
            val stored = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection)
            stored.updateOne(
                Filters.eq("subscription", subscription.name),
                Updates.set("retry_spec.max_backoff_millis", 60_000L),
            ).modifiedCount.assert().isEqualTo(1L)

            // Updating the known retry_spec fields through amendByRevision keeps 10.1 subfields intact.
            ledger.amend(
                subscription,
                ref,
                ParkedAmendment.ApplyRetrySpec(ParkedRetrySpec(5, 2.seconds, 10.seconds)),
            ).assert().isNotNull()
            val updated = stored.find(Filters.eq("subscription", subscription.name)).single()
                .get("retry_spec", Document::class.java)
            updated.getInteger("max_retries").assert().isEqualTo(5)
            updated.getLong("initial_backoff_millis").assert().isEqualTo(2_000L)
            updated.getLong("claim_ttl_millis").assert().isEqualTo(10_000L)
            updated.getLong("max_backoff_millis").assert().isEqualTo(60_000L)

            // Explicitly clearing retry_spec still sets it to null.
            ledger.amend(subscription, ref, ParkedAmendment.ApplyRetrySpec(null)).assert().isNotNull()
            stored.find(Filters.eq("subscription", subscription.name)).single().get("retry_spec").assert().isNull()
        }

    /** "￿" sorts before "😀" (U+1F600) by code point but after it by UTF-16 unit, as Java orders strings. */
    @Test
    fun `aggregates are listed by code point, not by UTF-16 unit`(): Unit = runBlocking {
        val ledger = ledger()
        val subscription = SubscriptionId("ledger", "code-point-" + System.nanoTime())
        val type = AggregateType("ledger", "order")
        val emoji = type.ref("tenant", "😀")
        val last = type.ref("tenant", "￿")
        listOf(emoji, last).forEach { ledger.park(ParkedAggregate(subscription, it, 0, 1, "failed", 0)) }
        ledger.list(subscription).map { it.ref }.assert().isEqualTo(listOf(last, emoji))
        ledger.list(subscription, after = last).map { it.ref }.assert().isEqualTo(listOf(emoji))
    }
}

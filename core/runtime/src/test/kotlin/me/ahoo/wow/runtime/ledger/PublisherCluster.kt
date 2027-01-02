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

package me.ahoo.wow.runtime.ledger

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** How a send to ops ends for the node that sends. */
internal enum class Sending {
    DELIVERED,

    /** Ops took it, and the node was told it failed. */
    LANDED,

    /** Ops never got it. */
    LOST,
}

/**
 * The one entry of the ops context a test's records are of, by the rules of the ops service's `Parked` and
 * `ParkedState`, and the kernel's: a request that committed is not decided again, one that changed nothing is.
 */
internal class OpsModel {
    private val committed = HashSet<String>()
    private var resolvedParkingIds = emptyList<String>()

    /** What the entry was recorded as last; null before the first record. */
    var entry: LedgerEntry? = null
        private set

    var resolved: Boolean = false
        private set

    val parkingId: String? get() = entry?.parkingId

    /** Whether an operator still sees the entry parked. */
    val lists: Boolean get() = entry != null && !resolved

    fun accept(wire: CommandWire) {
        if (wire.requestId in committed) return
        val commits = if (wire.isParked) {
            parked(ClusterCodec.mapper.treeToValue(wire.record, LedgerEntry::class.java))
        } else {
            resolved(ClusterCodec.mapper.treeToValue(wire.record, LedgerResolution::class.java))
        }
        if (commits) committed += wire.requestId
    }

    private fun parked(record: LedgerEntry): Boolean {
        val held = entry
        val records = when {
            record.parkingId in resolvedParkingIds -> false
            held == null || record.parkingId != held.parkingId -> true
            record.revision < held.revision -> false
            record.revision > held.revision -> true
            held.copyWith(recordedAt = 0, revision = 0, answering = null) ==
                record.copyWith(recordedAt = 0, revision = 0, answering = null) -> false
            else -> true
        }
        if (records) {
            entry = record
            resolved = false
        }
        return records
    }

    private fun resolved(resolution: LedgerResolution): Boolean {
        if (!lists || resolution.parkingId != parkingId) return false
        resolved = true
        resolvedParkingIds = (resolvedParkingIds - resolution.parkingId + resolution.parkingId).takeLast(RESOLVED_IDS)
        return true
    }

    companion object {
        /** How many parkings ops remembers as resolved: `ParkedState.MAX_RESOLVED_IDS`. */
        const val RESOLVED_IDS = 16
    }
}

/** Whether this is a record of a parking, not of its end. */
internal val CommandWire.isParked: Boolean get() = type.endsWith(".${Ledger.RECORD_PARKED}")

/** The parking a record names. */
internal val CommandWire.parkingId: String get() = record["parkingId"].asString()

/**
 * The nodes `a` and `b` of one service over one ledger, whose one entry the [owner] runs, each with a publisher of its
 * own and a clock [skews] milliseconds off [now], publishing to one [ops]. Nothing runs by itself: a test makes each
 * step, so a sequence of them is the same each time.
 */
internal class PublisherCluster(
    private val confirm: Duration = LedgerPublisher.CONFIRM_DELAY,
    skews: Map<String, Long> = mapOf("a" to 0L, "b" to 0L),
) {
    private val store = InMemoryFailureLedger()
    private val entries = ParkedAggregates(store)
    private var minted = 0

    val ops = OpsModel()

    var now: Long = 1_700_000_000_000L

    /** How the next send ends; what it does before it answers happens while the record is under way. */
    var sending: suspend () -> Sending = { Sending.DELIVERED }

    /** Runs once, after a scan read the ledger and before it does anything of it: the scan holds its publisher then. */
    var duringScan: (suspend () -> Unit)? = null

    /** The parkings a node's record of was delivered again [confirm] or more after its first one was. */
    val confirmed = HashSet<String>()

    private val ledger: FailureLedger = object : FailureLedger by store {
        override suspend fun list(
            subscription: SubscriptionId,
            after: AggregateRef?,
            limit: Int,
            tenantId: String?,
        ): List<ParkedAggregate> = store.list(subscription, after, limit, tenantId).also {
            val hook = duringScan
            duringScan = null
            hook?.invoke()
        }
    }

    val nodes: List<Node> = skews.map { (name, skew) -> Node(name, skew) }
    val a: Node = nodes.first()
    val b: Node = nodes.last()

    /** The node that runs the entry's partition. */
    var owner: Node = a

    inner class Node(val name: String, private val skew: Long) {
        /** What this node sent, delivered or not, in order. */
        val sent = ArrayList<CommandWire>()

        /**
         * The parking this node told ops of last, whether or not the record arrived; null from when it takes the
         * partition over ([takesOver]) until it tells of one.
         */
        var told: String? = null
            private set

        private val firstDelivered = HashMap<String, Long>()

        private val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = this

            override fun instant(): Instant = Instant.ofEpochMilli(now + skew)
        }

        private val runner = object : ParkedOps.Runner {
            override suspend fun runs(subscription: String, ref: AggregateRef): Boolean = owner === this@Node

            override suspend fun retry(subscription: String, ref: AggregateRef, parkingId: String?): RetryOutcome =
                RetryOutcome.NOT_HERE

            override suspend fun skip(subscription: String, ref: AggregateRef, parkingId: String): Boolean = false
        }

        private val scopes = listOf(
            ParkedOps.Scope(
                group = testGroup("group"),
                ids = { setOf(ID) },
                ledger = ledger,
                options = ParkedRetryOptions(SPEC),
                runner = { runner },
                covers = { _, _ -> true },
            ),
        )

        val publisher = LedgerPublisher(
            "shop-service",
            LedgerPublishing(),
            ParkedOps { scopes },
            { send(it) },
            clock,
            confirm = confirm,
        )

        /** The parkings this node told ops the end of, delivered or not, in order. */
        val ended: List<String> get() = sent.filterNot { it.isParked }.map { it.parkingId }

        /** This node runs the entry's partition from now; its publisher has not scanned since. */
        fun takesOver() {
            owner = this
            told = null
        }

        /** Publishes [entry] as a notice of its parking does. */
        suspend fun notices(entry: ParkedAggregate, answering: String? = null) =
            publisher.parked(ParkedView(entry, SPEC, testGroup("group")), answering)

        private suspend fun send(wire: CommandWire) {
            sent += wire
            if (wire.isParked) told = wire.parkingId
            val outcome = sending()
            if (outcome != Sending.LOST) ops.accept(wire)
            if (outcome != Sending.DELIVERED) throw NoAnswer()
            if (wire.isParked) {
                val first = firstDelivered.getOrPut(wire.parkingId) { now }
                if (now >= first + confirm.inWholeMilliseconds) confirmed += wire.parkingId
            }
        }
    }

    /** The parking the ledger holds now. */
    suspend fun standing(): ParkedAggregate? = store.parked(ID, REF)

    /** Parks the aggregate, not parked now, as [parkingId]. */
    suspend fun park(parkingId: String = mint()): ParkedAggregate {
        entries.park(parking(parkingId))
        return checkNotNull(standing())
    }

    /** A retry of the standing parking fails again: another parking takes its place. */
    suspend fun failAgain(parkingId: String = mint()): ParkedAggregate {
        entries.repark(checkNotNull(standing()).token, parking(parkingId))
        return checkNotNull(standing())
    }

    /** An operator's mark of the standing parking, which leaves it the same parking. */
    suspend fun mark(recoverable: Recoverable) {
        entries.markRecoverable(checkNotNull(standing()).token, recoverable)
    }

    /** The standing parking ends, which no publisher is told of; returns it. */
    suspend fun end(): ParkedAggregate {
        val ended = checkNotNull(standing())
        entries.resolve(ended.token)
        return ended
    }

    /** Lets the confirmations due be sent: past their delay, a scan of each of [scanning]. */
    suspend fun confirm(scanning: List<Node> = nodes) {
        now += confirm.inWholeMilliseconds + 1
        scanning.forEach { it.publisher.scan() }
    }

    /** A scan of each node. */
    suspend fun scan() {
        nodes.forEach { it.publisher.scan() }
    }

    /** Ops follows the ledger in the end: it holds the parking that stands, when one does, and lists nothing after it. */
    suspend fun settle() {
        standing()?.let { standing ->
            repeat(3) { confirm() }
            ops.parkingId.assert().describedAs("ops holds the parking that stands").isEqualTo(standing.parkingId)
            ops.lists.assert().describedAs("ops lists the parking that stands").isTrue()
            owner.publisher.resolvedAutomatic(end())
        }
        repeat(3) { scan() }
        ops.lists.assert().describedAs("ops lists nothing once the ledger is empty").isFalse()
    }

    private fun parking(parkingId: String) = ParkedAggregate.of(ID, REF, 0, 1, "broken", now, parkingId = parkingId)

    private fun mint(): String = "park-${++minted}"

    /** A send that failed, without a stack trace: a test makes many. */
    private class NoAnswer : IllegalStateException("The broker gave no answer.") {
        override fun fillInStackTrace(): Throwable = this
    }

    companion object {
        val ID = SubscriptionId("shop", "Projector.onCart")
        val REF: AggregateRef = cart("x1")
        private val SPEC = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    }
}

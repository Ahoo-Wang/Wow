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

package me.ahoo.wow.spi

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotFill.BACKFILL
import me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.RecordedIncarnation
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.time.Duration.Companion.seconds

/**
 * The SPI records are plain classes (decision D228): built through their factories, they keep a data class's
 * equality, hash and string, and Wow's own copy replaces the fields it is given.
 */
class RecordValuesTest {
    private val ref = AggregateType("sales", "order").ref("tenant", "o-1")
    private val operator = Operator.of("alice", "tenant")
    private val causation = Causation("c-0", "c-0")
    private val json = JsonNodeFactory.instance
    private val origin = Origin.of("sales-service", "node-1")
    private val wait = WaitContext.of("w-1", origin, listOf(Hop.handled("OrderSaga.onPlaced")), 9L)
    private val key = ReservationKey.of("email", "a@b.c")

    private fun stream(version: Int = 1) = EventStreamRecord.of(
        ref = ref,
        version = version,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "sales.order.Place",
        commitTime = 7L,
        events = listOf(EventRecord.of("sales.order.Placed", 1, "{}")),
        scope = Scope.NONE,
        causation = causation,
        headers = mapOf("h" to "v"),
        operator = operator,
    )

    private fun snapshot(version: Int = 1) = SnapshotRecord.of(
        ref = ref,
        version = version,
        schemaFingerprint = "f",
        state = "{}",
        firstEventTime = 1L,
        lastEventTime = 2L,
        operator = operator,
        schedules = mapOf("pay" to ScheduleRule.At.of(3L)),
    )

    private fun timer(slot: Long = 1) = Timer.of(
        id = "t-1",
        owner = ref,
        key = "pay",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At.of(3L),
        dueAt = 3L,
        target = ref,
        commandType = "sales.order.Pay",
        body = "{}",
        slot = slot,
        causation = causation,
        operator = operator,
    )

    private fun parked(retries: Int = 0) = ParkedAggregate.of(
        subscription = SubscriptionId("sales", "OrderSaga.onPlaced"),
        ref = ref,
        partition = 0,
        fromVersion = 1,
        reason = "down",
        failedAt = 1L,
        retries = retries,
        retrySpec = ParkedRetrySpec.of(3, 1.seconds, 2.seconds),
        request = LedgerRequest.RETRY,
    )

    private fun stateEvent(version: Int = 1) = StateEventRecord.of(
        ref = ref,
        version = version,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "sales.order.Place",
        commitTime = 7L,
        events = listOf(StateEventPayload.of("sales.order.Placed", 1, json.objectNode())),
        state = PublishedState.of(version, "f", json.objectNode()),
        transport = Transport.of(wait),
    )

    private fun reservation(key: String = "a@b.c") =
        Reservation.of(
            ReservationScope.of(ref.type, "tenant", "email"),
            key,
            ref,
            9L,
            listOf(ReservationHold.of(ReservationAttempt.of("c-1", "r-1", 1), 9L)),
        )

    @Test
    fun `the log records are values`() {
        valueSemantics({ EventRecord.of("a.b.C", 1, "{}") }, EventRecord.of("a.b.C", 2, "{}"))
        EventRecord.of(
            "a.b.C",
            1,
            "{}"
        ).toString().assert().isEqualTo("EventRecord(name=a.b.C, revision=1)")
        valueSemantics({ stream() }, stream(2))
        stream().copyWith(version = 2).assert().isEqualTo(stream(2))
        valueSemantics(
            { LogEntry.of(LogPosition(0, 1), stream()) },
            LogEntry.of(LogPosition(0, 1), stream(), TransportCodec.encode(Transport.of()))
        )
        // The transport is compared by its bytes, not their identity.
        LogEntry.of(LogPosition(0, 1), stream(), byteArrayOf(1)).assert()
            .isEqualTo(LogEntry.of(LogPosition(0, 1), stream(), byteArrayOf(1)))
            .hasSameHashCodeAs(LogEntry.of(LogPosition(0, 1), stream(), byteArrayOf(1)))
        LogEntry.of(LogPosition(0, 1), stream()).copyWith(stream = stream(2)).stream.assert().isEqualTo(stream(2))
        valueSemantics({ Append.of(stream()) }, Append.of(stream(), TransportCodec.encode(Transport.of())))
        // An append's transport too is compared by its bytes, and shown by its size alone (#8125).
        Append.of(stream(), byteArrayOf(1)).assert().isEqualTo(Append.of(stream(), byteArrayOf(1)))
            .hasSameHashCodeAs(Append.of(stream(), byteArrayOf(1)))
        Append.of(
            stream(),
            "{}".toByteArray()
        ).toString().assert().isEqualTo("Append(stream=${stream()}, transport=2 bytes)")
        valueSemantics({ Transport.of(wait, listOf(key), mapOf("traceparent" to "t"), listOf(key)) }, Transport.of())
        valueSemantics({ AppendOutcome.Committed.of(LogPosition(0, 1)) }, AppendOutcome.Committed.of(LogPosition(0, 2)))
        valueSemantics({ AppendOutcome.AlreadyCommitted.of(stream()) }, AppendOutcome.AlreadyCommitted.of(stream(2)))
        valueSemantics({ AppendOutcome.Conflict.of(1) }, AppendOutcome.Conflict.of(2))
        val cause = IllegalStateException("down")
        valueSemantics({ AppendOutcome.Unknown.of(cause) }, AppendOutcome.Unknown.of(IllegalStateException("down")))
        valueSemantics({ AppendOutcome.Rejected.of(cause) }, AppendOutcome.Rejected.of(IllegalStateException("down")))
    }

    @Test
    fun `the snapshot, state and wait records are values`() {
        valueSemantics({ snapshot() }, snapshot(2))
        snapshot().copyWith(version = 2).assert().isEqualTo(snapshot(2))
        valueSemantics(
            { SnapshotTable.of(1, fill = SUBSCRIPTION) },
            SnapshotTable.of(1, rebuilding = true, fill = SUBSCRIPTION),
        )
        valueSemantics({ SnapshotTable.of(1, fill = SUBSCRIPTION) }, SnapshotTable.of(1, fill = BACKFILL))
        SnapshotTable.of(1, fill = SUBSCRIPTION).copyWith(revision = 2).assert()
            .isEqualTo(SnapshotTable.of(2, fill = SUBSCRIPTION))
        valueSemantics({ stateEvent() }, stateEvent(2))
        stateEvent().copyWith(version = 2, state = PublishedState.of(2, "f", json.objectNode())).assert()
            .isEqualTo(stateEvent(2))
        valueSemantics({ PublishedState.of(1, "f", json.objectNode()) }, PublishedState.of(1, "f", json.arrayNode()))
        valueSemantics(
            { StateEventPayload.of("a.b.C", 1, json.objectNode()) },
            StateEventPayload.of("a.b.C", 2, json.objectNode()),
        )
        // A payload printed in a log or an exception names its event, never a value of its body (#7529).
        StateEventPayload.of("a.b.C", 1, json.objectNode().put("card", "4111")).toString().assert()
            .isEqualTo("StateEventPayload(name=a.b.C, revision=1)")
        // A state names its version and schema, never a value of it; a record names its access attributes, never their
        // values (#7529).
        val card = json.objectNode().put("card", "4111")
        PublishedState.of(1, "f", card).toString().assert().isEqualTo("PublishedState(version=1, schemaFingerprint=f)")
        stateEvent().copyWith(state = PublishedState.of(1, "f", card), access = mapOf("region" to "north-7"))
            .toString().assert().doesNotContain("4111", "north-7").contains("access=[region]")
        snapshot().copyWith(state = card.toString(), access = mapOf("region" to "north-7")).toString().assert()
            .doesNotContain("4111", "north-7").contains("version=1", "stateRevision=1", "access=[region]")
        valueSemantics(
            { Origin.of("sales-service", "node-1") },
            Origin.of("sales-service", "node-2")
        )
        valueSemantics(
            { WaitContext.of("w-1", origin, emptyList(), 9L) },
            WaitContext.of("w-2", origin, emptyList(), 9L)
        )
        valueSemantics(
            { Envelope.of(EnvelopeKind.COMMAND, "c-1", "sales.order.Place", json.objectNode()) },
            Envelope.of(EnvelopeKind.COMMAND, "c-1", "sales.order.Place", json.objectNode(), Transport.of()),
        )
    }

    @Test
    fun `the timer, reservation, ledger and subscription records are values`() {
        valueSemantics({ timer() }, timer(2))
        timer().copyWith(slot = 2).assert().isEqualTo(timer(2))
        timer().slotDueAt.assert().isEqualTo(3L)
        valueSemantics({ TimerChange.of(timer(), timer(2)) }, TimerChange.of(timer(), timer()))
        timer().copyWith(status = TimerStatus.FIRED).status.assert().isEqualTo(TimerStatus.FIRED)
        valueSemantics({ reservation() }, reservation("d@e.f"))
        reservation().copyWith(key = "d@e.f").assert().isEqualTo(reservation("d@e.f"))
        valueSemantics(
            { ReservationScope.of(ref.type, "tenant", "email") },
            ReservationScope.of(ref.type, "other", "email")
        )
        ReservationScope.of(
            ref.type,
            "tenant",
            "email"
        ).copyWith(tenantId = "other").tenantId.assert().isEqualTo("other")
        val other = AggregateType(ref.type.context, "other")
        ReservationScope.of(ref.type, "tenant", "email").copyWith(type = other).type.assert().isEqualTo(other)
        ReservationScope.of(other, "tenant", "email").toString().assert()
            .isEqualTo("ReservationScope(type=$other, tenantId=tenant, namespace=email)")
        // Decision D307: a key is reserved by an aggregate of the scope's type.
        assertThrownBy<IllegalArgumentException> {
            Reservation.of(ReservationScope.of(other, "tenant", "email"), "a@b.c", ref, 9L)
        }
        valueSemantics({ ReservationKey.of("email", "a@b.c") }, ReservationKey.of("email", "a@b.c", system = true))
        valueSemantics({ ConfirmOutcome.Taken.of(reservation()) }, ConfirmOutcome.Taken.of(reservation("d@e.f")))
        valueSemantics({ ReserveOutcome.Reserved.of(reservation()) }, ReserveOutcome.Reserved.of(reservation("d@e.f")))
        valueSemantics({ ReserveOutcome.Held.of(reservation()) }, ReserveOutcome.Held.of(reservation("d@e.f")))
        valueSemantics({ ReserveOutcome.Expired.of(reservation()) }, ReserveOutcome.Expired.of(reservation("d@e.f")))
        // Only a pending reservation expires.
        val confirmed = reservation().copyWith(expiresAt = null, holds = emptyList())
        assertThrownBy<IllegalArgumentException> { ReserveOutcome.Expired.of(confirmed) }
        valueSemantics({ ReservationAttempt.of("c-1", "r-1", 1) }, ReservationAttempt.of("c-1", "r-1", 2))
        valueSemantics(
            { ReservationHold.of(ReservationAttempt.of("c-1", "r-1", 1), 9L) },
            ReservationHold.of(ReservationAttempt.of("c-1", "r-1", 1), 10L),
        )
        // A hold names its attempt once, and an attempt commits at version 1 or later.
        val hold = ReservationHold.of(ReservationAttempt.of("c-1", "r-1", 1), 9L)
        assertThrownBy<IllegalArgumentException> { reservation().copyWith(holds = listOf(hold, hold)) }
        assertThrownBy<IllegalArgumentException> { ReservationAttempt.of("c-1", "r-1", 0) }
        assertThrownBy<IllegalArgumentException> { ReservationAttempt.of(" ", "r-1", 1) }
        assertThrownBy<IllegalArgumentException> { ReservationAttempt.of("c-1", " ", 1) }
        valueSemantics({ parked() }, parked(1))
        parked().copyWith(retries = 1).assert().isEqualTo(parked(1))
        valueSemantics({ ParkedRetrySpec.of() }, ParkedRetrySpec.of(maxRetries = 1))
        ParkedRetrySpec.of().copyWith(maxRetries = 1).assert().isEqualTo(ParkedRetrySpec.of(maxRetries = 1))
        valueSemantics({ parked() }, parked().copyWith(revision = 1))
        val group = LeaseGroup.of("", "g")
        valueSemantics({ Lease.of(group, 0, "node-1", 1L, 9L) }, Lease.of(group, 0, "node-1", 2L, 9L))
        Lease.of(
            group,
            0,
            "node-1",
            1L,
            9L
        ).copyWith(epoch = 2L).assert().isEqualTo(Lease.of(group, 0, "node-1", 2L, 9L))
        valueSemantics({ Checkpoint.of("saga", 1, 9L) }, Checkpoint.of("saga", 1, 10L))
        valueSemantics({ IdGenerators.of() }, IdGenerators.of(GlobalIdGenerator { "g" }, AggregateIdGenerator { "a" }))
    }

    @Test
    fun `the lease and checkpoint groups, the members and the incarnations recorded are values`() {
        valueSemantics({ Member.of("g", "node-1", "10.0.0.1:8081", 9L) }, Member.of("g", "node-2", "10.0.0.1:8081", 9L))
        valueSemantics(
            { Member.of("g", "node-1", "10.0.0.1:8081", 9L) },
            Member.of("g", "node-1", "10.0.0.1:8081", 9L, membership = "shop#access"),
        )
        valueSemantics({ LeaseGroup.of("svc", "shop") }, LeaseGroup.of("svc", "bank"))
        valueSemantics({ LeaseGroup.of("svc", "shop") }, LeaseGroup.of("other", "shop"))
        val topic = LeaseGroup.of("svc", "t")
        valueSemantics({ CheckpointGroup.of(topic) }, CheckpointGroup.of(topic, "i"))
        valueSemantics({ CheckpointGroup.of(topic) }, CheckpointGroup.of(LeaseGroup.of("svc", "u")))
        valueSemantics({ RecordedIncarnation.of("i", 1L) }, RecordedIncarnation.of("i", 2L))
        valueSemantics({ RecordedIncarnation.of("i", 1L) }, RecordedIncarnation.of("j", 1L))
    }

    @Test
    fun `the ledger's amendments are values`() {
        valueSemantics({ ParkedAmendment.ClaimRetry.of(1, 2L) }, ParkedAmendment.ClaimRetry.of(2, 2L))
        valueSemantics({ ParkedAmendment.ClaimRetry.of(1, 2L, 10L) }, ParkedAmendment.ClaimRetry.of(1, 2L, 20L))
        valueSemantics({ ParkedAmendment.Schedule.of(1, 2L) }, ParkedAmendment.Schedule.of(2, 2L))
        valueSemantics({ ParkedAmendment.Schedule.of(1, 2L, 10L) }, ParkedAmendment.Schedule.of(1, 2L, 20L))
        valueSemantics(
            { ParkedAmendment.MarkRecoverable.of(Recoverable.RECOVERABLE) },
            ParkedAmendment.MarkRecoverable.of(Recoverable.UNRECOVERABLE),
        )
        valueSemantics(
            { ParkedAmendment.ApplyRetrySpec.of(ParkedRetrySpec.of()) },
            ParkedAmendment.ApplyRetrySpec.of(null)
        )
        valueSemantics(
            { ParkedAmendment.Request.of(LedgerRequest.RETRY) },
            ParkedAmendment.Request.of(LedgerRequest.SKIP)
        )
        valueSemantics(
            { ParkedAmendment.TakeRequest.of(1) },
            ParkedAmendment.TakeRequest.of(2),
        )
        valueSemantics(
            { ParkedAmendment.TakeRequest.of(1, 10L) },
            ParkedAmendment.TakeRequest.of(1, 20L),
        )
        valueSemantics(
            { ParkedAmendment.ClaimRequest.of(1, 2) },
            ParkedAmendment.ClaimRequest.of(1, 3),
        )
        valueSemantics(
            { ParkedAmendment.ClaimRequest.of(1, 2, 10L) },
            ParkedAmendment.ClaimRequest.of(1, 2, 20L),
        )
        valueSemantics(
            { ParkedAmendment.Restate.of(1, "r", 2L, 3, null, null, Recoverable.UNKNOWN) },
            ParkedAmendment.Restate.of(1, "r", 2L, 3, 4L, null, Recoverable.UNKNOWN),
        )
        valueSemantics(
            { ParkedAmendment.Restate.of(1, "r", 2L, 3, null, null, Recoverable.UNKNOWN, 10L) },
            ParkedAmendment.Restate.of(1, "r", 2L, 3, null, null, Recoverable.UNKNOWN, 20L),
        )
    }

    @Test
    fun `reservation lookup outcomes are values and the store default delegates to find`() {
        valueSemantics(
            { ReservationLookup.Live.of(reservation()) },
            ReservationLookup.Live.of(reservation("d@e.f")),
        )
        valueSemantics(
            { ReservationLookup.Expired.of(reservation()) },
            ReservationLookup.Expired.of(reservation("d@e.f")),
        )
        val confirmed = reservation().copyWith(expiresAt = null, holds = emptyList())
        assertThrownBy<IllegalArgumentException> { ReservationLookup.Expired.of(confirmed) }
        val live = reservation()
        val minimal = object : ReservationStore {
            override suspend fun reserve(
                scope: ReservationScope,
                key: String,
                owner: me.ahoo.wow.api.aggregate.AggregateRef,
                attempt: ReservationAttempt,
                ttl: kotlin.time.Duration,
            ): ReserveOutcome = error("unused")

            override suspend fun takeOver(
                scope: ReservationScope,
                key: String,
                owner: me.ahoo.wow.api.aggregate.AggregateRef,
                attempt: ReservationAttempt,
                ttl: kotlin.time.Duration,
                expired: Reservation,
            ): Reservation? = error("unused")

            override suspend fun abandon(
                scope: ReservationScope,
                key: String,
                owner: me.ahoo.wow.api.aggregate.AggregateRef,
                attempt: ReservationAttempt,
            ): Boolean = error("unused")

            override suspend fun confirm(
                scope: ReservationScope,
                key: String,
                owner: me.ahoo.wow.api.aggregate.AggregateRef,
                version: Int,
            ): ConfirmOutcome = error("unused")

            override suspend fun release(
                scope: ReservationScope,
                key: String,
                owner: me.ahoo.wow.api.aggregate.AggregateRef,
                version: Int,
            ): Boolean = error("unused")

            override suspend fun find(scope: ReservationScope, key: String): Reservation? =
                live.takeIf { it.key == key }
        }
        kotlinx.coroutines.runBlocking {
            minimal.lookup(live.scope, live.key).assert().isEqualTo(ReservationLookup.Live.of(live))
            minimal.lookup(live.scope, "missing").assert().isEqualTo(ReservationLookup.Absent)
        }
    }

    private fun valueSemantics(make: () -> Any, other: Any) {
        val value = make()
        val same = make()
        (value == value).assert().isTrue()
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        (value == value.javaClass.simpleName).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(").isEqualTo(same.toString())
    }
}

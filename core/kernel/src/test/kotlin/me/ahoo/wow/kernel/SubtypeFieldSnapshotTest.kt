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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SnapshotLoaded.Outcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/** The newer release's subtype state in the log, the older one's snapshot without it, and what the newer decides on. */
class SubtypeFieldSnapshotTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(OldCard::class, name = "card"))
    sealed interface OldPayment

    data class OldCard(val number: String) : OldPayment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
    sealed interface Payment

    data class Card(
        val number: String,
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val coupon: String? = null,
    ) : Payment

    /** The plain ones, for the control, hold the class itself. */
    class OldOrder {
        var payment: OldPayment? = null
    }

    class Order {
        var payment: Payment? = null
    }

    class OldPlainOrder {
        var payment: OldCard? = null
    }

    class PlainOrder {
        var payment: Card? = null
    }

    data class OldPaid(val payment: OldPayment)
    data class Paid(val payment: Payment)
    data class OldPlainPaid(val payment: OldCard)
    data class PlainPaid(val payment: Card)
    data class Pay(val coupon: String)
    data class Look(val by: String)
    data class Looked(val payment: String)

    /** The same payments, each in a value class, which a list boxes. */
    @JvmInline
    value class OldTender(val payment: OldPayment)

    @JvmInline
    value class Tender(val payment: Payment)

    class OldTenderOrder {
        var tenders: List<OldTender> = emptyList()
    }

    class TenderOrder {
        var tenders: List<Tender> = emptyList()
    }

    // Case 2: production path (leftOut carried) — field omitted at default, computed from known event fields.
    data class KnownPaid(val number: String, val note: String)

    // Case 3: production path (leftOut carried) — new enum constant behind a subtype, read as default by older node.
    enum class OldBrand {
        @JsonEnumDefaultValue
        OTHER,
        VISA,
    }

    enum class Brand {
        @JsonEnumDefaultValue
        OTHER,
        VISA,
        MASTERCARD,
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(OldBrandedCard::class, name = "card"))
    sealed interface OldBrandedPayment

    data class OldBrandedCard(
        val number: String,
        @param:JsonFormat(with = [JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE])
        val brand: OldBrand,
    ) : OldBrandedPayment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(BrandedCard::class, name = "card"))
    sealed interface BrandedPayment

    data class BrandedCard(
        val number: String,
        @param:JsonFormat(with = [JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE])
        val brand: Brand,
    ) : BrandedPayment

    class OldBrandedOrder {
        var payment: OldBrandedPayment? = null
    }

    class BrandedOrder {
        var payment: BrandedPayment? = null
    }

    data class OldBrandedPaid(val payment: OldBrandedPayment)
    data class BrandedPaid(val payment: BrandedPayment)

    // Case 4: production path (leftOut carried) — new subtype read as defaultImpl by older node.
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", defaultImpl = OldDefaultCard::class)
    @JsonSubTypes(JsonSubTypes.Type(OldDefaultCard::class, name = "card"))
    sealed interface OldDefaultPayment

    data class OldDefaultCard(val number: String) : OldDefaultPayment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", defaultImpl = DefaultCard::class)
    @JsonSubTypes(
        JsonSubTypes.Type(DefaultCard::class, name = "card"),
        JsonSubTypes.Type(Voucher::class, name = "voucher"),
    )
    sealed interface DefaultPayment

    data class DefaultCard(val number: String) : DefaultPayment
    data class Voucher(val number: String) : DefaultPayment

    class OldDefaultOrder {
        var payment: OldDefaultPayment? = null
    }

    class DefaultOrder {
        var payment: DefaultPayment? = null
    }

    data class OldDefaultPaid(val payment: OldDefaultPayment)
    data class DefaultPaid(val payment: DefaultPayment)

    private inline fun <reified S : Any, reified E : Any> order(
        crossinline initial: () -> S,
        crossinline paid: (Pay) -> E,
        crossinline evolve: S.(E) -> Unit,
        crossinline seen: (S) -> Any?,
    ) = aggregate<S>("shop", "order") {
        initial { initial() }
        decide<Pay>(Creation.ALLOWED) { _, body -> Decision.events(paid(body)) }
        evolve<E>("shop.order.Paid") { evolve(it) }
        decide<Look> { state, _ -> Decision.events(Looked(seen(state).toString())) }
        evolve<Looked> { }
    }

    @Test
    fun `behind a subtype`() = decidesAsTheLogAlone(
        order({ OldOrder() }, { OldPaid(OldCard("1")) }, { payment = it.payment }, { it.payment }),
        order({ Order() }, { Paid(Card("1", it.coupon)) }, { payment = it.payment }, { it.payment }),
        passLeftOut = false,
    )

    @Test
    fun `behind a subtype in a value class in a list`() = decidesAsTheLogAlone(
        oldTenderOrder(),
        tenderOrder(),
        passLeftOut = false,
    )

    private fun oldTenderOrder() = order(
        { OldTenderOrder() },
        { OldPaid(OldCard("1")) },
        { tenders += OldTender(it.payment) },
        { it.tenders },
    )

    private fun tenderOrder() = order(
        { TenderOrder() },
        { Paid(Card("1", it.coupon)) },
        { tenders += Tender(it.payment) },
        { it.tenders },
    )

    @Test
    fun `control - on a class the state holds directly`() = decidesAsTheLogAlone(
        order({ OldPlainOrder() }, { OldPlainPaid(OldCard("1")) }, { payment = it.payment }, { it.payment }),
        order({ PlainOrder() }, { PlainPaid(Card("1", it.coupon)) }, { payment = it.payment }, { it.payment }),
        passLeftOut = false,
    )

    @Test
    fun `production path - subtype field omitted at default computed from known event fields`() = decidesAsTheLogAlone(
        order({ OldOrder() }, { KnownPaid("1", it.coupon) }, { payment = OldCard(it.number) }, { it.payment }),
        order({ Order() }, { KnownPaid("1", it.coupon) }, { payment = Card(it.number, it.note) }, { it.payment }),
        passLeftOut = true,
    )

    @Test
    fun `production path - new enum constant behind a subtype read as default`() = decidesAsTheLogAlone(
        order(
            { OldBrandedOrder() },
            { OldBrandedPaid(OldBrandedCard("1", OldBrand.OTHER)) },
            { payment = it.payment },
            { it.payment },
        ),
        order(
            { BrandedOrder() },
            { BrandedPaid(BrandedCard("1", Brand.MASTERCARD)) },
            { payment = it.payment },
            { it.payment },
        ),
        passLeftOut = true,
    )

    @Test
    fun `production path - new subtype read as defaultImpl`() = decidesAsTheLogAlone(
        order(
            { OldDefaultOrder() },
            { OldDefaultPaid(OldDefaultCard("1")) },
            { payment = it.payment },
            { it.payment },
        ),
        order(
            { DefaultOrder() },
            { DefaultPaid(Voucher("1")) },
            { payment = it.payment },
            { it.payment },
        ),
        passLeftOut = true,
    )

    @Test
    fun `a snapshot whose subtypes are the node's own is gone on from`() = goesOnFromItsOwnAlone(
        order({ OldOrder() }, { OldPaid(OldCard("1")) }, { payment = it.payment }, { it.payment }),
        order({ Order() }, { Paid(Card("1", it.coupon)) }, { payment = it.payment }, { it.payment }),
    )

    /** A concrete container subclass with no type arguments of its own (#11050). */
    class CardLines : ArrayList<Card>()

    class LinesOrder {
        var lines: CardLines = CardLines()
    }

    abstract class CardWithoutCoupon {
        @get:JsonIgnore
        abstract val coupon: String?
    }

    @JsonTypeName("card_v2")
    abstract class CardRenamed

    /** A plain data class with no `@JsonTypeInfo`, so a boxed value-class subtype wrapping it round-trips cleanly. */
    data class PlainCard(val number: String, val coupon: String? = null)

    data class PlainCardPaid(val card: PlainCard)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    @JvmInline
    @JsonTypeName("card_vc")
    value class CardMedium(val card: PlainCard) : Medium

    @JsonTypeName("card_vc_v2")
    abstract class CardMediumRenamed

    class CardMediumOrder {
        var items: List<CardMedium> = emptyList()
    }

    /** #11157: the subtype is held by a value class, in a list. */
    @Test
    fun `a snapshot is discarded for a field its subtype within a value class in a list lacks`() =
        goesOnFromItsOwnAlone(oldTenderOrder(), tenderOrder())

    /** #11050: the element class gains an omitted-at-default field behind a parameterless list subclass. */
    @Test
    fun `a snapshot is discarded when an element behind a parameterless list subclass gains a field`() = runTest {
        val log = CountingLog(InMemoryEventLog(partitions = 1))
        val newer = order(
            { LinesOrder() },
            { KnownPaid("1", it.coupon) },
            { lines.add(Card(it.number, it.note)) },
            { it.lines },
        )
        val ref = newer.type.ref("t", "o-1")
        Kernel(log).execute(newer, Command("c-0", "r-0", ref, Pay("C10")))
        val streams = log.read(ref).toList()

        val olderMapper = me.ahoo.wow.spi.json.StateJson.mapper.rebuild()
            .addMixIn(Card::class.java, CardWithoutCoupon::class.java)
            .build()
        val olderCodec = EventCodec(mapper = olderMapper)
        val newerCodec = EventCodec()
        val (first, last) = streams.first() to streams.last()
        val replayed = Kernel(InMemoryEventLog()).replayed(newer, first.ref, streams)!!
        val state = replayed.state as LinesOrder
        val oldSnapshot = olderCodec.snapshotOf(
            newer,
            first.ref,
            olderCodec.stateText(state),
            last.version,
            last.scope,
            first.commitTime,
            last.commitTime,
            appendId = last.appendId,
            operator = last.operator,
            firstOperator = first.operator,
            access = olderCodec.accessOf(newer, state),
            leftOut = emptySet(),
        )
        val newFingerprint = newerCodec.stateSchemaFingerprint(newer)
        oldSnapshot.schemaFingerprint.assert().isNotEqualTo(newFingerprint)
        // Replaying on the newer node discards the stale snapshot and restores coupon=C10 from the log.
        val kernel = Kernel(log, snapshots = InMemorySnapshotStore().also { it.save(oldSnapshot) })
        val outcome = kernel.execute(newer, Command("c-1", "r-1", ref, Look("from log")))
        (outcome as CommandOutcome.Committed).stream.events.single().body.assert().contains("coupon=C10")
    }

    /** #11249: renaming @JsonTypeName on a concrete final subtype discards the v1 snapshot as a SCHEMA misfit. */
    @Test
    fun `a snapshot is discarded as SCHEMA misfit when a concrete subtype renames its type id`() =
        discardsOnRenamedTypeId(
            order(
                { PlainOrder() },
                { PlainPaid(Card("1", it.coupon)) },
                { payment = it.payment },
                { it.payment },
            ),
            Card::class.java,
            CardRenamed::class.java,
        )

    /** #11249: renaming @JsonTypeName on a boxed value-class subtype discards the v1 snapshot as a SCHEMA misfit. */
    @Test
    fun `a snapshot is discarded as SCHEMA misfit when a boxed value-class subtype renames its type id`() =
        discardsOnRenamedTypeId(
            order(
                { CardMediumOrder() },
                { PlainCardPaid(PlainCard("1", it.coupon)) },
                { items = items + CardMedium(it.card) },
                { it.items },
            ),
            CardMedium::class.java,
            CardMediumRenamed::class.java,
        )

    private fun <S : Any> discardsOnRenamedTypeId(
        model: AggregateModel<S>,
        target: Class<*>,
        renamedMixIn: Class<*>,
    ) = runTest {
        val log = CountingLog(InMemoryEventLog(partitions = 1))
        val ref = model.type.ref("t", "o-1")
        val v1Codec = EventCodec()
        val v2Codec = EventCodec(mapper = StateJson.mapper.rebuild().addMixIn(target, renamedMixIn).build())
        Kernel(log, v1Codec).execute(model, Command("c-0", "r-0", ref, Pay("C10")))
        repeat(5) { Kernel(log, v1Codec).execute(model, Command("c-1$it", "r-1$it", ref, Look("seed"))) }
        val streams = log.read(ref).toList()
        val v1Snapshot = snapshotOf(model, streams, passLeftOut = true)

        // Control: unchanged id fits and decodes from the snapshot without replaying the log (only 1 verification read).
        v1Codec.misfitOf(model, v1Snapshot).assert().isNull()
        val v1Loaded = ArrayList<ObservedEvent.SnapshotLoaded>()
        val v1Told = ArrayList<AggregateRef>()
        val v1Kernel = Kernel(
            log,
            v1Codec,
            snapshots = InMemorySnapshotStore().also { it.save(v1Snapshot) },
            observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.SnapshotLoaded) v1Loaded += event
                }
            },
            discarded = { ref, _ -> v1Told += ref },
        )
        log.streamsRead = 0
        val v1Seen = (v1Kernel.execute(model, Command("c-1", "r-1", ref, Look("v1"))) as CommandOutcome.Committed)
            .stream.events.single().body
        v1Seen.assert().contains("coupon=C10")
        log.streamsRead.assert().isEqualTo(1)
        v1Loaded.map { it.outcome }.assert().containsExactly(Outcome.HIT)
        v1Told.assert().isEmpty()

        // Renamed id: SCHEMA misfit, DISCARDED, handed over for rewrite, and full log replay restores state.
        v2Codec.misfitOf(model, v1Snapshot).assert().isEqualTo(SnapshotMisfit.SCHEMA)
        val v2Loaded = ArrayList<ObservedEvent.SnapshotLoaded>()
        val v2Told = ArrayList<AggregateRef>()
        val v2Kernel = Kernel(
            log,
            v2Codec,
            snapshots = InMemorySnapshotStore().also { it.save(v1Snapshot) },
            observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.SnapshotLoaded) v2Loaded += event
                }
            },
            discarded = { ref, _ -> v2Told += ref },
        )
        log.streamsRead = 0
        val v2Seen = (v2Kernel.execute(model, Command("c-2", "r-2", ref, Look("v2"))) as CommandOutcome.Committed)
            .stream.events.single().body
        v2Seen.assert().contains("coupon=C10")
        // The tail read beside the discarded snapshot (2) plus the full log replay (streams + v1's Look).
        log.streamsRead.assert().isEqualTo(2 + streams.size + 1)
        v2Loaded.map { it.outcome }.assert().containsExactly(Outcome.DISCARDED)
        v2Told.assert().containsExactly(ref)
    }

    /** The one of the same subtypes is read instead of the log; the older release's costs the whole of it. */
    private fun <O : Any, N : Any> goesOnFromItsOwnAlone(
        older: AggregateModel<O>,
        newer: AggregateModel<N>,
    ) = runTest {
        val log = CountingLog(InMemoryEventLog(partitions = 1))
        val ref = newer.type.ref("t", "o-1")
        Kernel(log).execute(newer, Command("c-0", "r-0", ref, Pay("C10")))
        repeat(5) { Kernel(log).execute(newer, Command("c-1$it", "r-1$it", ref, Look("from the log alone"))) }
        val streams = log.read(ref).toList()

        suspend fun streamsReadFrom(snapshot: SnapshotRecord): Int {
            val kernel = Kernel(log, snapshots = InMemorySnapshotStore().also { it.save(snapshot) })
            log.streamsRead = 0
            val command = "from-${snapshot.schemaFingerprint}"
            val outcome = kernel.execute(newer, Command(command, command, ref, Look("from the snapshot")))
            val seen = (outcome as CommandOutcome.Committed).stream.events.single().body
            seen.assert().contains("coupon=C10")
            return log.streamsRead
        }
        val own = snapshotOf(newer, streams, passLeftOut = true)
        val olders = snapshotOf(older, streams, passLeftOut = false)
        olders.schemaFingerprint.assert().isNotEqualTo(own.schemaFingerprint)
        // The stream of the snapshot's version comes with it, and what was committed since.
        streamsReadFrom(own).assert().isEqualTo(1)
        streamsReadFrom(olders).assert().isEqualTo(2 + 7)
    }

    private class CountingLog(private val delegate: EventLog) : EventLog by delegate {
        var streamsRead = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead++ }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            delegate.readTail(ref, fromVersion, earlier).also { streamsRead += it.streams.size }
    }

    private fun <O : Any, N : Any> decidesAsTheLogAlone(
        older: AggregateModel<O>,
        newer: AggregateModel<N>,
        passLeftOut: Boolean,
    ) = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val snapshots = InMemorySnapshotStore()
        val ref = newer.type.ref("t", "o-1")
        Kernel(log).execute(newer, Command("c-1", "r-1", ref, Pay("C10")))
        snapshots.save(snapshotOf(older, log.read(ref).toList(), passLeftOut))
        Kernel(log, snapshots = snapshots).execute(newer, Command("c-2", "r-2", ref, Look("from the snapshot")))
        Kernel(log).execute(newer, Command("c-3", "r-3", ref, Look("from the log alone")))
        val (fromSnapshot, fromLog) = log.read(ref).toList().drop(1).map { it.events.single().body }
        fromSnapshot.assert().isEqualTo(fromLog)
    }

    private suspend fun <S : Any> snapshotOf(
        model: AggregateModel<S>,
        streams: List<EventStreamRecord>,
        passLeftOut: Boolean,
    ): SnapshotRecord {
        val (first, last) = streams.first() to streams.last()
        val replayed = Kernel(InMemoryEventLog()).replayed(model, first.ref, streams)!!
        val codec = EventCodec()

        @Suppress("UNCHECKED_CAST")
        val state = replayed.state as S
        return if (passLeftOut) {
            // Production path: no unknown field was heard by the older node, so leftOut is empty.
            replayed.leftOut.assert().isEmpty()
            codec.snapshotOf(
                model,
                first.ref,
                codec.stateText(state),
                last.version,
                last.scope,
                first.commitTime,
                last.commitTime,
                appendId = last.appendId,
                operator = last.operator,
                firstOperator = first.operator,
                access = codec.accessOf(model, state),
                leftOut = replayed.leftOut,
            )
        } else {
            codec.snapshotOf(
                model,
                first.ref,
                state,
                last.version,
                last.scope,
                first.commitTime,
                last.commitTime,
                appendId = last.appendId,
                operator = last.operator,
                firstOperator = first.operator,
            )
        }
    }
}

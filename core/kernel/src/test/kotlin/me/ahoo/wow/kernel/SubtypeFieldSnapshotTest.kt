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
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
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

    private fun <O : Any, N : Any> decidesAsTheLogAlone(
        older: AggregateModel<O>,
        newer: AggregateModel<N>,
        passLeftOut: Boolean,
    ) = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val snapshots = InMemorySnapshotStore()
        val ref = newer.type.ref("t", "o-1")
        Kernel(log).execute(newer, Command("c-1", "r-1", ref, Pay("C10")))
        val paid = log.read(ref).toList()
        val old = Kernel(log).replayed(older, ref, paid)!!
        val codec = EventCodec()

        @Suppress("UNCHECKED_CAST")
        val oldState = old.state as O
        val snapshot = if (passLeftOut) {
            // Production path: no unknown field was heard by the older node, so leftOut is empty.
            old.leftOut.assert().isEmpty()
            codec.snapshotOf(
                older,
                ref,
                codec.stateText(oldState),
                1,
                paid[0].scope,
                paid[0].commitTime,
                paid[0].commitTime,
                operator = paid[0].operator,
                firstOperator = paid[0].operator,
                access = codec.accessOf(older, oldState),
                leftOut = old.leftOut,
            )
        } else {
            codec.snapshotOf(
                older,
                ref,
                oldState,
                1,
                paid[0].scope,
                paid[0].commitTime,
                paid[0].commitTime,
                operator = paid[0].operator,
                firstOperator = paid[0].operator,
            )
        }
        snapshots.save(snapshot)
        Kernel(log, snapshots = snapshots).execute(newer, Command("c-2", "r-2", ref, Look("from the snapshot")))
        Kernel(log).execute(newer, Command("c-3", "r-3", ref, Look("from the log alone")))
        val (fromSnapshot, fromLog) = log.read(ref).toList().drop(1).map { it.events.single().body }
        fromSnapshot.assert().isEqualTo(fromLog)
    }
}

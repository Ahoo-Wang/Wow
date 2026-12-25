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

package me.ahoo.wow.test

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test

/**
 * A state that holds value classes over a polymorphic value, or over a list of a plain class, and derives a field from
 * what they hold is the state its log rebuilds (#11049): the replay check reads each event back from the log's JSON,
 * so a subtype's field or an element's type that the JSON lost would tell the two apart.
 */
class ValueClassReplaySpecTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    /** Each field has a value to be read as when it is not written: a field lost is then no failure of the reader. */
    @JsonTypeName("card")
    data class Card(val number: String = "none", val fee: Int = 0) : Payment

    @JsonTypeName("cash")
    data class Cash(val change: Int = 0) : Payment

    data class Line(val sku: String, val quantity: Int)

    @JvmInline
    value class Tender(val payment: Payment)

    @JvmInline
    value class Lines(val all: List<Line>)

    data class Pay(val tender: Tender, val split: List<Tender>, val lines: Lines)

    data class Paid(val tender: Tender, val split: List<Tender>, val lines: Lines)

    class Order {
        var tender: Tender? = null
        var split: List<Tender> = emptyList()
        var lines: Lines = Lines(emptyList())

        /** Derived from the fields of the subtypes. */
        var fees: Int = 0

        /** Derived from the elements, each by its own class. */
        var pieces: Int = 0
    }

    private val model: AggregateModel<Order> = aggregate("shop", "order") {
        initial { Order() }
        decide<Pay>(Creation.ALLOWED) { _, body -> Decision.events(Paid(body.tender, body.split, body.lines)) }
        evolve<Paid> { event ->
            tender = event.tender
            split = event.split
            lines = event.lines
            fees += (listOf(event.tender) + event.split).sumOf { (it.payment as? Card)?.fee ?: 0 }
            pieces += event.lines.all.sumOf { it.quantity }
        }
    }

    @Test
    fun `a state derived from what a value class holds should be the state its log rebuilds`() = aggregateSpec(model) {
        val card = Tender(Card("4111", 3))
        whenCommand(Pay(card, listOf(Tender(Card("4222", 4)), Tender(Cash(5))), Lines(listOf(Line("apple", 2))))) {
            expectState {
                tender.assert().isEqualTo(card)
                split.assert().isEqualTo(listOf(Tender(Card("4222", 4)), Tender(Cash(5))))
                lines.all.assert().isEqualTo(listOf(Line("apple", 2)))
                fees.assert().isEqualTo(7)
                pieces.assert().isEqualTo(2)
            }
        }
        // Decided on the state above, and evolved from it.
        whenCommand(Pay(Tender(Cash(1)), listOf(card), Lines(listOf(Line("pear", 1), Line("fig", 1))))) {
            expectState {
                fees.assert().isEqualTo(10)
                pieces.assert().isEqualTo(4)
            }
        }
    }
}

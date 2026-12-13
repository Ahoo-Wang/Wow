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

package me.ahoo.wow.http.matrix.shapes

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.NotStarted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused

/** A payment a wallet holds, one of two kinds by its `kind`. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(UnionCard::class), JsonSubTypes.Type(UnionCash::class))
sealed interface UnionPayment

/** A card, whose CVV a client sends and no node answers: write-only. */
@JsonTypeName("card")
data class UnionCard(
    val last4: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val cvv: String? = null,
) : UnionPayment

@JsonTypeName("cash")
data class UnionCash(val note: String) : UnionPayment

/** A wallet whose state holds a payment of either kind. */
data class UnionWallet(val note: String, val payment: UnionPayment)

/** The wallet's event: a note. */
data class UnionNoted(val note: String)

/**
 * The rows of a state's write-only property below a union (#7711, D503 ⑫ and ⑭): the build refuses the declaration,
 * for a value a state's snapshot does not hold before the union is asked of (#9143), and a fragment that holds the same
 * schema is refused by the start, which asks the read side's own compile, where a first read of the state refused it
 * before (#7725), so no read is served.
 */
object UnionRows {
    private const val CVV = "conf-cvv"

    private val stored = Stored(
        state = """{"note":"${Shapes.PLAIN}","payment":{"kind":"card","last4":"1234","cvv":"$CVV"}}""",
        event = """{"note":"${Shapes.PLAIN}"}""",
        leaves = mapOf("/payment/cvv" to CVV),
    )

    /** A write-only value below a union: the card's CVV in the wallet's payment. */
    val WRITE_ONLY_BELOW_UNION: ShapeCase = run {
        val wallet = UnionWallet::class.java.name
        val noted = UnionNoted::class.java.name
        val plain = mapOf("type" to "string")
        ShapeCase(
            "write-only-below-union",
            declaration = Declaration(UnionWallet::class.java, UnionNoted::class.java),
            fragment = fragmentOf(
                wallet,
                noted,
                mapOf(
                    wallet to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "note" to plain,
                            "payment" to mapOf(
                                "oneOf" to listOf(
                                    mapOf(
                                        "type" to "object",
                                        "properties" to mapOf(
                                            "kind" to mapOf("const" to "card"),
                                            "last4" to plain,
                                            "cvv" to mapOf("type" to "string", "writeOnly" to true),
                                        ),
                                    ),
                                    mapOf(
                                        "type" to "object",
                                        "properties" to mapOf("kind" to mapOf("const" to "cash"), "note" to plain),
                                    ),
                                ),
                            ),
                        ),
                    ),
                    noted to mapOf("type" to "object", "properties" to mapOf("note" to plain)),
                ),
            ),
            stored = stored,
            expected = mapOf(
                ShapeColumn.BUILD to Refused(ShapePhrases.UNWRITTEN_READ),
                ShapeColumn.START to Refused(ShapePhrases.BELOW_UNION),
            ) + ShapeColumn.READS.associateWith { NotStarted },
        )
    }

    val ALL: List<ShapeCase> = listOf(WRITE_ONLY_BELOW_UNION)
}

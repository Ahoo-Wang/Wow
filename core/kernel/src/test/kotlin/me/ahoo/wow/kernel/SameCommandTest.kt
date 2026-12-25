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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import org.junit.jupiter.api.Test

/** The shared three-valued command-name equality rule ([sameCommand], #11246). */
class SameCommandTest {
    data class StoreItem(val sku: String)
    data class RemoveItem(val sku: String)
    data class MountedInput(val sku: String)
    data class Stored(val sku: String)
    class Cart

    private val model = aggregate<Cart>("shop", "cart") {
        initial { Cart() }
        decide<StoreItem>(Creation.ALLOWED) { _, body -> Decision.events(Stored(body.sku)) }
        alias<StoreItem>("PutItem")
        decide<RemoveItem>(Creation.ALLOWED) { _, body -> Decision.events(Stored(body.sku)) }
        mount<MountedInput>()
        alias<MountedInput>("OldInput")
        evolve<Stored> { }
    }

    @Test
    fun `sameCommand covers all combinations of known, alias, and unknown symmetrically`() {
        val store = "shop.cart.StoreItem"
        val putAlias = "shop.cart.PutItem"
        val remove = "shop.cart.RemoveItem"
        val mounted = "shop.cart.MountedInput"
        val mountedAlias = "shop.cart.OldInput"
        val unknownA = "shop.cart.FutureA"
        val unknownB = "shop.cart.FutureB"

        val cases = listOf(
            // Known vs known / alias
            Triple(store, store, Sameness.SAME),
            Triple(store, putAlias, Sameness.SAME),
            Triple(putAlias, putAlias, Sameness.SAME),
            Triple(store, remove, Sameness.OTHER),
            Triple(putAlias, remove, Sameness.OTHER),
            // Mounted + alias
            Triple(mounted, mountedAlias, Sameness.SAME),
            Triple(mounted, store, Sameness.OTHER),
            // Known/alias vs unknown -> UNDECIDED
            Triple(store, unknownA, Sameness.UNDECIDED),
            Triple(putAlias, unknownA, Sameness.UNDECIDED),
            Triple(mounted, unknownA, Sameness.UNDECIDED),
            // Unknown vs unknown
            Triple(unknownA, unknownA, Sameness.SAME),
            Triple(unknownA, unknownB, Sameness.UNDECIDED),
        )
        cases.forEach { (left, right, expected) ->
            sameCommand(left, right, model::knownCommandType)
                .assert().describedAs("$left vs $right").isEqualTo(expected)
            sameCommand(right, left, model::knownCommandType)
                .assert().describedAs("$right vs $left (symmetry)").isEqualTo(expected)
        }
    }

    @Test
    fun `Sameness ordering supports maxOf for OR and minOf for AND`() {
        (Sameness.OTHER < Sameness.UNDECIDED).assert().isTrue()
        (Sameness.UNDECIDED < Sameness.SAME).assert().isTrue()
        maxOf(Sameness.UNDECIDED, Sameness.SAME).assert().isEqualTo(Sameness.SAME)
        maxOf(Sameness.UNDECIDED, Sameness.OTHER).assert().isEqualTo(Sameness.UNDECIDED)
        minOf(Sameness.OTHER, Sameness.UNDECIDED).assert().isEqualTo(Sameness.OTHER)
        minOf(Sameness.SAME, Sameness.UNDECIDED).assert().isEqualTo(Sameness.UNDECIDED)
    }
}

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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.schema.MaskStrategyResolver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A custom mask strategy of the domain's. */
class PinStrategy : MaskStrategy {
    override fun mask(value: SensitiveValue): String = "****"
}

/** A wallet whose PIN its domain masks by its own strategy. */
data class PinWallet(
    val note: String,
    @get:Sensitive(SensitivityLevel.CONFIDENTIAL, mask = Mask(strategy = PinStrategy::class))
    val pin: String,
)

/**
 * A mask strategy the build writes into the fragment from a class that declares it, and an application that registers
 * none (#7725): the fragment's own check at the start takes every strategy as registered and passes it, and the host's
 * check of the masks, with the application's strategies (`PayloadMasks.requireCompiled`, which the host runs as the
 * node starts), refuses it, naming the payload and the property. With the strategy registered, it passes.
 */
class BuiltStrategyStartTest {
    private val fragment = completed(Declaration(PinWallet::class.java, PinWallet::class.java))
    private val wallet = "shape.wallet"
    private val noted = "shape.wallet.Noted"

    @Test
    fun `the build writes the strategy, and the fragment's own check passes it`() {
        startedOn(fragment).defs.getValue(wallet).toString().assert().contains(PinStrategy::class.java.name)
    }

    @Test
    fun `the host's check of the masks refuses it where the application registers none`() {
        val manifest = startedOn(fragment)
        assertThrows<IllegalStateException> { PayloadMasks(manifest).requireCompiled() }.message.assert().contains(
            "- the state of shape.wallet, #/\$defs/$wallet: Invalid x-wow-mask on [state.pin]: Mask strategy " +
                "[${PinStrategy::class.java.name}] is not registered",
            "- the body of event Noted of shape.wallet, #/\$defs/$noted: Invalid x-wow-mask on [state.pin]",
        )
    }

    @Test
    fun `the host's check of the masks passes it where the application registers it`() {
        val strategies = MaskStrategyResolver.of(mapOf(PinStrategy::class.java.name to PinStrategy()))
        PayloadMasks(startedOn(fragment), strategies).requireCompiled()
    }
}

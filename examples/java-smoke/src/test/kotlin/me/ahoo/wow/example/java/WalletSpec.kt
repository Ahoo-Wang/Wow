/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.example.java

import me.ahoo.test.asserts.assert
import me.ahoo.wow.test.DEFAULT_START
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * The Java [Wallet] aggregate: non-suspending [me.ahoo.wow.api.decide.DecideScope] calls (`getNow`, `putResult`),
 * multi-event `Decision.events(...)`, `Decision.NoOp.INSTANCE`, and `Decision.reject(...)`.
 */
class WalletSpec {
    private val model = walletModel()

    @Test
    fun `opening a wallet should read DecideScope clock and attach result data`() = aggregateSpec(model, id = "w-1") {
        val openedAt = DEFAULT_START.toEpochMilli()
        whenCommand(OpenWallet("Alice")) {
            expectEvents(WalletOpened("Alice", openedAt))
            expectResult("openedAt", openedAt)
            expectState {
                owner.assert().isEqualTo("Alice")
                this.openedAt.assert().isEqualTo(openedAt)
            }
        }
    }

    @Test
    fun `Decision events should append multiple Java events in one commit`() = aggregateSpec(model, id = "w-1") {
        given(WalletOpened("Alice", DEFAULT_START.toEpochMilli()))
        whenCommand(CreditWithBonus(100L, 15L)) {
            expectEvents(WalletCredited(100L), BonusAwarded(15L))
            expectResult("balanceAfter", 100L)
            expectState {
                balance.assert().isEqualTo(100L)
                bonusTotal.assert().isEqualTo(15L)
            }
        }
        whenCommand(CreditWithBonus(50L, 0L)) {
            expectEvents(WalletCredited(50L))
            expectResult("balanceAfter", 150L)
            expectState {
                balance.assert().isEqualTo(150L)
                bonusTotal.assert().isEqualTo(15L)
            }
        }
        whenCommand(CreditWithBonus(0L, 5L)) {
            expectEvents(BonusAwarded(5L))
            expectResult("balanceAfter", 150L)
            expectState {
                balance.assert().isEqualTo(150L)
                bonusTotal.assert().isEqualTo(20L)
            }
        }
    }

    @Test
    fun `Decision NoOp and Decision reject should work from Java`() = aggregateSpec(model, id = "w-1") {
        given(WalletOpened("Alice", DEFAULT_START.toEpochMilli()))
        whenCommand(CreditWithBonus(0L, 0L)) {
            expectUnchanged()
            expectState { balance.assert().isEqualTo(0L) }
        }
        whenCommand(CreditWithBonus(-1L, 5L)) {
            expectRejected(WalletRejections.INVALID_CREDIT)
        }
        whenCommand(CreditWithBonus(10L, -1L)) {
            expectRejected(WalletRejections.INVALID_CREDIT)
        }
    }
}

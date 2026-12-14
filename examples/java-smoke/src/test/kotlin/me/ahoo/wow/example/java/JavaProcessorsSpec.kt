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
import me.ahoo.wow.test.DEFAULT_TENANT
import me.ahoo.wow.test.projectionSpec
import me.ahoo.wow.test.reactorSpec
import me.ahoo.wow.test.sagaSpec
import org.junit.jupiter.api.Test

/**
 * KSP-generated handler bindings for Java `@Saga`, `@Reactor`, and `@Projection` processors.
 */
class JavaProcessorsSpec {
    private val accountModel = accountModel()

    @Test
    fun `a Java @Saga should derive a command deterministically`() = sagaSpec(accountWelcomeSagaHandlers()) {
        val account = givenAggregate(accountModel, "alice")
        whenEvent(AccountOpened("Alice"), by = OpenAccount::class) {
            expectHandledBy("onAccountOpened")
            expectCommand(Deposit(AccountWelcomeSaga.WELCOME_BONUS), to = account.ref)
            expectDeterministic()
        }
    }

    @Test
    fun `a Java @Reactor should receive state event and invocation key`() {
        val recorded = mutableListOf<Triple<String, Long, String>>()
        val handlers = accountActivityReactorHandlers(
            feed = AccountActivityFeed { accountId, balance, key ->
                recorded += Triple(accountId, balance, key)
            },
        )
        reactorSpec(handlers) {
            val account = givenAggregate(accountModel, "alice", AccountOpened("Alice"))
            whenEvent(Deposited(100L), by = Deposit::class) {
                expectHandledBy("onDeposited")
            }
            whenRedelivered()
            recorded.assert().hasSize(2)
            recorded.distinct().single().assert().isEqualTo(
                Triple("alice", 100L, "smoke.AccountActivityReactor.onDeposited:${account.ref}@2:0"),
            )
        }
    }

    @Test
    fun `a Java @Projection should receive full StateEvent with version`() {
        data class BalanceRow(
            val tenantId: String,
            val accountId: String,
            val owner: String,
            val balance: Long,
            val version: Int,
        )

        val rows = mutableListOf<BalanceRow>()
        val handlers = accountBalanceProjectionHandlers(
            sheet = AccountBalanceSheet { tenantId, accountId, owner, balance, version ->
                rows += BalanceRow(tenantId, accountId, owner, balance, version)
            },
        )
        projectionSpec(handlers) {
            givenAggregate(accountModel, "alice", AccountOpened("Alice"))
            whenEvent(Deposited(40L), by = Deposit::class) {
                expectHandledBy("onEvent")
            }
            whenEvent(Withdrawn(15L), by = Withdraw::class) {
                expectHandledBy("onEvent")
            }
            whenDeliveredLate(2)
            rows.assert().containsExactly(
                BalanceRow(DEFAULT_TENANT, "alice", "Alice", 40L, 2),
                BalanceRow(DEFAULT_TENANT, "alice", "Alice", 25L, 3),
                BalanceRow(DEFAULT_TENANT, "alice", "Alice", 40L, 2),
            )
        }
    }
}

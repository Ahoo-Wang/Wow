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

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test

/**
 * Optimistic-concurrency version conflicts and `onAppendFailure` compensation in [AggregateSpec]
 * ([AggregateSpec.whenConflicted], [Expectations.expectCompensated], [Expectations.expectContended], #9281).
 */
class ConflictCompensationSpecTest {
    private data class Open(val owner: String, val balance: Int)
    private data class Opened(val owner: String, val balance: Int)
    private data class Withdraw(val amount: Int)
    private data class Withdrawn(val amount: Int, val attemptKey: String = "")
    private data class FailAfterSetup(val reason: String)

    private class Account {
        var owner: String = ""
        var balance: Int = 0
        val keys = mutableListOf<String>()
    }

    private class FakeGateway {
        val authorized = mutableListOf<String>()
        val voided = mutableListOf<String>()
    }

    private fun accountModel(gateway: FakeGateway = FakeGateway()) = aggregate<Account>("bank", "account") {
        initial { Account() }
        decideSuspending<Open>(Creation.REQUIRED) { _, body ->
            val reserved = reserve("owner", body.owner)
            if (!reserved) return@decideSuspending Decision.reject("owner-taken", "Owner already taken.")
            val key = attemptKey()
            gateway.authorized += key
            onAppendFailure { gateway.voided += key }
            Decision.events(Opened(body.owner, body.balance))
        }
        decide<Withdraw>(Creation.NONE) { state, body ->
            if (state.balance < body.amount) {
                return@decide Decision.reject("insufficient-balance", "Insufficient balance.")
            }
            val key = attemptKey()
            gateway.authorized += key
            onAppendFailure { gateway.voided += key }
            Decision.events(Withdrawn(body.amount, key))
        }
        decide<FailAfterSetup>(Creation.NONE) { _, body ->
            val key = attemptKey()
            gateway.authorized += key
            onAppendFailure { gateway.voided += key }
            error(body.reason)
        }
        evolve<Opened> {
            owner = it.owner
            balance = it.balance
        }
        evolve<Withdrawn> {
            balance -= it.amount
            if (it.attemptKey.isNotEmpty()) keys += it.attemptKey
        }
    }

    @Test
    fun `whenConflicted compensates first attempt and re-decides with a fresh attemptKey`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            given(Opened("alice", 100))
            whenConflicted(Withdraw(30)) {
                attempts.assert().isEqualTo(2)
                conflicts.assert().isEqualTo(1)
                expectCompensated(times = 1) {
                    gateway.authorized.assert().containsExactly("id-1", "id-2")
                    gateway.voided.assert().containsExactly("id-1")
                }
                expectNoError()
                expectEvents(Withdrawn(30, "id-2"))
                expectVersion(2)
                expectState {
                    balance.assert().isEqualTo(70)
                    keys.assert().containsExactly("id-2")
                }
            }
        }
    }

    @Test
    fun `whenConflicted with competing events reloads evolved state before re-deciding`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            given(Opened("alice", 100))
            whenConflicted(Withdraw(30), competing = listOf(Withdrawn(20))) {
                attempts.assert().isEqualTo(2)
                conflicts.assert().isEqualTo(1)
                expectCompensated(times = 1) {
                    gateway.voided.assert().containsExactly("id-1")
                }
                expectEvents(Withdrawn(30, "id-2"))
                expectVersion(3)
                expectState { balance.assert().isEqualTo(50) }
                fork("after conflict") {
                    whenCommand(Withdraw(10)) {
                        expectEvents(Withdrawn(10, "id-3"))
                        expectState { balance.assert().isEqualTo(40) }
                    }
                }
            }
        }
    }

    @Test
    fun `whenConflicted with competing events can cause the re-decide to reject`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            given(Opened("alice", 100))
            whenConflicted(Withdraw(80), competing = listOf(Withdrawn(50))) {
                attempts.assert().isEqualTo(2)
                conflicts.assert().isEqualTo(1)
                expectCompensated {
                    gateway.authorized.assert().containsExactly("id-1")
                    gateway.voided.assert().containsExactly("id-1")
                }
                expectRejected("insufficient-balance")
                expectVersion(2)
                expectState { balance.assert().isEqualTo(50) }
            }
        }
    }

    @Test
    fun `whenConflicted works with givenState offset and expectedVersion`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            givenState(version = 5) {
                owner = "alice"
                balance = 100
            }
            whenConflicted(Withdraw(30), competing = listOf(Withdrawn(20)), expectedVersion = 5) {
                attempts.assert().isEqualTo(1)
                conflicts.assert().isEqualTo(1)
                expectCompensated(times = 1) {
                    gateway.voided.assert().containsExactly("id-1")
                }
                expectRejected(FrameworkCodes.AGGREGATE_VERSION_MISMATCH)
                expectVersion(6)
                expectState { balance.assert().isEqualTo(80) }
            }
        }
    }

    @Test
    fun `whenConflicted on creation conflict abandons unique reservation and rejects as existing`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            whenConflicted(Open("alice", 100), competing = listOf(Opened("bob", 50))) {
                attempts.assert().isEqualTo(1)
                conflicts.assert().isEqualTo(1)
                expectCompensated(times = 1) {
                    gateway.voided.assert().containsExactly("id-1")
                }
                expectRejected(FrameworkCodes.AGGREGATE_EXISTS)
                expectVersion(1)
                expectState { owner.assert().isEqualTo("bob") }
            }
            holds("owner", "alice").assert().isFalse()
        }
    }

    @Test
    fun `whenConflicted supports multiple conflicts and full contention`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            given(Opened("alice", 100))
            whenConflicted(Withdraw(10), conflicts = 2) {
                attempts.assert().isEqualTo(3)
                conflicts.assert().isEqualTo(2)
                expectCompensated(times = 2) {
                    gateway.authorized.assert().containsExactly("id-1", "id-2", "id-3")
                    gateway.voided.assert().containsExactly("id-1", "id-2")
                }
                expectEvents(Withdrawn(10, "id-3"))
            }
        }
        val contendedGateway = FakeGateway()
        aggregateSpec(accountModel(contendedGateway)) {
            given(Opened("alice", 100))
            whenConflicted(Withdraw(10), conflicts = 3) {
                attempts.assert().isEqualTo(3)
                conflicts.assert().isEqualTo(3)
                expectCompensated(times = 3) {
                    contendedGateway.voided.assert().containsExactly("id-1", "id-2", "id-3")
                }
                expectContended()
                expectContended(3)
                expectVersion(1)
            }
        }
    }

    @Test
    fun `expectCompensated also verifies compensation on a failing whenCommand`() {
        val gateway = FakeGateway()
        aggregateSpec(accountModel(gateway)) {
            given(Opened("alice", 100))
            whenCommand(FailAfterSetup("boom")) {
                expectError<IllegalStateException> { message.assert().isEqualTo("boom") }
                expectCompensated(times = 1) {
                    gateway.voided.assert().containsExactly("id-1")
                }
            }
        }
    }

    @Test
    fun `negative assertions fail clearly for uncompensated and invalid arguments`() {
        val model = accountModel()
        // expectCompensated fails when the command committed cleanly on attempt 1.
        assertThrownBy<AssertionError> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenCommand(Withdraw(10)) { expectCompensated() }
            }
        }.message().contains("Expected at least one compensated attempt")

        // expectCompensated(times) fails when count mismatches.
        assertThrownBy<AssertionError> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10), conflicts = 1) { expectCompensated(times = 2) }
            }
        }.message().contains("Expected 2 compensated attempt(s)").contains("but got 1")

        // Invalid times / attempts / conflicts rejected.
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10), conflicts = 0) {}
            }
        }
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10)) { expectCompensated(times = 0) }
            }
        }
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10), conflicts = 3) { expectContended(attempts = 0) }
            }
        }
    }

    @Test
    fun `negative assertions fail clearly for contention and unconflicted commands without leaking conflict plan`() {
        val model = accountModel()
        // Unchecked contention fails verification.
        assertThrownBy<AssertionError> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10), conflicts = 3) { expectState { balance.assert().isEqualTo(100) } }
            }
        }.message().contains("expectContended checks contention")

        // expectNoError fails on contention.
        assertThrownBy<AssertionError> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10), conflicts = 3) { expectNoError() }
            }
        }.message().contains("contended after 3 attempts")

        // expectContended fails when command committed or attempt count mismatches.
        assertThrownBy<AssertionError> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenCommand(Withdraw(10)) { expectContended() }
            }
        }.message().contains("Expected contention")
        assertThrownBy<AssertionError> {
            aggregateSpec(model) {
                given(Opened("alice", 100))
                whenConflicted(Withdraw(10), conflicts = 3) { expectContended(attempts = 2) }
            }
        }.message().contains("Expected contention after 2 attempt(s) but it was 3")

        // whenConflicted fails if command never reached append, and does not leak conflict plan into later steps.
        aggregateSpec(model) {
            given(Opened("alice", 10))
            assertThrownBy<AssertionError> {
                whenConflicted(Withdraw(50), competing = listOf(Withdrawn(5))) {
                    expectRejected("insufficient-balance")
                }
            }.message().contains("expected a version conflict on append, but the command never appended")
            // Next command commits cleanly on attempt 1 without any leaked conflict.
            whenCommand(Withdraw(5)) {
                attempts.assert().isEqualTo(1)
                conflicts.assert().isEqualTo(0)
                expectEvents(Withdrawn(5, "id-1"))
            }
        }
    }

    @Test
    fun `whenConflicted works inside aggregateSpecTests`() {
        val gateway = FakeGateway()
        val nodes = aggregateSpecTests(accountModel(gateway)) {
            given(Opened("alice", 100))
            whenConflicted(Withdraw(25), competing = listOf(Withdrawn(15))) {
                expectCompensated(times = 1) {
                    gateway.voided.assert().containsExactly("id-1")
                }
                expectEvents(Withdrawn(25, "id-2"))
                expectState { balance.assert().isEqualTo(60) }
            }
        }.toList()
        nodes.forEach(::executeNode)
    }

    private fun executeNode(node: DynamicNode) {
        when (node) {
            is DynamicTest -> node.executable.execute()
            is DynamicContainer -> node.children.forEach(::executeNode)
        }
    }
}

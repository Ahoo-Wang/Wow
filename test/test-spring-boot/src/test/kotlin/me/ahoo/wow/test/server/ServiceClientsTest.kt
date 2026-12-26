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

package me.ahoo.wow.test.server

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.example.quickstart.AccountOpened
import me.ahoo.wow.example.quickstart.AccountState
import me.ahoo.wow.example.quickstart.BankServer
import me.ahoo.wow.example.quickstart.Deposit
import me.ahoo.wow.example.quickstart.Deposited
import me.ahoo.wow.example.quickstart.OpenAccount
import me.ahoo.wow.example.quickstart.Withdraw
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows

/** The service-mode typed clients of a test server on its internal port, on the quickstart's bank service. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceClientsTest {
    private val server = wowServer<BankServer>("dev")

    @AfterAll
    fun close() {
        server.close()
    }

    @Test
    fun `serviceCommands and serviceQueries should send commands and read states and events as the caller`() {
        val alice = Caller.owner("alice")
        val commands = server.serviceCommands("ledger-service", alice)
        runBlocking {
            commands.wait(OpenAccount("Alice"), "alice")
            commands.wait(Deposit(100), "alice").version.assert().isEqualTo(2)

            val queries = server.serviceQueries("ledger-service", alice)
            val account = queries.snapshots<AccountState>().state("alice")!!
            account.state.owner.assert().isEqualTo("Alice")
            account.state.balance.assert().isEqualTo(100L)
            account.operator!!.id.assert().isEqualTo("alice")

            val streams = queries.events(AggregateType("bank", "account"))
                .list(ListQuery(AggregateIdFilter.of("alice"))).toList()
            val events = streams.sortedBy { it.version }.flatMap { it.events }
            events.map { it.body }.assert().containsExactly(AccountOpened("Alice"), Deposited(100))
        }
        assertRejected { commands.wait(Withdraw(150), "alice") }
            .code.assert().isEqualTo("bank.account.insufficient-balance")
        val invalid = assertRejected { commands.wait(Deposit(0), "alice") }
        invalid.code.assert().isEqualTo("wow.command.invalid")
        invalid.violations.map { it.path }.assert().containsExactly("amount")
    }

    @Test
    fun `each service name should reuse its client across callers while sending each caller's own context`() {
        runBlocking {
            server.serviceCommands("shared-service", Caller.ANONYMOUS).wait(OpenAccount("Erin"), "erin")
            server.serviceCommands("shared-service", Caller.owner("bob")).wait(OpenAccount("Bob"), "bob")

            // The peer takes the reader as the call states it: only a tenant-level one reads bob's account (#10304).
            val unstated = server.serviceQueries("shared-service", Caller.of(subject = "reader"))
            unstated.snapshots<AccountState>().state("bob").assert().isNull()

            val queries = server.serviceQueries("shared-service", Caller.of(subject = "reader", tenantLevel = true))
            val erin = queries.snapshots<AccountState>().state("erin")!!
            erin.state.owner.assert().isEqualTo("Erin")
            erin.operator.assert().isNull()

            val bob = queries.snapshots<AccountState>().state("bob")!!
            bob.state.owner.assert().isEqualTo("Bob")
            bob.operator!!.id.assert().isEqualTo("bob")
        }
    }

    @Test
    fun `each service name should call the internal port with its own identity and wow callers permits`() {
        val properties = mapOf(
            "wow.backend" to "memory",
            "wow.callers.ledger-service.commands[0]" to "bank.account.OpenAccount",
            "wow.callers.ledger-service.commands[1]" to "bank.account.Deposit",
            "wow.callers.ledger-service.reads[0]" to "bank.account.state",
            "wow.callers.audit-service.commands[0]" to "bank.account.OpenAccount",
            "wow.callers.audit-service.reads[0]" to "bank.account.events",
        )
        wowServer<BankServer>(
            properties = properties,
            sources = listOf(AnonymousCallers::class.java),
        ).use { restricted ->
            val alice = Caller.owner("alice")
            runBlocking {
                val ledgerCommands = restricted.serviceCommands("ledger-service", alice)
                ledgerCommands.wait(OpenAccount("Alice"), "alice")
                ledgerCommands.wait(Deposit(50), "alice").version.assert().isEqualTo(2)

                // Even outside dev mode, the internal port takes the caller asserted in Wow-Call.
                val account = restricted.serviceQueries("ledger-service", alice)
                    .snapshots<AccountState>().state("alice")!!
                account.state.balance.assert().isEqualTo(50L)
                account.operator!!.id.assert().isEqualTo("alice")

                // ledger-service is not permitted to call Withdraw or read events.
                val forbiddenCommand = assertThrows<WowProblemException> {
                    ledgerCommands.wait(Withdraw(10), "alice")
                }
                forbiddenCommand.status.assert().isEqualTo(403)
                forbiddenCommand.code.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)

                val forbiddenRead = assertThrows<WowProblemException> {
                    restricted.serviceQueries("ledger-service", alice)
                        .events(AggregateType("bank", "account"))
                        .list(ListQuery(AggregateIdFilter.of("alice"))).toList()
                }
                forbiddenRead.status.assert().isEqualTo(403)

                // audit-service has its own cached client with its own Wow-Service identity and permits.
                val streams = restricted.serviceQueries("audit-service", alice)
                    .events(AggregateType("bank", "account"))
                    .list(ListQuery(AggregateIdFilter.of("alice"))).toList()
                streams.sortedBy { it.version }.flatMap { it.events }.map { it.body }
                    .assert().containsExactly(AccountOpened("Alice"), Deposited(50))

                val auditForbiddenCommand = assertThrows<WowProblemException> {
                    restricted.serviceCommands("audit-service", alice).wait(Deposit(10), "alice")
                }
                auditForbiddenCommand.status.assert().isEqualTo(403)
                auditForbiddenCommand.code.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)

                val auditForbiddenRead = assertThrows<WowProblemException> {
                    restricted.serviceQueries("audit-service", alice).snapshots<AccountState>().state("alice")
                }
                auditForbiddenRead.status.assert().isEqualTo(403)
            }
        }
    }

    @Test
    fun `a blank service name should be rejected`() {
        assertThrows<IllegalArgumentException> { server.serviceCommands("", Caller.ANONYMOUS) }
        assertThrows<IllegalArgumentException> { server.serviceQueries("   ", Caller.ANONYMOUS) }
    }

    @Test
    fun `a closed server should close its service clients`() {
        val closed = wowServer<BankServer>("dev")
        val commands = closed.serviceCommands("ledger-service", Caller.ANONYMOUS)
        val queries = closed.serviceQueries("audit-service", Caller.ANONYMOUS)
        closed.close()
        assertThrows<Exception> { runBlocking { commands.wait(OpenAccount("Gina"), "gina") } }
        assertThrows<Exception> { runBlocking { queries.snapshots<AccountState>().state("gina") } }
    }
}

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

package me.ahoo.wow.runtime.wait

import com.example.order.api.PlaceOrder
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * End-to-end execution of thrown exceptions through [Kernel], [Executor] and [LocalExecution] (#8442):
 * a domain `require` is answered as `wow.command.invalid` with its message, whereas `check`, `checkNotNull`, `error`,
 * and JDK/library `IllegalArgumentException` are answered as `wow.command.failed` without leaking internal messages.
 */
class ThrownRejectionExecutionTest {
    data class Open(val by: String)
    data class Run(val kind: String)
    data class Opened(val by: String)

    class Account(val id: String)

    private val model = aggregate<Account>("bank", "account") {
        initial { Account(it.id) }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
        decide<Run> { _, body ->
            when (body.kind) {
                "require" -> require(false) { "Amount must be positive." }
                "check" -> check(false) { "secret-state-invariant" }
                "checkNotNull" -> checkNotNull(null) { "secret-missing-field" }
                "error" -> error("secret-unreachable-branch")
                "uuid" -> UUID.fromString("secret-token-value")
                "uri" -> URI.create("secret://[bad-host")
                "localDate" -> LocalDate.parse("secret-date-value")
            }
            Decision.NoOp
        }
        decide<PlaceOrder> { _, body ->
            body.validate()
            Decision.NoOp
        }
        evolve<Opened> { }
    }

    private fun local(): LocalExecution {
        val log = InMemoryEventLog()
        val executor = Executor(Kernel(log))
        val origin = Origin("bank", "node-1")
        return LocalExecution(executor, mockk<SubscriptionDirectory>(), Observer.NONE, Clock.systemUTC()) { origin }
    }

    @Test
    fun `domain require should reject with message while error, check, and JDK exceptions fail without leaking`(): Unit =
        runBlocking {
            val local = local()
            val ref = model.type.ref("t", "a-1")
            local.execute(model, Command("c-0", "r-0", ref, Open("me")), null).committed.status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            val refused = local.execute(model, Command("c-1", "r-1", ref, Run("require")), null).committed
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            refused.error!!.message.assert().isEqualTo("Amount must be positive.")

            val apiRefused = local.execute(model, Command("c-api", "r-api", ref, PlaceOrder(0)), null).committed
            apiRefused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            apiRefused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            apiRefused.error!!.message.assert().isEqualTo("Order quantity must be positive.")

            listOf(
                "check" to "secret-state-invariant",
                "checkNotNull" to "secret-missing-field",
                "error" to "secret-unreachable-branch",
                "uuid" to "secret-token-value",
                "uri" to "secret://[bad-host",
                "localDate" to "secret-date-value",
            ).forEachIndexed { index, (kind, secret) ->
                val settlement = local.execute(model, Command("c-${index + 2}", "r-${index + 2}", ref, Run(kind)), null)
                val result = settlement.committed
                result.status.assert().describedAs(kind).isEqualTo(CommandResult.Status.FAILED)
                val error = result.error!!
                error.code.assert().describedAs(kind).isEqualTo(FrameworkCodes.COMMAND_FAILED)
                error.message.assert().describedAs(kind).doesNotContain(secret)
                settlement.cause.assert().describedAs(kind).isNotNull()
            }
        }
}

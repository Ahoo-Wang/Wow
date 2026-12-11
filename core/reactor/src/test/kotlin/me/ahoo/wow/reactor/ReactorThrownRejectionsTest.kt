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

package me.ahoo.wow.reactor

import com.example.finance.domain.account.OpenAccount
import com.example.finance.domain.account.ReceivingAccountSpec
import com.example.finance.domain.account.WithdrawAccount
import com.example.finance.domain.account.customerFundAccountModel
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test

/**
 * Verifies Reactor `Mono.error` / `Flux.error` / `mono { }` `IllegalArgumentException` attribution across
 * [awaitResult]'s coroutine suspension boundary (`_COROUTINE._BOUNDARY`, #8850).
 */
class ReactorThrownRejectionsTest {
    private val model = customerFundAccountModel()
    private val ref = model.type.ref("t", "acct-1")

    @Test
    fun `awaitResult recovers coroutine boundary frames on async Mono error in the test JVM`() = runTest {
        val caught = runCatching { awaitResult(ReceivingAccountSpec.rejectDisabledAsync()) }.exceptionOrNull()!!
        caught.stackTrace.first().className.assert().isEqualTo("_COROUTINE._BOUNDARY")
        caught.cause.assert().isInstanceOf(IllegalArgumentException::class.java)
        caught.cause!!.stackTrace.first().className.assert().isEqualTo(ReceivingAccountSpec::class.java.name)
    }

    @Test
    fun `domain Mono and Flux IllegalArgumentException should reject as command invalid`() = runTest {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(model, Command("c-0", "r-0", ref, OpenAccount("alice")))

        val monoError = kernel.execute(
            model,
            Command("c-1", "r-1", ref, WithdrawAccount("domain-mono-error")),
        ) as CommandOutcome.Rejected
        monoError.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        monoError.rejection.message.assert().isEqualTo("Receiving account is disabled.")

        val monoErrorAsync = kernel.execute(
            model,
            Command("c-2", "r-2", ref, WithdrawAccount("domain-mono-error-async")),
        ) as CommandOutcome.Rejected
        monoErrorAsync.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        monoErrorAsync.rejection.message.assert().isEqualTo("Receiving account is disabled.")

        val monoDeferAsync = kernel.execute(
            model,
            Command("c-3", "r-3", ref, WithdrawAccount("domain-mono-defer-async")),
        ) as CommandOutcome.Rejected
        monoDeferAsync.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        monoDeferAsync.rejection.message.assert().isEqualTo("Withdrawal amount must be positive.")

        val monoCoroutine = kernel.execute(
            model,
            Command("c-4", "r-4", ref, WithdrawAccount("domain-mono-coroutine")),
        ) as CommandOutcome.Rejected
        monoCoroutine.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        monoCoroutine.rejection.message.assert().isEqualTo("Withdrawal amount must be positive.")

        val fluxErrorAsync = kernel.execute(
            model,
            Command("c-5", "r-5", ref, WithdrawAccount("domain-flux-error-async")),
        ) as CommandOutcome.Rejected
        fluxErrorAsync.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        fluxErrorAsync.rejection.message.assert().isEqualTo("Receiving account is disabled in flux.")
    }

    @Test
    fun `JDK IllegalArgumentException and domain IllegalStateException inside async Mono should remain command failures`() =
        runTest {
            val log = InMemoryEventLog()
            val kernel = Kernel(log)
            kernel.execute(model, Command("c-0", "r-0", ref, OpenAccount("alice")))

            val jdkCallable = runCatching {
                kernel.execute(model, Command("c-1", "r-1", ref, WithdrawAccount("jdk-mono-callable-async")))
            }.exceptionOrNull()
            jdkCallable.assert().isInstanceOf(IllegalArgumentException::class.java)
            jdkCallable!!.stackTrace.first().className.assert().isEqualTo("_COROUTINE._BOUNDARY")

            val jdkError = runCatching {
                kernel.execute(model, Command("c-2", "r-2", ref, WithdrawAccount("jdk-mono-error-async")))
            }.exceptionOrNull()
            jdkError.assert().isInstanceOf(IllegalArgumentException::class.java)
            jdkError!!.stackTrace.first().className.assert().isEqualTo("_COROUTINE._BOUNDARY")

            runCatching {
                kernel.execute(model, Command("c-3", "r-3", ref, WithdrawAccount("domain-mono-ise-async")))
            }.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
        }
}

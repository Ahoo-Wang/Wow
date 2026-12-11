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

package com.example.finance.domain.account

import kotlinx.coroutines.reactor.mono
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.reactor.awaitResult
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.util.UUID

/** Domain fixture mirroring a Reactor Mono/Flux decide handler in a service's `:domain` package (#8850). */
class CustomerFundAccountState(val id: String)

data class OpenAccount(val owner: String)
data class WithdrawAccount(val case: String)
data class AccountOpened(val owner: String)

object ReceivingAccountSpec {
    fun rejectDisabled(): Mono<Decision> =
        Mono.error(IllegalArgumentException("Receiving account is disabled."))

    fun rejectDisabledAsync(): Mono<Decision> =
        Mono.defer { rejectDisabled() }.subscribeOn(Schedulers.parallel())

    fun rejectFluxDisabledAsync(): Flux<Any> =
        Flux.defer { Flux.error<Any>(IllegalArgumentException("Receiving account is disabled in flux.")) }
            .subscribeOn(Schedulers.parallel())

    fun requirePositive(amount: Int) {
        require(amount > 0) { "Withdrawal amount must be positive." }
    }
}

fun customerFundAccountModel(): AggregateModel<CustomerFundAccountState> =
    aggregate<CustomerFundAccountState>("finance", "customer-fund-account") {
        initial { CustomerFundAccountState(it.id) }
        decide<OpenAccount>(Creation.REQUIRED) { _, body -> Decision.events(AccountOpened(body.owner)) }
        decideSuspending<WithdrawAccount> { _, body ->
            when (body.case) {
                "domain-mono-error" -> awaitResult(ReceivingAccountSpec.rejectDisabled()) as Decision
                "domain-mono-error-async" -> awaitResult(ReceivingAccountSpec.rejectDisabledAsync()) as Decision
                "domain-mono-defer-async" -> awaitResult(
                    Mono.defer {
                        ReceivingAccountSpec.requirePositive(0)
                        Mono.just(Decision.NoOp)
                    }.subscribeOn(Schedulers.parallel()),
                ) as Decision

                "domain-mono-coroutine" -> awaitResult(
                    mono {
                        ReceivingAccountSpec.requirePositive(0)
                        Decision.NoOp
                    }.subscribeOn(Schedulers.parallel()),
                ) as Decision

                "domain-flux-error-async" -> {
                    awaitResult(ReceivingAccountSpec.rejectFluxDisabledAsync())
                    Decision.NoOp
                }

                "jdk-mono-callable-async" -> awaitResult(
                    Mono.fromCallable {
                        UUID.fromString("not-a-uuid")
                        Decision.NoOp
                    }.subscribeOn(Schedulers.parallel()),
                ) as Decision

                "jdk-mono-error-async" -> awaitResult(
                    Mono.defer {
                        val jdkError = runCatching { UUID.fromString("not-a-uuid") }.exceptionOrNull()!!
                        Mono.error<Decision>(jdkError)
                    }.subscribeOn(Schedulers.parallel()),
                ) as Decision

                "domain-mono-ise-async" -> awaitResult(
                    Mono.error<Decision>(IllegalStateException("Account ledger corrupted."))
                        .subscribeOn(Schedulers.parallel()),
                ) as Decision

                else -> Decision.NoOp
            }
        }
        evolve<AccountOpened> { }
    }

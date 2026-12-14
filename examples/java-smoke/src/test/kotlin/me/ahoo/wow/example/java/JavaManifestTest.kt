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

package me.ahoo.wow.example.java

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** The Manifest fragment the compiler wrote for the Java domain, completed with the schemas of its Java types. */
class JavaManifestTest {
    private val fragment: JsonNode = javaClass.classLoader.getResourceAsStream("META-INF/wow/manifest/java-smoke.json")
        .let { requireNotNull(it) { "The fragment of java-smoke is not on the class path." } }
        .use { JsonMapper.builder().build().readTree(it) }

    private val context: JsonNode = fragment.path("contexts").single()

    @Test
    fun `the Java aggregate should be in the context with its commands and events`() {
        context.path("name").asString().assert().isEqualTo("smoke")
        val account = context.path("aggregates").single { it.path("name").asString() == "account" }
        account.path("commands").toList().map { it.path("name").asString() }.assert()
            .contains("OpenAccount", "Deposit", "Withdraw")
        account.path("events").toList().map { it.path("name").asString() }.assert()
            .contains("AccountOpened", "Deposited", "Withdrawn")
    }

    @Test
    fun `a Java record command should name its aggregate by its marked component`() {
        val account = context.path("aggregates").single { it.path("name").asString() == "account" }
        val rename = account.path("commands").single { it.path("name").asString() == "RenameAccount" }
        rename.path("idProperty").asString().assert().isEqualTo("id")
    }

    @Test
    fun `a Java record's reference should take null, and a primitive its creator takes should be required`() {
        // #7706: what Wow's JSON reads, a reference left out read as null, a primitive left out refused.
        val defs = fragment.path("\$defs")
        val open = defs.path("smoke.account.OpenAccount")
        open.path("properties").path("owner").path("type").toList().map { it.asString() }.assert()
            .containsExactly("string", "null")
        open.has("required").assert().isFalse()
        val deposit = defs.path("smoke.account.Deposit")
        deposit.path("properties").path("amount").path("type").asString().assert().isEqualTo("integer")
        deposit.path("required").toList().map { it.asString() }.assert().containsExactly("amount")
    }

    @Test
    fun `the error codes of Java fields should be the context's errors`() {
        context.path("errors").toList().associate { it.path("code").asString() to it.path("status").asInt() }.assert()
            .containsEntry(AccountRejections.INVALID_AMOUNT, 422)
            .containsEntry(AccountRejections.INSUFFICIENT_BALANCE, 409)
            .containsEntry(WalletRejections.INVALID_CREDIT, 422)
    }

    @Test
    fun `the wallet aggregate and Java processors should be in the Manifest fragment`() {
        val wallet = context.path("aggregates").single { it.path("name").asString() == "wallet" }
        wallet.path("commands").toList().map { it.path("name").asString() }.assert()
            .contains("OpenWallet", "CreditWithBonus")
        val credit = wallet.path("commands").single { it.path("name").asString() == "CreditWithBonus" }
        credit.path("produces").toList().map { it.asString() }.assert()
            .containsExactly("BonusAwarded", "WalletCredited")

        val subscriptions = context.path("subscriptions").toList()
        subscriptions.associate { it.path("name").asString() to it.path("kind").asString() }.assert()
            .containsEntry("AccountWelcomeSaga.onAccountOpened", "saga")
            .containsEntry("AccountActivityReactor.onDeposited", "reactor")
            .containsEntry("AccountBalanceProjection.onEvent", "projection")
    }
}
